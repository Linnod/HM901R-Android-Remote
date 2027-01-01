// Move the real editor, keeping its scroll position, inputs and preview alive.
export function settingsMotion(dialog, back, layers = () => [dialog]) {
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  let drag, frame, moving, behind, position = 0, leaving = false;

  function paint(x) {
    position = x;
    moving.style.transform = "translate3d(" + (100 * x) + "%,0,0)";
    if (behind) {
      behind.style.transform = "translate3d(" + (16 * (x - 1)) + "%,0,0)";
      behind.style.opacity = .58 + .42 * x;
    }
  }

  function reset() {
    cancelAnimationFrame(frame);
    if (moving) moving.style.transform = "";
    if (behind) behind.style.transform = behind.style.opacity = "";
    if (leaving) dialog.inert = false;
    drag = moving = behind = null;
    position = 0;
    leaving = false;
  }

  function settle(end, done) {
    cancelAnimationFrame(frame);
    drag = null;
    const start = position, began = performance.now();
    const duration = 105 + Math.abs(start - end) * 125;
    function tick(now) {
      const t = Math.max(0, (now - began) / duration);
      if (reduced.matches || t >= 1 || start === end) {
        reset();
        done?.();
        return;
      }
      paint(end + (start - end) * (1 - t) ** 3.55);
      frame = requestAnimationFrame(tick);
    }
    tick(began);
  }

  function enter(full = false) {
    reset();
    [moving, behind] = full ? [dialog] : layers();
    position = 1;
    settle(0);
  }

  function exit(done, full = false) {
    if (leaving) return;
    const [page, parent] = full ? [dialog] : layers();
    if (moving !== page) reset();
    moving = page;
    behind = parent;
    leaving = true;
    if (page === dialog) dialog.inert = true;
    settle(1, done);
  }

  dialog.addEventListener("pointerdown", event => {
    if (leaving || back.disabled || !event.isPrimary || event.button ||
        event.target.closest("input:not([type=radio],[type=checkbox]),select,#historyPlots canvas") ||
        (event.target.matches(".lineSample") && event.target.scrollWidth > event.target.clientWidth) ||
        dialog.querySelector(":popover-open")) return;
    if (moving) reset();
    drag = {id:event.pointerId, x:event.clientX, y:event.clientY, last:event.clientX, time:event.timeStamp};
  });
  dialog.addEventListener("pointermove", event => {
    if (event.pointerId !== drag?.id) return;
    if (event.target.closest(".lineDragging")) {
      drag = null;
      return;
    }
    const dx = event.clientX - drag.x, dy = Math.abs(event.clientY - drag.y);
    if (!drag.started) {
      if (Math.max(Math.abs(dx), dy) < 8) return;
      if (dx <= dy || back.disabled) {
        drag = null;
        return;
      }
      drag.started = true;
      dialog.setPointerCapture(event.pointerId);
      cancelAnimationFrame(frame);
      [moving, behind] = layers();
    }
    if (event.timeStamp > drag.time) drag.speed = (event.clientX - drag.last) / (event.timeStamp - drag.time);
    drag.last = event.clientX;
    drag.time = event.timeStamp;
    if (!reduced.matches) paint(Math.max(0, Math.min(1, dx / dialog.clientWidth)));
  });
  // Don't let a horizontal fling consume the first tap on the previous page.
  dialog.addEventListener("touchmove", event => {
    if (drag?.started && event.cancelable) event.preventDefault();
  }, {passive:false});
  function release(event) {
    const start = drag;
    if (event.pointerId !== start?.id) return;
    drag = null;
    if (!start.started) return;
    const dx = event.clientX - start.x;
    const speed = event.timeStamp - start.time < 90 ? start.speed || 0 : 0;
    if (event.type === "pointerup" && speed > -.45 &&
        (dx > Math.min(60, dialog.clientWidth * .21) || (dx > 20 && speed > .52)) &&
        dialog.dispatchEvent(new Event("cancel", {cancelable:true}))) back.click();
    if (!leaving && moving) settle(0);
  }
  dialog.addEventListener("pointerup", release);
  dialog.addEventListener("pointercancel", release);
  dialog.addEventListener("lostpointercapture", event => { if (event.target === dialog) release(event); });
  dialog.addEventListener("keydown", event => {
    if (event.key !== "Escape" || event.defaultPrevented || dialog.querySelector(":popover-open")) return;
    event.preventDefault();
    if (dialog.dispatchEvent(new Event("cancel", {cancelable:true}))) back.click();
  });
  dialog.addEventListener("close", () => { if (!dialog.open) reset(); });
  return {enter, exit, reset, get leaving() { return leaving; }};
}
