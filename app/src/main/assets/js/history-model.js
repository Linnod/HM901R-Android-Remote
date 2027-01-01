const profile = ["device_name", "design_capacity", "charge_term_current", "empty_voltage", "full_soc_threshold"];

export function historyRing(head) {
  return {next:head, pages:new Map(), selected:null};
}

// Follow the committed chain, never sort readings by a clock that can be adjusted.
export function addPage(ring, page) {
  const key = [page.installation, page.ring, page.position, page.crc].join("/");
  if (ring.pages.has(key)) return;
  if (page.position !== ring.next) throw new Error("History changed. Refresh to retry.");
  page.records.forEach((point, index) => {
    if (page.ring === 1) point.key = key + "/" + index;
    point.gap = (!index && (page.gap || !!page.lost)) || !!(point.flags & 0x400);
    point.lost = index ? 0 : page.lost;
    point.reset = !!((point.flags & 0x800) || (point.reason & 8));
    point.closing = !!(point.flags & 0x1000);
    point.first = !!(point.flags & 0x4000);
  });
  ring.pages.set(key, page.records);
  ring.next = page.next;
}

function seriesBreak(point, prev, replacements) {
  if (replacements.has(point.key)) return "Battery replacement";
  if (point.reset) return "Battery monitor reset or settings changed";
  if (point.gap) return "Gap in history";
  if (!prev) return "";
  const a = prev.raw, b = point.raw;
  if ((b.status & 2) && !(a.status & 2)) return "Battery monitor reset";
  if (b.cycles < a.cycles) return "Cycle counter decreased";
  if (profile.some(key => a[key] !== b[key])) return "Battery monitor settings changed";
  return "";
}

// Resolve each run of missing dates from its closest real anchor by gauge ticks.
// A missing timer is not an anchor. Never propagate an estimate into another estimate.
function dateRun(points, start, end, before, after) {
  for (let i = start; i < end; i++) {
    const p = points[i];
    const anchor = !after || (before && p.ticks - before.ticks <= after.ticks - p.ticks) ? before : after;
    if (!anchor) continue;
    const time = anchor.utc + Math.round((p.ticks - anchor.ticks) * 45 / 256);
    if (time >= 1577836800 && time < 4102444800 && (!before || time >= before.utc) &&
        (!after || time <= after.utc)) p.time = time;
  }
}

function resolveDates(points) {
  let prev, anchor, start = 0, lastTicks, lastUtc;
  for (let i = 0; i < points.length; i++) {
    const p = points[i];
    p.time = p.utc;
    const rollback = p.ticks != null && lastTicks != null && p.ticks < lastTicks;
    p.clockBack = !!p.utc && p.utc < lastUtc;
    p.cut = !!(p.first || p.gap || p.reset || prev?.closing || rollback || p.clockBack);
    if (p.cut || p.ticks == null) {
      dateRun(points, start, i, anchor, null);
      anchor = null;
      start = p.ticks == null ? i + 1 : i;
    }
    if (p.cut) lastTicks = lastUtc = undefined;
    if (p.utc) lastUtc = p.utc;
    if (p.ticks != null) {
      lastTicks = p.ticks;
      if (p.utc) {
        dateRun(points, start, i, anchor, p);
        anchor = p;
        start = i + 1;
      }
    }
    prev = p;
  }
  dateRun(points, start, points.length, anchor, null);
  for (let i = 1; i < points.length; i++) {
    const a = points[i - 1], b = points[i];
    if (!!a.time !== !!b.time || b.time < a.time) b.cut = true;
  }
}

export function historyGroups(ring, health, replacements) {
  const groups = [];
  let group, prev;
  for (const records of [...ring.pages.values()].reverse()) {
    for (const point of records) {
      const reason = health ? seriesBreak(point, prev, replacements) : "";
      if (!group || reason) {
        group = {points:[], reason};
        groups.push(group);
      }
      group.points.push(point);
      prev = point;
    }
  }
  for (const {points} of groups) resolveDates(points);
  return groups.reverse();
}

export function eligible(point) {
  return !!(point.reason & 2) && !point.gap && !point.reset && !(point.raw.status & 2) &&
    point.raw.nominal_capacity > 0;
}

// Conditions are confirmed per endpoint by the viewer. Never infer comparability from VBUS.
export function comparison(points, selected, included) {
  const baseline = [];
  for (const point of points) {
    if (eligible(point) && included.has(point.key)) {
      const nominal = point.values.nominal_capacity_mAh;
      if (baseline.length < 3) baseline.push(nominal);
      else if (point === selected) {
        const median = baseline.sort((a, b) => a - b)[1];
        return {median, change:100 * (nominal / median - 1)};
      }
    }
    if (point === selected) break;
  }
  return null;
}

const pad = x => String(x).padStart(2, "0");
const months = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function localTime(time) {
  const d = new Date(time * 1000);
  const day = d.getDate() + " " + months[d.getMonth()];
  const clock = [d.getHours(), d.getMinutes(), d.getSeconds()].map(pad).join(":");
  return {date:day + " " + d.getFullYear(), clock};
}

export function sampleTime(point) {
  if (!point.time) return "No date";
  const {date, clock} = localTime(point.time);
  return (point.utc ? "" : "≈ ") + date + " · " + clock;
}

// Positive wall-clock intervals retain their scale, including time powered off.
// Undated points occupy ordinal slots only. A backward jump starts a new span.
export function dischargeAxis(points) {
  const x = new Float64Array(points.length);
  let previous = -1, elapsed = 0, undated = 0;
  for (let i = 0; i < points.length; i++) {
    const p = points[i];
    if (!p.time) {
      undated++;
      continue;
    }
    if (previous >= 0) {
      const dt = p.time - points[previous].time;
      if (dt > 0) {
        elapsed += dt;
        x.fill(dt / (i - previous), previous + 1, i + 1);
      }
    }
    previous = i;
  }
  const slot = elapsed ? elapsed / Math.max(10, points.length - 1) : 1;
  for (let i = 1; i < x.length; i++) {
    const sameInstant = points[i].time && points[i].time === points[i - 1].time && !points[i].cut;
    x[i] = x[i - 1] + (sameInstant ? 0 : x[i] || slot);
  }
  const label = i => {
    const p = points[i];
    if (!p.time) return "#" + (i + 1) + "\nNo date";
    const {date, clock} = localTime(p.time);
    return (p.utc ? "" : "≈ ") + clock + "\n" + date;
  };
  return {x, label, labels:[label(0), label(points.length - 1)], undated};
}
