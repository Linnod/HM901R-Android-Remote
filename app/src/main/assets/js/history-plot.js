const curves = [
  ["Charge level", "rep", "%", 2],
  ["Voltage", "mv", "mV", 1, "#90ceff"],
  ["Current", "ma", "mA", 1, "#ffc187"]
];
const estimates = [
  ["Usable capacity", "full_capacity_mAh", "mAh", 1],
  ["Estimated cell capacity", "nominal_capacity_mAh", "mAh", 1, "#90ceff"],
  ["Charge cycles", "cycles", "", 2, "#ffc187"]
];

// Harmonic mean slopes keep each cubic between its two measurements.
// Equal cycle counts form a vertical segment with no shared tangent.
export function traceHistory(path, area, points, px, py, zero) {
  const slope = i => {
    if (!i || i >= points.length || points[i].cut) return 0;
    const dx = px(i) - px(i - 1);
    return dx > 0 ? (py(points[i]) - py(points[i - 1])) / dx : 0;
  };
  let start, previousSlope;
  for (let i = 0; i < points.length; i++) {
    const x = px(i), y = py(points[i]);
    const first = !i || points[i].cut;
    const last = i === points.length - 1 || points[i + 1].cut;
    const a = slope(i), b = slope(i + 1);
    const tangent = first ? b : last ? a : a * b > 0 ? 2 * a * b / (a + b) : 0;
    if (first) {
      start = x;
      path.moveTo(x, y);
      area?.moveTo(x, y);
    } else {
      const prev = px(i - 1), dx = (x - prev) / 3;
      const y1 = py(points[i - 1]) + dx * previousSlope, y2 = y - dx * tangent;
      path.bezierCurveTo(prev + dx, y1, x - dx, y2, x, y);
      area?.bezierCurveTo(prev + dx, y1, x - dx, y2, x, y);
    }
    if (last && area) {
      area.lineTo(x, zero);
      area.lineTo(start, zero);
      area.closePath();
    }
    previousSlope = tangent;
  }
}

// Round both ends outward on the same grid, always including zero.
export function currentTicks(min, max) {
  if (!min && !max) return [-1, 0, 1];
  const target = Math.max(1, (Math.max(0, max) - Math.min(0, min)) / 3);
  const unit = 10 ** Math.floor(Math.log10(target));
  const step = [1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10].map(n => Math.ceil(n * unit)).find(n => n >= target);
  const first = Math.floor(Math.min(0, min) / step);
  const last = Math.ceil(Math.max(0, max) / step);
  return Array.from({length:last - first + 1}, (_, i) => (first + i) * step);
}

const signed = n => n > 0 ? "+" + n : String(n);

const clamp = (x, low, high) => Math.max(low, Math.min(high, x));

// Keep the same measurements on all three plots, even when their units differ.
export function historyWindow(count, first, last, anchor, scale, shift) {
  if (count < 3) return [0, count - 1];
  const span = clamp(Math.round((last - first) / scale), 1, count - 1);
  const offset = (anchor - first) / Math.max(1, last - first) + shift;
  const start = clamp(Math.round(anchor - span * offset), 0, count - 1 - span);
  return [start, start + span];
}

