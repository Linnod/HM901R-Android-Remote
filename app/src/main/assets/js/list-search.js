import { $ } from "./ui.js";

// Both the heading and the search field occupy the same space. Preview a
// pull without changing the query, focus or keyboard until the user lets go.
export function setupListSearch(prefix, resetResults) {
  const input = $(prefix + "Search"), bar = $(prefix + "SearchBar");
  const clear = $(prefix + "SearchClear"), slot = bar.parentElement;
  const heading = slot.firstElementChild;
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  const progress = fraction => slot.style.setProperty("--reveal", fraction);
  function set(open, query = "") {
    if (!open) input.blur();
    slot.classList.remove("pulling");
    heading.inert = open;
    bar.inert = !open;
    input.value = query;
    clear.hidden = !query;
    progress(open ? 1 : 0);
  }
  function show() {
    set(true, input.value);
    input.focus({preventScroll:true});
  }
  function close() {
    const filtered = !!input.value;
    set(false);
    if (filtered) resetResults();
  }
  $(prefix + "SearchClose").onclick = close;
  input.addEventListener("input", () => { clear.hidden = !input.value; });
  clear.onclick = () => {
    input.value = "";
    input.dispatchEvent(new Event("input"));
    input.focus({preventScroll:true});
  };
  return {
    input, set, show, close,
    get open() { return !bar.inert; },
    drag(dy) {
      if (reduced.matches) return;
      slot.classList.add("pulling");
      progress(Math.max(0, Math.min(1, (bar.inert ? 0 : 1) + dy / 86)));
    },
    finish(commit, down) {
      slot.classList.remove("pulling");
      if (!commit) progress(bar.inert ? 0 : 1);
      else if (down) show();
      else close();
    }
  };
}
