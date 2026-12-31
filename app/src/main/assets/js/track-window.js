// The scrollbar covers the whole library. Only the viewport and a small
// buffer on each side need buttons, formatted metadata and event handlers.
const estimate = 68;
const buffer = 14;

export function trackWindow(rows, items, makeRow) {
  let first = 0, end = 0, pending, lastPosition;
  const size = () => Math.ceil(rows.clientHeight / 40) + 2 * buffer;
  const at = index => rows.children[index - first];

  // Hidden rows have no layout. Keep the last measured anchor while the
  // queue covers the library, including when the WebView saves its state.
  function position() {
    if (pending) return pending;
    if (!rows.clientHeight) return lastPosition;
    const top = rows.scrollTop;
    let index = first, limit = end;
    while (index + 1 < limit) {
      const mid = (index + limit) >>> 1;
      if (at(mid).offsetTop <= top) index = mid;
      else limit = mid;
    }
    lastPosition = {index, offset:top - at(index).offsetTop};
    return lastPosition;
  }

  function range(from, to) {
    const fragment = document.createDocumentFragment();
    for (let i = from; i < to; i++) fragment.append(makeRow(items[i]));
    return fragment;
  }

  function render(index) {
    const count = size();
    const start = Math.max(0, Math.min(index - buffer, items.length - count));
    const stop = Math.min(start + count, items.length);
    if (start === first && stop === end) return;
    if (start >= end || stop <= first) {
      rows.replaceChildren(range(start, stop));
    } else {
      // Keep overlapping nodes alive, including the button under the finger.
      for (let i = first; i < start; i++) rows.firstElementChild.remove();
      for (let i = end; i > stop; i--) rows.lastElementChild.remove();
      if (start < first) rows.prepend(range(start, first));
      if (stop > end) rows.append(range(end, stop));
    }
    first = start;
    end = stop;
    rows.style.setProperty("--above", first * estimate + "px");
    rows.style.setProperty("--below", (items.length - end) * estimate + "px");
  }

  function show(index, offset) {
    render(index);
    const target = at(index);
    // The queue can cover the library while its track order is being built.
    // A hidden scroller ignores scrollTop until it has a viewport again.
    lastPosition = {index, offset};
    pending = rows.clientHeight ? null : lastPosition;
    if (!pending) {
      const shift = offset ?? (target.offsetHeight - rows.clientHeight) / 2;
      rows.scrollTop = target.offsetTop + shift;
    }
    return target;
  }

  function scroll() {
    const height = rows.clientHeight;
    if (!height || !end) return;
    if (pending) return show(pending.index, pending.offset);
    const top = rows.scrollTop;
    if ((!first || top >= at(first + 5).offsetTop) &&
        (end === items.length || top + height <= at(end - 5).offsetTop)) return position();
    // A scrollbar jump can skip the entire window in a single frame.
    const last = at(end - 1), bottom = last.offsetTop + last.offsetHeight;
    if (!top || top + height <= at(first).offsetTop || top >= bottom) {
      const base = top < bottom ? 0 : end;
      const distance = top < bottom ? top : top - bottom;
      const index = Math.min(items.length - 1, base + Math.floor(distance / estimate));
      const tail = top + height >= rows.scrollHeight - 1;
      render(index);
      rows.scrollTop = tail ? rows.scrollHeight : at(index).offsetTop + distance % estimate;
      return position();
    }
    // Titles and the optional second line wrap. Preserve the actual offset
    // of the first visible song when replacing estimates with measured rows.
    const {index} = position();
    const anchor = at(index), oldTop = anchor.offsetTop;
    render(index);
    const shift = anchor.offsetTop - oldTop;
    if (shift) rows.scrollTop = top + shift;
  }

  rows.classList.add("windowed");
  const observer = new ResizeObserver(scroll);
  observer.observe(rows);
  return {
    scroll, show, position,
    restore(position) {
      const index = Math.min(position?.index ?? 0, items.length - 1);
      show(index, position ? position.offset : 0);
    },
    close() {
      observer.disconnect();
      rows.classList.remove("windowed");
      rows.style.removeProperty("--above");
      rows.style.removeProperty("--below");
    }
  };
}
