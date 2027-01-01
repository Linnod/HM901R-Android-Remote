import { $ } from "./ui.js";
import { addPage, comparison, dischargeAxis, eligible, historyGroups, historyRing, sampleTime } from "./history-model.js";
import { makePlots } from "./history-plot.js";

const reasons = ["Player turned on", "Full charge detected", "Daily reading", "Battery monitor reset or settings changed"];
const signed = ma => (ma > 0 ? "+" : "") + ma.toFixed(1) + " mA";

// The service owns the attempt count. Leave the command queue free during backoff.
export async function readHistoryPage(api, ring, position, active) {
  while (active()) {
    const reply = await api.request("batteryHistoryPage", {ring, position}, active);
    if (!active()) return;
    if (reply?.error || !reply?.page) throw new Error(reply?.error || "Gap in history. Refresh to retry.");
    if (!reply.page.retryAfterMs) return reply.page;
    await new Promise(resolve => setTimeout(resolve, reply.page.retryAfterMs));
  }
}

function readings(point) {
  const g = point.values;
  const rows = [];
  if (g) {
    rows.push(["Event", reasons.filter((_, i) => point.reason & (1 << i)).join(" · ")],
      ["Design capacity", g.design_capacity_mAh + " mAh"],
      ["Health estimate", g.age_pct.toFixed(2) + "%"],
      ["Charge level", g.rep_soc_pct.toFixed(2) + "%"], ["Current", signed(g.current_mA)],
      ["Temperature", g.temperature_C.toFixed(1) + " °C"]);
  } else {
    if (point.first) rows.push(["Event", "Player turned on"]);
    if (point.closing) rows.push(["Event", "Player shutting down"]);
    rows.push(["Voltage-based charge", point.vf.toFixed(2) + "%"], ["Remaining charge", point.remaining + " mAh"],
      ["Average current", signed(point.avg)], ["Playback", ["Stopped", "Playing", "Paused"][point.flags & 3]],
      ["USB power", point.flags & 32 ? "Connected" : "Off"]);
  }
  if (!point.utc && point.time) rows.push(["Time", "Estimated from battery timer"]);
  if (point.clockBack) rows.push(["Clock", "Moved back"]);
  if (point.gap) rows.push(["Missing readings", point.lost || "Count unknown"]);
  if (point.reset && !(point.reason & 8)) rows.push(["Battery monitor", "Reset or settings changed"]);
  return rows.flatMap(([label, value]) => {
    const dt = document.createElement("dt"), dd = document.createElement("dd");
    dt.textContent = label;
    dd.textContent = value;
    return [dt, dd];
  });
}

export function setupHistoryPull(page, pull, hint, refresh) {
  let start;
  function reset() {
    start = null;
    pull.removeAttribute("data-drag");
    pull.removeAttribute("data-ready");
    pull.style.removeProperty("height");
  }
  page.addEventListener("touchstart", event => {
    reset();
    if (event.touches.length !== 1 || page.scrollTop > 0 || page.inert ||
        page.getAttribute("aria-busy") === "true" || event.target.closest("input,select,label")) return;
    const touch = event.touches[0];
    start = {x:touch.clientX, y:touch.clientY};
  }, {passive:true});
  page.addEventListener("touchmove", event => {
    if (!start) return;
    if (event.touches.length !== 1 || !event.cancelable || page.scrollTop > 0) return reset();
    const dx = Math.abs(event.touches[0].clientX - start.x);
    const dy = event.touches[0].clientY - start.y;
    if (!start.drag) {
      if (Math.max(dx, Math.abs(dy)) < 6) return;
      if (dy <= dx) return reset();
      start.drag = true;
      pull.setAttribute("data-drag", "");
    }
    event.preventDefault();
    start.ready = dy >= 64;
    pull.toggleAttribute("data-ready", start.ready);
    pull.style.height = Math.min(86, Math.max(0, dy * .85)) + "px";
    pull.style.setProperty("--turn", dy * 4 + "deg");
    hint.textContent = start.ready ? "Release to refresh" : "Pull down to refresh";
  }, {passive:false});
  page.addEventListener("touchcancel", reset);
  page.addEventListener("touchend", () => {
    const ready = start?.ready && !page.inert && !page.hidden;
    reset();
    if (ready) refresh();
  });
  return reset;
}

