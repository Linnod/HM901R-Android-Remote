import { $, showCover } from "./ui.js";
import { createArtGallery } from "./art-gallery.js";

// A row can leave the window and return long after its album's choice changed.
const changes = new Map();
export function coverFor(track) {
  const value = changes.get(track?.artKey);
  if (value === "auto" || value === "vinyl") return;
  return value || track?.cover;
}

export function albumCover(el, track, lazy = false) {
  if (track?.artKey) el.dataset.artKey = track.artKey;
  else delete el.dataset.artKey;
  showCover(el, coverFor(track), lazy);
}

// Reuse the decoded cover. A tiny, pre-blurred canvas follows the player
// during swipes without filtering a full screen texture on every frame.
function setupBackdrop() {
  const art = $("art"), layer = $("coverBackdrop"), enabled = $("coverBackground");
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  enabled.checked = localStorage.getItem("hm901rCoverBackground") !== "off";
  function paint() {
    const image = art.querySelector("img");
    if (!enabled.checked || !image) {
      layer.classList.remove("active");
      return;
    }
    if (!image.classList.contains("loaded")) return;
    if (layer.coverUrl !== image.src) {
      const tile = document.createElement("canvas");
      tile.width = tile.height = 96;
      const ctx = tile.getContext("2d");
      if (!ctx) return;
      ctx.filter = "blur(5px) saturate(145%)";
      // Extend the edges past the blur radius to keep all four corners filled.
      ctx.drawImage(image, -14, -14, 124, 124);
      const previous = layer.lastElementChild;
      layer.coverUrl = image.src;
      layer.append(tile);
      if (previous && layer.classList.contains("active") && !reduced.matches) {
        tile.animate([{opacity:0}, {opacity:1}], {duration:480, easing:"ease"})
          .onfinish = () => previous.remove();
      } else previous?.remove();
    }
    layer.classList.add("active");
  }
  enabled.onchange = () => {
    localStorage.setItem("hm901rCoverBackground", enabled.checked ? "on" : "off");
    paint();
  };
  new MutationObserver(paint).observe(art, {
    childList:true, subtree:true, attributes:true, attributeFilter:["class"]
  });
  paint();
}

export function setupArtwork() {
  setupBackdrop();
  const send = request => Android.artwork?.(JSON.stringify(request));
  const gallery = createArtGallery(send);
  const download = $("artDownload"), wifi = $("artWifi");
  const target = $("enlargeCover"), large = $("largeCover");
  const pane = $("screen");
  let current, previous, timer, press, held = false;
  function refreshButton() {
    target.setAttribute("aria-label", coverFor(current) ? "Enlarge cover. Hold to choose artwork" : "Choose album artwork");
    target.classList.toggle("chooseArt", !!current?.artKey);
  }
  window.remoteArtwork = event => {
    if (event.type === "settings") {
      download.checked = event.enabled;
      wifi.checked = event.wifi;
      wifi.disabled = !event.enabled;
      previous = null;
      schedule();
    } else if (event.type === "cover") {
      changes.set(event.key, event.value);
      if (current?.artKey === event.key) {
        if (large.matches(":popover-open")) large.hidePopover();
        refreshButton();
      }
      for (const el of document.querySelectorAll("[data-art-key]")) {
        if (el.dataset.artKey !== event.key) continue;
        showCover(el, coverFor({artKey:event.key}), el.classList.contains("rowArt"));
      }
    } else gallery.update(event);
  };
  download.onchange = wifi.onchange = () => {
    wifi.disabled = !download.checked;
    send({action:"settings", enabled:download.checked, wifi:wifi.checked});
  };

  function show() {
    if (!current?.artKey || gallery.visible || pane.dataset.page === "device") return;
    if (large.matches(":popover-open")) large.hidePopover();
    gallery.open({...current, cover:coverFor(current)});
  }
  document.addEventListener("choose-album-art", ({detail:item}) => {
    gallery.open({...item, cover:coverFor(item), audio:{tags:item.albumTags}});
  });
  // A swipe must be free to take over, even before a long press completes.
  function cancel() {
    clearTimeout(press?.timer);
    press = null;
  }
  for (const area of [target, $("miniPin"), large]) {
    area.addEventListener("pointerdown", event => {
      cancel();
      held = false;
      if (!current?.artKey || !event.isPrimary || event.button !== 0) return;
      const key = current.artKey;
      press = {x:event.clientX, y:event.clientY, timer:setTimeout(() => {
        if (current?.artKey !== key) return;
        held = true;
        Android.longPressFeedback?.();
        show();
      }, 460)};
    });
    area.addEventListener("contextmenu", event => {
      event.preventDefault();
      if (event.pointerType !== "touch" && !held && !press) show();
    });
    area.addEventListener("click", event => {
      if (held || (area === target && (event.detail === 0 || !coverFor(current)))) {
        event.preventDefault();
        event.stopPropagation();
        if (!held) show();
        held = false;
      }
    }, true);
  }
  document.addEventListener("pointermove", e => {
    if (press && Math.hypot(e.clientX - press.x, e.clientY - press.y) > 8) cancel();
  }, true);
  for (const name of ["pointerup", "pointercancel"]) document.addEventListener(name, cancel, true);
  window.addEventListener("blur", cancel);

  // Wait for scrolling to settle. Only send keys for rows actually on screen,
  // never all of the virtual list's offscreen buffer.
  function report() {
    const keys = new Set();
    if (download.checked && !document.hidden && !pane.hidden && !gallery.visible &&
        !$("sorting").open && !$("sidePane").inert) {
      const rows = $($("collection").hidden ? "catalogRows" : "listRows");
      const bounds = rows.getBoundingClientRect();
      for (const el of rows.querySelectorAll("[data-art-key]")) {
        const box = el.getBoundingClientRect();
        if (box.height && box.bottom > bounds.top && box.top < bounds.bottom) keys.add(el.dataset.artKey);
      }
    }
    const ids = [...keys], token = ids.join("/");
    if (token !== previous) send({action:"visible", keys:ids});
    previous = token;
  }
  function schedule() {
    clearTimeout(timer);
    timer = setTimeout(report, 460);
  }
  const observer = new MutationObserver(schedule);
  for (const id of ["catalogRows", "listRows"]) {
    observer.observe($(id), {childList:true});
    $(id).addEventListener("scroll", schedule);
  }
  observer.observe(pane, {attributes:true, attributeFilter:["data-page", "hidden"]});
  for (const id of ["sorting", "artGallery"]) observer.observe($(id), {attributes:true, attributeFilter:["open"]});
  window.addEventListener("resize", schedule);
  document.addEventListener("visibilitychange", schedule);
  send({action:"settings"});

  return (data, changed) => {
    if (changed || !data.mode) {
      cancel();
      changes.clear();
      previous = null;
      if (gallery.visible) gallery.close();
      schedule();
    }
    current = data.track;
    refreshButton();
  };
}
