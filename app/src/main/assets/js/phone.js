import { $, notify } from "./ui.js";

// Mirror the controls a user would press, including the guards on pending
// writes, nested confirmations and in-progress edits.
function back(sheet) {
  const popover = document.querySelector(":popover-open");
  if (popover) {
    popover.hidePopover();
    return true;
  }
  const art = $("artPreview") || $("artGallery");
  if (art?.open) {
    art.dispatchEvent(new Event("cancel", {cancelable:true}));
    return true;
  }
  const dialog = ["commandStatus", "actionDialog", "fileActions", "syncDialog", "startupOutputDialog",
    "device", "meter", "sorting"].map($).find(item => item.open);
  if (dialog) {
    if (!dialog.dispatchEvent(new Event("cancel", {cancelable:true}))) return true;
    if (dialog.id === "sorting") $("settingsBack").click();
    else if (dialog.id === "device") $("deviceBack").click();
    else dialog.close();
    return true;
  }
  if (!$("message").hidden) {
    notify("");
    return true;
  }
  if ($("screen").hidden) return false;
  if (sheet?.back()) return true;
  if (!$("collection").hidden) {
    if ($("queueSearchBar").inert) return false;
    $("queueSearchClose").click();
    return true;
  }
  if ($("catalogTools").hidden) return false;
  if (!$("catalogSearchBar").inert) {
    $("catalogSearchClose").click();
    return true;
  }
  if ($("catalogUp").disabled) return false;
  $("catalogUp").click();
  return true;
}

function setupSwipes(sheet, motion, searches) {
  const screen = $("screen"), queue = $("collection"), tabs = $("catalogViews");
  const blocked = () => document.querySelector("dialog[open], :popover-open:not(#volumePopup)");
  let start;

  function cancel() {
    if (start?.kind === "tab") motion.finish();
    else if (start?.kind === "search") start.find.finish(false);
    else if (start?.kind) sheet.finish(false);
    start = null;
  }

  screen.addEventListener("touchstart", event => {
    cancel();
    if (event.touches.length !== 1 || blocked()) return;
    const target = event.target;
    const details = target.closest("#details");
    if (details && details.scrollHeight > details.clientHeight + 1) return;
    const local = !!target.closest("#catalogPath, .searchBar");
    if (!local && target.closest("input, select")) return;
    const player = !!target.closest("#playerDrawer, #transportFooter");
    const tab = !!target.closest("#catalogRows, #catalogViews");
    const list = !!target.closest("#collection, #catalogPanel");
    if (!player && !tab && !list) return;
    if (!player && tab && (!queue.hidden || $("catalogTools").hidden)) return;
    const header = !!target.closest("#catalogViews, #catalogFilter, #listHeader, #queueStatus");
    const rows = target.closest("#catalogRows, #listRows");
    // Test the edge only at touch-down. Scrolling back to the first result
    // must not open search, and scrolling through results must not close it.
    const find = !player && (header || rows?.scrollTop <= 0) &&
      (!queue.hidden || !$("catalogTools").hidden) && searches[sheet.page];
    const {clientX:x, clientY:y} = event.touches[0];
    // Measure the rendered record once. Its top edge follows the device size,
    // orientation and track title, and the gesture keeps its original owner.
    const fromTop = player && sheet.page === "player" &&
      (!!target.closest("#playerHeader") || y < $("art").getBoundingClientRect().top);
    start = {x, y, player, tab, fromTop, find, header, local, page:sheet.page, inQueue:!queue.hidden};
  }, {passive:true});

  // Pick exactly one owner after the initial slop. A list scroll or a path
  // scroll can never turn into a page change half way through the gesture.
  function begin(dx, dy) {
    const horizontal = Math.abs(dx) > Math.abs(dy);
    if (Math.max(Math.abs(dx), Math.abs(dy)) <= Math.max(8, Math.min(Math.abs(dx), Math.abs(dy)) * 1.5)) {
      if (Math.max(Math.abs(dx), Math.abs(dy)) > 18) cancel();
      return false;
    }
    const positive = (horizontal ? dx : dy) > 0;
    start.positive = positive;
    if (!horizontal && start.find && positive !== start.find.open && (positive || start.header)) {
      start.kind = "search";
    } else if (start.local) return cancel();
    else if (!horizontal) {
      if (!start.player || !sheet.start(!positive, start.fromTop)) return cancel();
      start.kind = "vertical";
    } else if (start.tab) {
      const current = tabs.querySelector('[aria-pressed="true"]');
      const next = positive ? current?.previousElementSibling : current?.nextElementSibling;
      if (!next && current && sheet.startHorizontal(positive)) start.kind = "horizontal";
      else {
        start.kind = "tab";
        start.next = next;
      }
    } else {
      if (start.page === "library" && positive && !tabs.firstElementChild.matches('[aria-pressed="true"]')) return cancel();
      if (!sheet.startHorizontal(positive)) return cancel();
      start.kind = "horizontal";
    }
    return true;
  }
  screen.addEventListener("touchcancel", cancel);
  screen.addEventListener("touchmove", event => {
    if (!start) return;
    if (event.touches.length !== 1 || sheet.page !== start.page || (!start.kind && blocked())) return cancel();
    const dx = event.touches[0].clientX - start.x, dy = event.touches[0].clientY - start.y;
    if (!start.kind && !begin(dx, dy)) return;
    if (event.cancelable) event.preventDefault();
    if (start.kind === "search") start.find.drag(dy);
    else if (start.kind === "tab") motion.drag(dx);
    else sheet.drag(start.kind === "vertical" ? -dy : dx);
  }, {passive:false});
  screen.addEventListener("touchend", event => {
    if (!start || event.touches.length || event.changedTouches.length !== 1 ||
        screen.hidden || sheet.page !== start.page || blocked() ||
        (!start.player && start.inQueue === queue.hidden)) return cancel();
    const dx = event.changedTouches[0].clientX - start.x, dy = event.changedTouches[0].clientY - start.y;
    // Queue's search field is right against the status bar: a finger
    // starting in the middle may only have 22 pixels of travel upwards.
    const distance = start.header && start.find?.open && dy < 0 && -dy > Math.abs(dx)
      ? Math.min(44, Math.max(16, start.y * .65)) : 44;
    if (!start.kind && (Math.max(Math.abs(dx), Math.abs(dy)) < distance || !begin(dx, dy))) return cancel();
    const {kind, positive, next, find} = start;
    start = null;
    const vertical = kind === "vertical" || kind === "search";
    const along = vertical ? dy : dx, across = vertical ? dx : dy;
    const commit = positive === (along > 0) && Math.abs(along) >= Math.max(distance, 1.5 * Math.abs(across));
    if (event.cancelable) event.preventDefault();
    if (kind === "search") return find.finish(commit, positive);
    if (kind !== "tab") return sheet.finish(commit);
    if (!commit || !next || $("catalogTools").hidden) return motion.finish();
    $("catalogSearch").blur();
    next.click();
  }, {passive:false});
}

