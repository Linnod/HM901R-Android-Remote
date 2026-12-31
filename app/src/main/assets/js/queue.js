import { $, listSpinner } from "./ui.js";
import { setupListSearch } from "./list-search.js";

export function setupQueue(session, api, browser) {
  const panel = $("collection"), actions = $("listActions"), rows = $("listRows");
  const mini = $("miniQueue"), status = $("queueStatus");
  const find = setupListSearch("queue", loadQueue), search = find.input;
  const visible = new Map();
  let timer, requested, view;

  function node(tag, text, cls) {
    const el = document.createElement(tag);
    if (text != null) el.textContent = text;
    if (cls) el.className = cls;
    return el;
  }

  function cancel() {
    clearTimeout(timer);
    view = null;
    visible.clear();
  }

  function showQueue(open, preview = false) {
    mini.setAttribute("aria-pressed", String(open));
    mini.setAttribute("aria-label", open ? "Library" : mini.title);
    mini.querySelector("use").setAttribute("href", open ? "#libraryIcon" : "#queueIcon");
    $("miniCount").hidden = open;
    panel.hidden = !open;
    $("catalogPanel").hidden = open;
    // A peek at the library can be cancelled. Keep the queue's actual rows
    // and search intact until a different view is committed.
    if (preview && !open) return;
    if (open && view && view.id === session.order.id) {
      if (view.size) highlight();
      more();
      return;
    }
    cancel();
    find.set(false);
    if (open) loadQueue();
  }

  function highlight(center = false) {
    const {index, count, shuffle} = session.order;
    const moved = view.active != null && view.active !== index;
    if (moved) {
      const previous = visible.get(view.active);
      if (previous) {
        previous.removeAttribute("aria-current");
        browser.selectTrack(previous, false);
      }
    }
    view.active = index;
    const progress = view.scanned < count ? " · Searching " + view.scanned + " / " + count : "";
    const matches = view.query ? " · " + view.total + (view.total === 1 ? " match" : " matches") : "";
    status.textContent = count ? (shuffle ? "Shuffle" : "Playback order") +
      " · " + (index + 1) + " / " + count + matches + progress : "";
    const active = visible.get(index);
    const follow = center || (moved && !$("sidePane").inert);
    if (!active) {
      if (follow && !view.query && count) loadQueue();
      return;
    }
    active.setAttribute("aria-current", "true");
    browser.selectTrack(active, !!session.playback?.mode);
    if (follow) active.scrollIntoView({block:"center"});
  }

  function makeRow({item, index}, id) {
    const row = browser.createRow(item);
    row.dataset.index = index;
    row.onclick = async () => {
      const result = await api.act("queueJump", {id, index});
      if (result?.error && !panel.hidden && view?.id === id) loadQueue();
    };
    visible.set(index, row);
    return row;
  }

  // Keep a small window of actual rows, including variable-height titles.
  // Removing or inserting rows above the viewport must not move the song under the pointer.
  function insert(page) {
    const prepend = page.offset < view.first;
    const items = page.rows.slice(prepend ? 0 : view.end - page.offset);
    if (!items.length) return;
    const size = page.pageSize;
    const extra = visible.size + items.length > 5 * size;
    const anchor = prepend ? rows.firstElementChild : extra ? rows.children[size] : null;
    const top = anchor?.getBoundingClientRect().top;
    const added = items.map(entry => makeRow(entry, page.id));
    if (prepend) {
      rows.prepend(...added);
      view.first = page.offset;
    } else {
      rows.append(...added);
      view.end += added.length;
    }
    if (extra) {
      const remove = prepend ? view.end % size || size : size;
      for (let i = 0; i < remove; i++) {
        const row = prepend ? rows.lastElementChild : rows.firstElementChild;
        visible.delete(Number(row.dataset.index));
        row.remove();
      }
      if (prepend) view.end -= remove;
      else view.first += remove;
    }
    if (anchor) rows.scrollTop += anchor.getBoundingClientRect().top - top;
  }

  function fail(message) {
    cancel();
    rows.inert = false;
    status.textContent = "";
    rows.replaceChildren(node("p", message || "Could not read the queue.", "listEmpty"));
    const retry = node("button", "Retry");
    retry.onclick = () => loadQueue();
    actions.append(retry);
  }

  async function read(offset) {
    const current = view;
    current.busy = true;
    const args = {id:current.id};
    if (offset != null) args.offset = offset;
    if (current.query) args.query = current.query;
    const result = await api.request("queueView", args);
    if (current !== view) return;
    const page = result?.view;
    if (!page || page.id !== current.id) return fail(result?.error);
    const initial = offset == null;
    if (initial) {
      rows.scrollTop = 0;
      rows.inert = false;
      current.first = current.end = page.offset;
      current.size = page.pageSize;
    }
    current.total = page.total;
    current.scanned = page.scanned;
    // A search can read several pages before finding its first match.
    if (!visible.size && page.rows.length) rows.replaceChildren();
    insert(page);
    if (!page.total && page.scanned === session.order.count) {
      rows.replaceChildren(node("p", current.query ? "No matching tracks." : "The queue is empty.", "listEmpty"));
    }
    current.busy = false;
    highlight(initial && !current.query);
    if (current === view) more();
  }

  // At most one page per exchange. Searches continue in playback order, yielding
  // to player commands between reads. Closing or changing the view retires the work.
  function more() {
    if (panel.hidden || !view || view.busy || !view.size) return;
    const {first, end, size, total, scanned} = view;
    const nearStart = rows.scrollTop < rows.clientHeight;
    const nearEnd = rows.scrollHeight - rows.scrollTop < 2 * rows.clientHeight;
    let offset;
    if (nearStart && first) offset = first - size;
    else if (nearEnd && end < total) offset = Math.floor(end / size) * size;
    else if (scanned < session.order.count) offset = Math.floor(Math.max(0, end - 1) / size) * size;
    else return;
    clearTimeout(timer);
    if (api.waiting) timer = setTimeout(more, 50);
    else read(offset);
  }
  rows.onscroll = more;

  function loadQueue() {
    cancel();
    requested = session.order.id;
    view = {id:requested, query:search.value.trim()};
    actions.replaceChildren(node("h2", "Queue"));
    status.textContent = "";
    rows.replaceChildren(listSpinner("Loading queue"));
    return read();
  }

  search.oninput = () => {
    cancel();
    rows.inert = true;
    timer = setTimeout(loadQueue, 120);
  };

  function update(reset) {
    const order = session.order;
    mini.hidden = !session.libraryEnabled;
    $("miniCount").textContent = String(order?.count ?? "…");
    mini.title = order?.readable === false || order?.count == null
      ? "Download the library to show the queue" : "Queue · " + order.count.toLocaleString("en-US") + (order.count === 1 ? " track" : " tracks");
    mini.setAttribute("aria-label", panel.hidden ? mini.title : "Library");
    if (reset) showQueue(false);
    else if (!panel.hidden && requested !== order?.id) loadQueue();
    else if (!panel.hidden && view?.size) highlight();
  }
  update.find = find;
  update.context = () => ({tab:panel.hidden ? "catalog" : "queue"});
  update.showQueue = () => showQueue(true);
  update.showCatalog = preview => showQueue(false, preview);
  return update;
}