export function setupBatteryHistory(session, api, pages) {
  const status = $("historyStatus"), more = $("historyMore");
  const page = $("batteryHistory"), pull = $("historyPull"), hint = $("historyHint");
  const picker = $("historyGroup"), slider = $("historyPoint"), plots = $("historyPlots");
  const include = $("historyComparable"), replacement = $("historyReplacement");
  const tabs = [$("historyCurve"), $("historyHealth")];
  const included = new Set(), replacements = new Set();
  let rings, tab = 0, groups, points, draw, generation = 0, loading, error;

  function select(index) {
    const point = points[index];
    rings[tab].selected = point;
    slider.value = index;
    $("historyPrev").disabled = index === 0;
    $("historyNext").disabled = index === points.length - 1;
    $("historyTime").textContent = sampleTime(point);
    $("historyIndex").textContent = (index + 1) + " / " + points.length;
    slider.setAttribute("aria-valuetext", $("historyTime").textContent);
    $("historyReadings").replaceChildren(...readings(point));
    if (tab) {
      $("historyInclude").hidden = !eligible(point);
      include.checked = included.has(point.key);
      replacement.checked = replacements.has(point.key);
      const trend = comparison(points, point, included);
      $("historyTrend").textContent = trend ?
        "Estimated cell capacity changed by " + (trend.change > 0 ? "+" : "") + trend.change.toFixed(2) +
        "% compared with the first three selected readings (median " + trend.median + " mAh)." :
        "Select full-charge readings with similar charge levels, current and temperature. The fourth and later readings show the change from the median of the first three.";
    }
    draw(index);
  }

  function showGroup(index, selected) {
    picker.selectedIndex = index;
    const group = groups[index];
    points = group.points;
    const axis = tab ? null : dischargeAxis(points);
    const gaps = points.filter(p => p.gap).length;
    $("historyNote").textContent = tab ?
      [group.reason, "Usable capacity varies with load and temperature. Compare cell capacity across charge cycles to track aging."].filter(Boolean).join(" · ") :
      [axis.undated === points.length ? "Recording order" : "Local time",
        axis.undated && axis.undated + " undated", gaps && gaps + (gaps === 1 ? " gap" : " gaps")].filter(Boolean).join(" · ");
    slider.max = points.length - 1;
    slider.disabled = points.length === 1;
    const ring = rings[tab];
    draw = makePlots(plots, points, axis, select, ring.view, (view, first, last) => {
      ring.view = view;
      if (error) return;
      status.textContent = view ? (first + 1) + "–" + (last + 1) + " · Double-tap to reset" :
        ring.next === "0" ? "All available readings" : "Latest readings";
    });
    select(selected ? points.indexOf(selected) : points.length - 1);
  }

  function showStatus() {
    const ring = rings?.[tab];
    page.setAttribute("aria-busy", String(!!loading));
    more.hidden = !!error || !ring || ring.next === "0";
    more.disabled = loading;
    more.textContent = loading ? "Reading…" : "Load older readings";
    status.toggleAttribute("data-error", !!error);
    if (error || !ring?.pages.size) status.textContent = error ||
      "No saved " + (tab ? "health readings" : "discharge readings") + " yet. Pull down to refresh.";
  }

  function render() {
    showStatus();
    const ring = rings?.[tab];
    $("historyView").hidden = !ring?.pages.size;
    $("historyComparison").hidden = !tab;
    if (!ring?.pages.size) {
      draw = points = groups = null;
      plots.replaceChildren();
      return;
    }
    groups = historyGroups(ring, !!tab, replacements);
    $("historySeries").hidden = groups.length < 2;
    if (tab) picker.replaceChildren(...groups.map(({points}, i) => new Option(
      "#" + (groups.length - i) + " · " + points[0].values.cycles.toFixed(2) +
      "–" + points.at(-1).values.cycles.toFixed(2) + " cycles", String(i))));
    const index = groups.findIndex(g => g.points.includes(ring.selected));
    showGroup(Math.max(0, index), index < 0 ? null : ring.selected);
  }

  // Yield to the existing command queue after each sector. Closing or changing
  // connections invalidates all completions, including a late INFO response.
  async function load(older = false) {
    if (loading) return;
    resetPull();
    const scroll = older ? page.scrollTop : 0;
    pull.setAttribute("data-busy", "");
    pull.removeAttribute("aria-hidden");
    hint.textContent = "Reading history…";
    const token = ++generation, version = session.version;
    const active = () => token === generation && session.connected && session.version === version;
    const first = tab;
    loading = true;
    error = "";
    page.setAttribute("aria-busy", "true");
    draw = null;
    let batch;
    try {
      if (!older) {
        rings = null;
        included.clear();
        const reply = await api.request("batteryHistoryInfo", {}, active);
        if (!active()) return;
        const info = reply?.history;
        if (!info) throw new Error(reply?.error || "Cannot read history. Refresh to retry.");
        if (info.phase === 5) throw new Error("Player journal fault " + info.error + ". Refresh to retry.");
        if (info.phase !== 4) throw new Error("Journal starting. Refresh shortly.");
        batch = [historyRing(info.curve), historyRing(info.health)];
      } else {
        const ring = rings[first];
        batch = rings.slice();
        batch[first] = {...ring, pages:new Map(ring.pages)};
      }
      const order = older ? [first] : [first, 1 - first];
      for (let i = 0; i < (older ? 48 : 16); i++) {
        for (const ring of order) {
          const state = batch[ring];
          if (state.next === "0") continue;
          const page = await readHistoryPage(api, ring, state.next, active);
          if (!active()) return;
          addPage(state, page);
        }
      }
      rings = batch;
    } catch (e) {
      if (active()) error = e.message;
    } finally {
      if (active()) {
        loading = false;
        pull.removeAttribute("data-busy");
        pull.setAttribute("aria-hidden", "true");
        render();
        page.scrollTop = error ? 0 : scroll;
      }
    }
  }

  function switchTab(index) {
    tab = index;
    tabs.forEach((button, i) => button.setAttribute("aria-pressed", String(i === tab)));
    render();
  }
  tabs.forEach((button, i) => button.onclick = () => switchTab(i));
  picker.onchange = () => showGroup(picker.selectedIndex);
  slider.oninput = () => select(+slider.value);
  $("historyPrev").onclick = () => select(+slider.value - 1);
  $("historyNext").onclick = () => select(+slider.value + 1);
  include.onchange = () => {
    const point = points[+slider.value];
    if (include.checked) included.add(point.key);
    else included.delete(point.key);
    select(+slider.value);
  };
  replacement.onchange = () => {
    const point = points[+slider.value];
    if (replacement.checked) replacements.add(point.key);
    else replacements.delete(point.key);
    included.clear();
    render();
  };
  new ResizeObserver(() => draw?.(+slider.value)).observe(plots);
  const resetPull = setupHistoryPull(page, pull, hint, () => load());
  more.onclick = () => load(true);
  pages.register("batteryHistory", {
    open() {
      switchTab(0);
      return load();
    },
    close() {
      generation++;
      loading = false;
      resetPull();
      pull.removeAttribute("data-busy");
      pull.setAttribute("aria-hidden", "true");
      rings = points = groups = draw = null;
      included.clear();
      replacements.clear();
      plots.replaceChildren();
    }
  });
}
