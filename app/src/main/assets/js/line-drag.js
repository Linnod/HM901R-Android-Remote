import { moveLine } from "./track-layout.js";

const reduced = matchMedia("(prefers-reduced-motion: reduce)");

// Let the WebView scroll normally until a stationary long press takes ownership.
export function setupLineDrag(page, move) {
  let drag, ignoreClick = false;

  function start() {
    const {button, group, id} = drag;
    if (page.hidden || page.inert || !button.isConnected) return cancel();
    drag.items = Array.from(group.children);
    drag.rects = drag.items.map(item => item.getBoundingClientRect());
    drag.from = drag.to = drag.items.indexOf(button);
    drag.scroll = page.scrollTop;
    drag.y = drag.startY;
    button.setPointerCapture(id);
    button.classList.add("lineDragging");
    group.classList.add("reordering");
    ignoreClick = true;
    window.Android?.longPressFeedback?.();
  }

  function paint() {
    const {items, rects, from, y} = drag;
    const source = rects[from];
    const delta = y - drag.startY + page.scrollTop - drag.scroll;
    const offset = Math.max(rects[0].top - source.top, Math.min(delta, rects.at(-1).bottom - source.bottom));
    const first = source.top + offset, last = first + source.height;
    let to = from;
    for (let i = 0; i < rects.length; i++) {
      const center = rects[i].top + rects[i].height / 2;
      if (i < from && first < center) to = Math.min(to, i);
      if (i > from && last > center) to = i;
    }
    drag.to = to;
    items.forEach((item, i) => {
      const shift = i === from ? offset : i >= to && i < from ? source.height :
        i <= to && i > from ? -source.height : 0;
      item.style.transform = "translateY(" + shift + "px)";
    });

    const bounds = page.getBoundingClientRect();
    const step = y < bounds.top + 36 ? -7 : y > bounds.bottom - 36 ? 7 : 0;
    if (step && offset === delta) {
      const before = page.scrollTop;
      page.scrollTop += step;
      if (page.scrollTop !== before) drag.frame = requestAnimationFrame(paint);
    }
  }

  function finish(commit) {
    if (!drag) return false;
    const {timer, id, group, button, items, from, to, frame} = drag;
    drag = null;
    clearTimeout(timer);
    cancelAnimationFrame(frame);
    if (!items) return false;
    if (button.hasPointerCapture(id)) button.releasePointerCapture(id);
    const tops = items.map(item => item.getBoundingClientRect().top);
    group.classList.remove("reordering");
    button.classList.remove("lineDragging");
    for (const item of items) item.style.transform = "";
    if (commit && from !== to) move(group.dataset.view, from, to);
    // Buttons keep their slots. Animate the new contents from the old visual positions.
    if (!reduced.matches && !page.hidden) {
      const previous = commit ? moveLine(tops, from, to) : tops;
      items.forEach((item, i) => {
        const shift = previous[i] - item.getBoundingClientRect().top;
        if (shift) item.animate([{transform:"translateY(" + shift + "px)"}, {transform:"none"}],
          {duration:185, easing:"cubic-bezier(.16,.85,.25,1)"});
      });
    }
    return true;
  }
  const cancel = () => finish(false);

  page.addEventListener("pointerdown", event => {
    if (drag) cancel();
    if (!event.isPrimary || event.button) return;
    ignoreClick = false;
    const button = event.target.closest(".layoutLines button");
    if (!button) return;
    drag = {button, group:button.parentElement, id:event.pointerId, startX:event.clientX,
      startY:event.clientY, timer:setTimeout(start, 440)};
  });
  page.addEventListener("pointermove", event => {
    if (event.pointerId !== drag?.id) return;
    if (!drag.items) {
      if (Math.hypot(event.clientX - drag.startX, event.clientY - drag.startY) >= 8) cancel();
      return;
    }
    drag.y = event.clientY;
    cancelAnimationFrame(drag.frame);
    paint();
  });
  page.addEventListener("touchmove", event => {
    if (drag?.items && event.cancelable) event.preventDefault();
  }, {passive:false});
  page.addEventListener("pointerup", event => {
    if (event.pointerId === drag?.id) finish(true);
  });
  for (const type of ["pointercancel", "lostpointercapture"]) page.addEventListener(type, event => {
    if (event.pointerId === drag?.id) cancel();
  });
  page.addEventListener("contextmenu", event => {
    if (event.target.closest(".layoutLines")) event.preventDefault();
  });
  page.addEventListener("click", event => {
    if (ignoreClick && event.detail && event.target.closest(".layoutLines")) {
      event.preventDefault();
      event.stopPropagation();
    }
  }, true);
  page.addEventListener("keydown", event => {
    const group = event.target.closest(".layoutLines");
    if (!group || !event.altKey || !["ArrowDown", "ArrowUp"].includes(event.key)) return;
    event.preventDefault();
    const from = Array.from(group.children).indexOf(event.target);
    const to = from + (event.key === "ArrowUp" ? -1 : 1);
    if (from < 0 || !group.children[to]) return;
    move(group.dataset.view, from, to);
    group.children[to].focus();
  });
  page.addEventListener("scroll", () => { if (!drag?.items) cancel(); });
  window.addEventListener("blur", cancel);
  window.addEventListener("resize", cancel);
  return cancel;
}
