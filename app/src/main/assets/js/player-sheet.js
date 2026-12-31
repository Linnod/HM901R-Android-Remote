import { $ } from "./ui.js";
import { playerMotion } from "./player-motion.js";

const onSide = name => name === "library" || name === "queue";
const onPlayer = name => name === "player" || name === "device";

export function setupPlayerSheet(queueView, motion = playerMotion()) {
  const menu = $("deviceMenu"), expand = $("expandPlayer");
  const queue = $("miniQueue"), devices = $("openDeviceMenu");
  let page = "library", origin = "library", gesture;
  let backTarget = "library";

  function access() {
    const expanded = !onSide(page), device = page === "device";
    $("screen").dataset.page = page;
    $("sidePane").inert = expanded;
    $("playerDrawer").inert = !expanded;
    $("fullPlayer").inert = !expanded;
    menu.inert = !device;
    expand.setAttribute("aria-expanded", String(expanded));
    devices.setAttribute("aria-expanded", String(device));
    devices.setAttribute("aria-label", device ? "Close device menu" : "Device menu");
  }
  function canGo(to) {
    if (to === "queue") return !queue.hidden && !queue.disabled;
    return true;
  }
  function previousList() {
    return origin === "queue" && !queue.hidden && !queue.disabled ? "queue" : "library";
  }
  function prepareSide(name, preview = false) {
    if (name === "queue" && $("collection").hidden) queueView.showQueue();
    if (name === "library" && (!preview || !$("collection").hidden)) queueView.showCatalog(preview);
  }
  function go(to, animate = true, vertical = false) {
    if (animate && !canGo(to)) return;
    gesture = null;
    // Only a committed list visit counts. The device menu, settings, and
    // the list temporarily revealed by a horizontal drag don't change it.
    if (onSide(to)) {
      prepareSide(to);
      origin = to;
      backTarget = to === "queue" && onPlayer(page) && !vertical ? "player" : "library";
    } else if (onSide(page) && to === "player") backTarget = page;
    if (onSide(page) && to !== page) document.activeElement?.blur();
    page = to;
    access();
    motion.settle(page, animate, vertical);
  }

  expand.onclick = () => go("player", true, true);
  $("miniPlayer").onclick = event => { if (event.target === event.currentTarget) expand.click(); };
  devices.onclick = () => go(page === "device" ? "player" : "device");
  queue.onclick = () => go(page === "queue" ? "library" : "queue");
  // The catalog's own title handler then reveals the track in the library.
  $("playerDrawer").addEventListener("click", event => {
    if (onSide(page)) return;
    if (event.target.closest("#name")) {
      go("library");
    } else if (page === "device" && !event.target.closest("#devicePanel, button, input")) {
      go("player");
    }
  }, true);
  document.addEventListener("settings-player", () => go("player"));
  $("confirmSync").addEventListener("click", () => go("library"));

  return {
    get page() { return page; },
    reset(playing = false) {
      go(playing ? "player" : "library", false);
      origin = backTarget = "library";
    },
    // The catalog can force a return from a stale queue during a library rebuild.
    syncSide() {
      if (queue.hidden || queue.disabled) origin = "library";
      if (!onSide(page)) return;
      const active = $("collection").hidden ? "library" : "queue";
      if (active !== page) go(active, false);
    },
    back() {
      if (page === "library") return false;
      if (page === "queue" && !$("queueSearchBar").inert) $("queueSearchClose").click();
      else if (page === "player") go(backTarget === "queue" ? previousList() : "library", true, true);
      else if (page === "queue") {
        // Pop the queue only once. A swipe still remembers the last list
        // even after Android Back has consumed this navigation step.
        go(backTarget);
        backTarget = "library";
      } else go("player");
      return true;
    },
    start(up, fromTop = false) {
      let to;
      if (page === "player" && !up) to = fromTop ? "device" : previousList();
      else if (up && (page === "device" || onSide(page))) to = "player";
      if (!to || !canGo(to)) return false;
      if (onSide(to)) prepareSide(to, true);
      gesture = {to, vertical:true, pull:motion.pull(page, to, true), sign:up ? 1 : -1};
      return true;
    },
    startHorizontal(right) {
      let to;
      if (onPlayer(page)) to = right ? "library" : "queue";
      else if (onSide(page)) to = "player";
      if (!to || !canGo(to)) return false;
      if (onSide(to)) prepareSide(to, true);
      const sign = right ? 1 : -1;
      gesture = {to, pull:motion.pull(page, to, false, sign), sign};
      return true;
    },
    drag(delta) { if (gesture) gesture.pull(gesture.sign * delta); },
    finish(commit) {
      if (!gesture) return;
      const {to, vertical} = gesture;
      if (commit && canGo(to)) go(to, true, vertical);
      else if (commit && vertical && to === "queue") go("library", true, true);
      else {
        gesture = null;
        motion.settle(page);
      }
    }
  };
}
