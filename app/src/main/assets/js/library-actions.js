import { $, notify } from "./ui.js";

export function selection(item, children, sort) {
  if (!item.folder) return {label:"Play only this track", ids:[item.id]};
  if (item.kind) return {
    label:item.kind === "artist" ? "Play all tracks" : "Play album",
    ids:item.tracks.map(track => track.id)
  };
  const collect = row => row.folder
    ? sort([...(children.get(row.id) || [])]).flatMap(collect)
    : [row.id];
  return {label:"Play folder & subfolders", ids:collect(item)};
}

export function setupLibraryActions(rows, describe, play) {
  const menu = $("fileActions"), button = $("playSelection");
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  const items = new WeakMap();
  let hold, held, anchor, motion, closing;

  function cancelHold() {
    clearTimeout(hold?.timer);
    hold = null;
  }

  function place() {
    if (!menu.open || !anchor) return;
    if (!anchor.isConnected) return close();
    const rect = anchor.getBoundingClientRect();
    const x = (rect.left + rect.right - menu.offsetWidth) / 2;
    const above = rect.bottom + menu.offsetHeight + 14 > innerHeight && rect.top > menu.offsetHeight + 14;
    const y = above ? rect.top - menu.offsetHeight - 6 : rect.bottom + 6;
    menu.style.left = Math.max(8, Math.min(x, innerWidth - menu.offsetWidth - 8)) + "px";
    menu.style.top = Math.max(8, Math.min(y, innerHeight - menu.offsetHeight - 8)) + "px";
    menu.style.transformOrigin = above ? "bottom" : "top";
  }

  function close() {
    cancelHold();
    if (!menu.open || closing) return;
    closing = true;
    const {opacity, transform} = getComputedStyle(menu);
    motion?.cancel();
    button.onclick = null;
    anchor = null;
    if (reduced.matches) return menu.close();
    menu.classList.add("leaving");
    motion = menu.animate([{opacity, transform}, {opacity:0, transform:"scale(.92)"}],
      {duration:145, easing:"ease-in", fill:"forwards"});
    motion.onfinish = () => menu.close();
  }

  function open(row, touch, target) {
    cancelHold();
    if (!row?.isConnected || !row.offsetHeight || $("sidePane").inert ||
        document.querySelector("dialog[open], :popover-open:not(#volumePopup)")) return;
    const item = items.get(row);
    if (item.folder && item.artKey && target?.closest(".rowArt")) {
      if (touch) Android.longPressFeedback?.();
      document.dispatchEvent(new CustomEvent("choose-album-art", {detail:item}));
      return;
    }
    const {ids, label} = describe(item);
    if (!ids.length) return notify("No tracks in this folder.");
    anchor = row;
    closing = false;
    const name = item.audio?.tags?.title || item.name;
    $("fileActionName").textContent = item.folder ? name + " · " + ids.length.toLocaleString() +
      (ids.length === 1 ? " track" : " tracks") : name;
    button.querySelector("span").textContent = label;
    button.onclick = () => { close(); play(ids, 0); };
    motion?.cancel();
    menu.classList.remove("leaving");
    menu.showModal();
    place();
    if (touch) Android.longPressFeedback?.();
    if (!reduced.matches) motion = menu.animate(
      [{opacity:0, transform:"scale(.88)"}, {opacity:1, transform:"scale(1)"}],
      {duration:205, easing:"cubic-bezier(.16,.85,.25,1)"});
  }

  menu.oncancel = event => { event.preventDefault(); close(); };
  window.addEventListener("resize", place);
  // Closing the keyboard can resize the results while the menu is opening.
  rows.addEventListener("scroll", () => { cancelHold(); place(); });
  window.addEventListener("blur", cancelHold);
  // Only a stationary single finger can open the menu. Consume that release
  // so WebView never synthesizes the ordinary tap on the original button.
  document.addEventListener("touchstart", event => {
    cancelHold();
    if (event.touches.length !== 1) return;
    held = false;
    const row = event.target.closest("#catalogRows .row");
    if (!items.has(row)) return;
    const {clientX:x, clientY:y} = event.touches[0];
    hold = {x, y, timer:setTimeout(() => {
      held = true;
      open(row, true, event.target);
    }, 460)};
  }, {passive:true});
  rows.addEventListener("touchmove", event => {
    if (!hold) return;
    const finger = event.touches[0];
    if (!finger || Math.hypot(finger.clientX - hold.x, finger.clientY - hold.y) > 8) cancelHold();
  }, {passive:true});
  rows.addEventListener("touchend", event => {
    cancelHold();
    if (held && event.cancelable) event.preventDefault();
    held = false;
  }, {passive:false});
  rows.addEventListener("touchcancel", cancelHold);
  rows.addEventListener("contextmenu", event => {
    const row = event.target.closest(".row");
    if (!items.has(row)) return;
    event.preventDefault();
    if (!hold && !held && event.pointerType !== "touch") open(row, false, event.target);
  });
  return {
    bind(row, item) {
      items.set(row, item);
      row.setAttribute("aria-haspopup", "dialog");
      row.setAttribute("aria-controls", "fileActions");
    },
    close
  };
}