// The curve uses elapsed calendar time. Health keeps fractional cycles for
// capacities and observation order for the cycle counter itself.
export function makePlots(container, readings, axis, select, view, onWindow) {
  const health = axis === null;
  const root = document.createElement("div");
  container.replaceChildren(root);
  const end = readings.length - 1;
  let first = 0, until = end, selectedIndex, points, last;
  if (view) {
    const a = readings.indexOf(view[0]), b = readings.indexOf(view[1]);
    if (a >= 0 && b > a) [first, until] = [a, b];
  }
  const targets = new Map();
  const plots = (health ? estimates : curves).map(([label, key, unit, digits, color]) => {
    const byCycle = health && key !== "cycles";
    const current = key === "ma";
    const value = p => (health ? p.values : p)[key];
    const x = i => byCycle ? points[i].values.cycles : health ? i : axis.x[first + i];
    const header = document.createElement("div"), output = document.createElement("strong");
    header.className = "historyMetric";
    header.style.setProperty("--plot", color || "var(--accent)");
    header.append(label, output);
    const canvas = document.createElement("canvas");
    if (!health) canvas.className = "datedAxis";
    canvas.setAttribute("role", "img");
    root.append(header);
    if (current) {
      canvas.classList.add("currentAxis");
      const legend = document.createElement("div");
      legend.className = "historyLegend";
      legend.innerHTML = "<span>● Discharge (−)</span><span>● Charge (+)</span>";
      root.append(legend);
    }
    root.append(canvas);
    const ctx = canvas.getContext("2d");
    let left, width, span;
    function nearestIndex(clientX) {
      const ratio = clamp((clientX - canvas.getBoundingClientRect().left - left) / width, 0, 1);
      if (!span) return first + Math.round(ratio * last);
      const target = x(0) + span * ratio;
      let nearest = 0;
      for (let i = 1; i <= last; i++) {
        if (Math.abs(x(i) - target) <= Math.abs(x(nearest) - target)) nearest = i;
      }
      return first + nearest;
    }
    targets.set(canvas, {nearestIndex, width:() => width});

    return index => {
      span = x(last) - x(0);
      const labels = [0, last].map(i => axis ? axis.label(first + i) :
        byCycle ? x(i).toFixed(2) + " cycles" : "#" + (first + i + 1));
      let min = Infinity, max = -Infinity;
      for (const point of points) {
        min = Math.min(min, value(point));
        max = Math.max(max, value(point));
      }
      const ticks = current ? currentTicks(min, max) : null;
      if (current) {
        min = ticks[0];
        max = ticks.at(-1);
      }
      const selected = value(points[index]);
      output.textContent = (current && selected > 0 ? "+" : "") + selected.toFixed(digits) + (unit && unit !== "%" ? " " : "") + unit;
      const style = getComputedStyle(header);
      const muted = style.getPropertyValue("--muted"), line = style.getPropertyValue("--line");
      const ink = color || style.getPropertyValue("--accent");
      const positive = style.getPropertyValue("--accent");
      const pointColor = p => current && value(p) > 0 ? positive : ink;
      if (current) output.style.color = pointColor(points[index]);
      const w = canvas.clientWidth, h = canvas.clientHeight, ratio = devicePixelRatio;
      if (!w) return;
      canvas.width = Math.round(w * ratio);
      canvas.height = Math.round(h * ratio);
      ctx.scale(ratio, ratio);
      ctx.font = "11px system-ui";
      const top = 9, bottom = h - (health ? 24 : 39);
      const places = max - min < 1 ? digits : Math.min(1, digits);
      const high = current ? signed(max) : max.toFixed(places);
      const low = current ? signed(min) : min.toFixed(places);
      left = Math.max(43, ctx.measureText(high).width, ctx.measureText(low).width) + 10;
      width = w - left - 6;
      const px = i => left + width * (span ? (x(i) - x(0)) / span : .5);
      const scale = v => bottom - (bottom - top) * (max === min ? .5 : (v - min) / (max - min));
      const py = p => scale(value(p));
      const zero = scale(0);
      ctx.textBaseline = "middle";
      ctx.textAlign = "right";
      for (const y of current ? ticks.filter(v => v !== 0).map(scale) : [top, (top + bottom) / 2, bottom]) {
        ctx.fillStyle = line;
        ctx.fillRect(left, y, width, 1);
      }
      ctx.fillStyle = muted;
      if (current) {
        for (const v of ticks) ctx.fillText(signed(v), left - 7, scale(v));
        ctx.strokeStyle = muted;
        if (min < 0 && max > 0) ctx.setLineDash([4, 3]);
        ctx.beginPath();
        ctx.moveTo(left, zero);
        ctx.lineTo(left + width, zero);
        ctx.stroke();
        ctx.setLineDash([]);
      } else {
        ctx.fillText(high, left - 7, max === min ? py(points[0]) : top);
        if (max !== min) ctx.fillText(low, left - 7, bottom);
      }
      if (!health) ctx.font = "500 12px system-ui";
      function tick(label, align, at) {
        ctx.textAlign = align;
        const limit = span ? (width - 8) / 2 : width;
        label.split("\n").forEach((line, i) => ctx.fillText(line, at, bottom + 17 + 15 * i, limit));
      }
      if (span) {
        tick(labels[0], "left", left);
        tick(labels[1], "right", w - 3);
      } else tick(labels[0], "center", px(0));
      ctx.strokeStyle = ctx.fillStyle = ink;
      ctx.lineWidth = 1.8;
      const path = new Path2D(), area = current ? new Path2D() : null;
      traceHistory(path, area, points, px, py, zero);
      ctx.lineJoin = "round";
      if (current) {
        // Clip the same curve twice so both fills meet exactly at zero.
        for (const [from, to, tint] of [[0, zero, positive], [zero, h, ink]]) {
          ctx.save();
          ctx.beginPath();
          ctx.rect(0, from, w, to - from);
          ctx.clip();
          ctx.fillStyle = ctx.strokeStyle = tint;
          ctx.globalAlpha = .13;
          ctx.fill(area);
          ctx.globalAlpha = 1;
          ctx.stroke(path);
          ctx.restore();
        }
      } else ctx.stroke(path);
      for (let i = 0; i <= last; i++) {
        const p = points[i];
        const marked = p.gap || p.reset || p.clockBack;
        // A short power-off interval can be narrower than a stroke on a long chart.
        if (marked || (!health && i && p.cut && px(i) - px(i - 1) < 6)) {
          ctx.fillStyle = marked ? "#ff9982" : muted;
          for (let y = top - 4; y <= bottom + 3; y += 6) ctx.fillRect(px(i) - 1, y, 2, 3);
        }
        ctx.fillStyle = ctx.strokeStyle = pointColor(p);
        ctx.beginPath();
        ctx.arc(px(i), py(p), last < 45 ? 2.4 : 1.4, 0, 2 * Math.PI);
        if (!p.time && !health) ctx.stroke();
        else ctx.fill();
      }
      ctx.fillStyle = muted;
      ctx.fillRect(px(index) - .5, top - 4, 1, bottom - top + 8);
      ctx.beginPath();
      ctx.arc(px(index), py(points[index]), 4.5, 0, 2 * Math.PI);
      ctx.fillStyle = pointColor(points[index]);
      ctx.fill();
      ctx.strokeStyle = style.getPropertyValue("--pane");
      ctx.stroke();
      canvas.setAttribute("aria-label", label + " " + low + " to " + high + " " + unit + ", " + labels.join(" to "));
    };
  });
  function draw(index) {
    selectedIndex = index;
    const span = until - first;
    first = clamp(first, index - span, index);
    until = first + span;
    if (!points || points[0] !== readings[first] || points.at(-1) !== readings[until]) {
      const zoomed = first > 0 || until < end;
      points = zoomed ? readings.slice(first, until + 1) : readings;
      onWindow(zoomed ? [readings[first], readings[until]] : null, first, until);
    }
    last = points.length - 1;
    plots.forEach(plot => plot(index - first));
  }
  function move(a, b) {
    if (first === a && until === b) return;
    first = a;
    until = b;
    const index = clamp(selectedIndex, first, until);
    if (index !== selectedIndex) select(index);
    else draw(index);
  }
  let gesture, tap;
  const center = (a,b) => b ? (a.clientX + b.clientX) / 2 : a.clientX;
  const distance = (a,b) => b ? Math.max(1, Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY)) : 1;
  root.addEventListener("touchstart", event => {
    const [a,b] = event.touches;
    const plot = targets.get(a.target);
    gesture = null;
    if (!plot || event.touches.length > 2 || end < 2) return;
    const x = center(a,b);
    gesture = {first, until, x, y:a.clientY, anchor:plot.nearestIndex(x), width:plot.width(),
      distance:distance(a,b), pinch:!!b};
    if (b) {
      tap = null;
      if (event.cancelable) event.preventDefault();
    }
  }, {passive:false});
  root.addEventListener("touchmove", event => {
    const g = gesture;
    if (!g || !event.cancelable) return;
    const [a,b] = event.touches;
    if (!!b !== g.pinch) return;
    const dx = center(a,b) - g.x;
    if (!g.pinch && !g.drag) {
      const dy = a.clientY - g.y;
      if (Math.max(Math.abs(dx), Math.abs(dy)) < 6) return;
      if (Math.abs(dy) >= Math.abs(dx)) {
        gesture = null;
        return;
      }
      g.drag = true;
      tap = null;
    }
    event.preventDefault();
    move(...historyWindow(readings.length, g.first, g.until, g.anchor, distance(a,b) / g.distance, dx / g.width));
  }, {passive:false});
  root.ontouchcancel = root.ontouchend = () => { gesture = null; };
  root.onclick = event => {
    const plot = targets.get(event.target);
    if (!plot) return;
    if (tap && tap.target === event.target && event.timeStamp - tap.timeStamp < 320 &&
        Math.hypot(event.clientX - tap.clientX, event.clientY - tap.clientY) < 28) {
      tap = null;
      move(0, end);
    } else {
      tap = event;
      select(plot.nearestIndex(event.clientX));
    }
  };
  return draw;
}
