// The live list stays at its final coordinates during the slide. A tap can
// interrupt it and reach the new row immediately, even after a fast fling.
function picture(rows) {
  const page = document.createElement("div");
  page.className = "tabPage";
  page.inert = true;
  page.style.top = rows.offsetTop + "px";
  const items = rows.children, top = rows.scrollTop, end = top + rows.clientHeight;
  // Skip the buffered rows above the viewport.
  let first = 0, last = items.length;
  while (first < last) {
    const mid = (first + last) >>> 1, row = items[mid];
    if (row.offsetTop + row.offsetHeight <= top) first = mid + 1;
    else last = mid;
  }
  for (let i = first; i < items.length && items[i].offsetTop < end; i++) {
    const row = items[i], copy = row.cloneNode(true);
    Object.assign(copy.style, {position:"absolute", top:row.offsetTop - top + "px",
      left:row.offsetLeft + "px", width:row.offsetWidth + "px"});
    page.append(copy);
  }
  for (const el of page.querySelectorAll("[id]")) el.removeAttribute("id");
  return page;
}

const shift = x => "translate3d(" + x + "px,0,0)";
const easing = "cubic-bezier(.2,.72,.24,1)";

export function tabMotion(rows, buttons) {
  const bar = buttons[0].parentElement, reduced = matchMedia("(prefers-reduced-motion: reduce)");
  let dx = 0, cancel, incomingPage;

  function reset() {
    cancel?.();
    cancel = null;
    if (!dx) return;
    dx = 0;
    rows.style.transform = "";
    bar.classList.remove("pulling");
    bar.style.removeProperty("--pull");
  }
  window.addEventListener("pointerdown", reset, true);
  window.addEventListener("resize", reset);
  reduced.addEventListener("change", reset);

  function drag(distance) {
    if (reduced.matches || !distance) return reset();
    if (!dx) reset();
    const width = rows.clientWidth;
    if (!width) return;
    const active = bar.querySelector('[aria-pressed="true"]');
    const neighbor = distance < 0 ? active?.nextElementSibling : active?.previousElementSibling;
    const fraction = Math.min(1, Math.abs(distance) / width);
    dx = distance / (1 + 2 * fraction) * (neighbor ? 1 : .24);
    rows.style.transform = shift(dx);
    bar.classList.add("pulling");
    bar.style.setProperty("--pull", neighbor ? -Math.sign(dx) * fraction : 0);
  }

  function finish() {
    const start = dx;
    if (!start) return;
    reset();
    const settle = rows.animate({transform:[shift(start), shift(0)]}, {duration:165, easing});
    cancel = () => settle.cancel();
  }

  function switchTo(button, render) {
    const start = dx;
    reset();
    const active = bar.querySelector('[aria-pressed="true"]');
    if (!active || active === button || reduced.matches || !rows.clientWidth) return render();
    const direction = button.offsetLeft > active.offsetLeft ? 1 : -1;
    const old = picture(rows);
    render();
    const next = incomingPage = picture(rows), width = direction * rows.clientWidth;
    rows.after(old, next);
    const timing = {duration:start ? 195 : 235, easing, fill:"both"};
    old.animate({transform:[shift(start), shift(-width)]}, timing);
    const incoming = next.animate({transform:[shift(start + width), shift(0)]}, timing);
    cancel = incoming.onfinish = () => {
      cancel = incoming.onfinish = null;
      incomingPage = null;
      old.remove();
      next.remove();
    };
  }
  // Sorting may finish mid-slide. Replace the spinner without restarting the motion.
  function refresh() {
    if (incomingPage) incomingPage.replaceChildren(...picture(rows).children);
  }
  return {drag, finish, reset, switchTo, refresh};
}
