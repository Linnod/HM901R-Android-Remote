import { $ } from "./ui.js";

const clamp = (n, low = 0, high = 1) => Math.max(low, Math.min(high, n));
const translate = (x, y) => "translate3d(" + x + "px," + y + "px,0)";
const side = page => page === "library" ? 1 : page === "queue" ? -1 : 0;
const position = (page, lift = false) => ({
  x: lift ? 0 : side(page),
  y: page === "device" ? -1 : 0,
  m: lift && side(page) ? 1 : 0
});
function between(from, to, t) {
  const value = key => from[key] + (to[key] - from[key]) * t;
  return {x:value("x"), y:value("y"), m:value("m")};
}

// A horizontal change carries the whole player. Lifting the mini-player instead
// keeps the list still and moves the disc from its small pin to the full stage.
export function playerMotion() {
  const drawer = $("playerDrawer"), pane = $("sidePane"), header = $("playerHeader");
  const full = $("fullPlayer");
  const panel = $("devicePanel"), toggle = $("openDeviceMenu"), title = $("nowPlayingTitle");
  const arrow = $("menuChevron"), lock = $("holdBadge");
  const mini = $("miniPlayer"), pin = $("miniPin"), target = $("recordTarget"), record = $("art");
  const details = $("details"), menu = $("deviceMenu");
  const controls = [details, $("timeline"), $("buttons")];
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)");
  let geometry, pose = position("library"), frame, direction = 1;
  let mirrored = false;

  function paint(next) {
    pose = next;
    if (!geometry) return;
    const g = geometry, {x, y, m} = pose, d = clamp(-y);
    // At the outer edges the same player enters from the opposite side.
    // Keep x logical so a cancelled drag still settles on the original list.
    const width = mirrored ? -g.width : g.width;
    pane.style.transform = translate(m ? 0 : (x - direction) * width, 0);
    drawer.style.transform = translate(x * width, m * g.travel);
    // Fade the surface, never the rotating disc. At the final frame the pin
    // and the travelling label coincide, so switch them without a crossfade.
    drawer.style.background = m ? "transparent" : "";
    full.style.opacity = clamp(5 * (1 - m));
    pin.style.opacity = m ? 0 : 1;
    // The title makes room for the returning chevron. Both edge buttons
    // stay on the same row, including while reversing an unfinished drag.
    panel.style.transform = translate(0, (d - 1) * g.menuHeight);
    panel.style.opacity = clamp(1 - 2 * m);
    panel.style.setProperty("--reveal", d);
    title.style.opacity = clamp(1 - 3 * d);
    const turn = clamp((d - .2) / .8);
    arrow.style.transform = translate(-g.inset * turn, 0) + " rotate(" + (180 * turn) + "deg) scale(" + (1 + .35 * turn) + ")";
    lock.style.transform = translate((g.inset - 26) * turn, 0);
    // The landscape grid shares spare height equally between its three
    // rows. As the panel descends, move each center by its share of the lost space.
    const shift = g.beside ? g.menuHeight * d : 0;
    controls.forEach((control, i) => {
      const dy = shift * (1 - (i + .5) / controls.length);
      control.style.transform = dy ? translate(0, dy) : "";
    });
    const size = g.size + (g.small - g.size) * m + (g.lower - g.size) * d;
    record.style.transform = translate(g.cx + (g.pinX - g.cx) * m,
      g.cy + (g.pinY - g.cy) * m + g.drop * d) + " scale(" + size / g.size + ")";
  }

  // Read layout only when it changes. Subtract the moving parent's origin to
  // keep resize, rotation, different label heights and the IME out of the pose.
  function measure() {
    if (!drawer.offsetHeight) return;
    const base = drawer.getBoundingClientRect(), end = target.getBoundingClientRect();
    const begin = pin.getBoundingClientRect(), sideBounds = pane.getBoundingClientRect();
    if (!end.width) return;
    const beside = getComputedStyle($("playerBody")).display === "grid";
    const menuHeight = menu.offsetHeight;
    const panelHeight = menuHeight + header.offsetHeight;
    const below = (beside ? base.height : details.offsetTop) - panelHeight;
    const inset = arrow.offsetLeft - (toggle.offsetWidth - arrow.offsetWidth) / 2;
    const cy = end.top + end.height / 2 - base.top;
    const fit = room => room < 54 ? 0 : Math.min(end.width, room - 20);
    const travel = mini.getBoundingClientRect().top - sideBounds.top;
    geometry = {
      width:base.width, menuHeight, inset, beside, travel,
      lower:fit(below), cy, size:end.width,
      drop:panelHeight + below / 2 - cy,
      cx:end.left + end.width / 2 - base.left,
      pinX:begin.left - sideBounds.left + (base.width - sideBounds.width + begin.width) / 2,
      pinY:begin.top - sideBounds.top + begin.height / 2 - travel, small:begin.width
    };
    record.style.width = end.width + "px";
    paint(pose);
  }
  const observer = new ResizeObserver(measure);
  for (const el of [drawer, mini, target, header, toggle, ...controls, menu, $("status")]) observer.observe(el);

  function settle(page, animate = true, vertical = false) {
    cancelAnimationFrame(frame);
    if (!geometry) measure();
    const end = position(page);
    const across = side(page) && pose.x * side(page) < 0;
    if (side(page)) direction = side(page);
    if (vertical && !side(page) && Math.abs(pose.x) === 1) paint({x:0, y:0, m:1});
    const from = pose, began = performance.now();
    // Both a downward fold and a cancelled lift finish at the mini-player.
    // The off-screen resting pose is restored after the last visible frame.
    const dest = side(page) && (vertical || from.m > 0) ? position(page, true) : end;
    const distance = Math.max(...["x","y","m"].map(k => Math.abs(dest[k] - from[k])));
    const duration = 155 + Math.min(distance, 1.5) * 195;
    function rest() {
      mirrored = false;
      paint(end);
    }
    if (!animate || reduced.matches || !distance || !geometry) return rest();
    if (across) {
      // The mini-player's shortcut swaps lists in the same pane. Keep it
      // stationary instead of exposing an empty screen between the two sides.
      rest();
      pane.animate({opacity:[.5, 1]}, {duration:185, easing:"ease-out"});
      return;
    }
    function tick(now) {
      const t = clamp((now - began) / duration);
      if (t === 1) return rest();
      paint(between(from, dest, 1 - Math.pow(1 - t, 3.5)));
      frame = requestAnimationFrame(tick);
    }
    frame = requestAnimationFrame(tick);
  }

  function pull(from, to, vertical, sign) {
    cancelAnimationFrame(frame);
    if (!geometry) measure();
    if (!geometry || reduced.matches) return () => {};
    const folding = vertical && (side(from) || side(to));
    mirrored = !vertical && sign === side(from);
    direction = side(to) || side(from) || direction;
    const start = position(from, folding), end = position(to, folding);
    const distance = !vertical ? geometry.width : folding ? geometry.travel : geometry.menuHeight;
    // Continue an interrupted transition on the same axis.
    const axis = !vertical ? "x" : folding ? "m" : "y";
    const offset = clamp((pose[axis] - start[axis]) / (end[axis] - start[axis]));
    const fraction = folding && side(from) && Math.abs(pose.x) === 1 ? 0 : offset;
    return pixels => paint(between(start, end, clamp(fraction + pixels / Math.max(distance, 1))));
  }
  return {settle, pull};
}