export function setupPhone(sheet, motion, searches = {}) {
  window.remoteBack = () => back(sheet);
  setupSwipes(sheet, motion, searches);
  document.addEventListener("keydown", event => {
    const find = searches[sheet?.page];
    if (!find || event.defaultPrevented || event.repeat || event.isComposing || event.altKey || event.metaKey ||
        $("screen").hidden || (sheet.page === "library" && $("catalogTools").hidden) ||
        document.querySelector("dialog[open], :popover-open")) return;
    if (event.key === "Escape" && find.open) {
      event.preventDefault();
      find.close();
    } else if ((event.key === "/" && event.target !== find.input) || (event.ctrlKey && event.key === "f")) {
      event.preventDefault();
      find.show();
    }
  });
  $("shareLog").onclick = () => Android.shareLog();
  $("clearLog").onclick = () => Android.clearLog();

  // The keyboard may resize the dialog after WebView has already focused
  // a setting. Keep its input visible within the scrolled editor.
  function revealEditor() {
    const input = document.activeElement;
    if (!input?.matches(".ime #sorting input:is([type=number],[type=text],:not([type])):focus")) return;
    requestAnimationFrame(() => {
      if (document.activeElement === input) input.scrollIntoView({block:"center", inline:"nearest"});
    });
  }
  window.addEventListener("resize", revealEditor);
  document.addEventListener("focusin", revealEditor);

  for (const id of ["catalogSearch", "queueSearch"]) {
    const input = $(id);
    input.enterKeyHint = "search";
    input.addEventListener("keydown", event => {
      if (event.key === "Enter" && !event.isComposing) input.blur();
    });
  }
  return "Tap the record to connect via Bluetooth";
}
