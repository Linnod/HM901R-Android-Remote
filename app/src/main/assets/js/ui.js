import { settingsMotion } from "./settings-motion.js";

export const $ = id => document.getElementById(id);
let alertTimer;

// Keep the newest folder or the start of the track details visible on resize.
export function scrollLine(el, end = false) {
  function edges() {
    const {scrollLeft, scrollWidth, clientWidth} = el;
    el.classList.toggle("moreLeft", scrollLeft > 1);
    el.classList.toggle("moreRight", scrollWidth - clientWidth - scrollLeft > 1);
  }
  function reset() {
    el.scrollLeft = end ? el.scrollWidth : 0;
    edges();
  }
  el.addEventListener("scroll", edges);
  new ResizeObserver(reset).observe(el);
  return reset;
}

export function listSpinner(label) {
  const spinner = document.createElement("div");
  spinner.className = "loading listSpinner";
  spinner.setAttribute("role", "status");
  spinner.setAttribute("aria-label", label);
  spinner.append($("loadingRecord").content.cloneNode(true));
  return spinner;
}

export function askAction(title, note, label, run) {
  const dialog = $("actionDialog"), confirm = $("confirmAction");
  $("actionTitle").textContent = title;
  $("actionNote").textContent = note;
  $("cancelAction").onclick = () => dialog.close();
  confirm.textContent = label;
  confirm.onclick = () => {
    if (!dialog.open) return;
    dialog.close();
    return run();
  };
  dialog.showModal();
}

export function setupRefreshPull(page, refresh, {blocked, dirty} = {}) {
  const pull = document.createElement("div"), hint = document.createElement("span");
  pull.className = "loading refreshPull";
  pull.setAttribute("aria-hidden", "true");
  pull.append($("loadingRecord").content.cloneNode(true), hint);
  page.prepend(pull);
  const available = () => !page.inert && !page.hidden && page.scrollTop <= 0 &&
    page.getAttribute("aria-busy") !== "true" && !blocked?.();
  let start;
  function reset() {
    start = null;
    pull.removeAttribute("data-drag");
    pull.removeAttribute("data-ready");
    pull.style.removeProperty("height");
  }
  page.addEventListener("touchstart", event => {
    reset();
    if (event.touches.length !== 1 || !available() || event.target.closest("input,select,#batteryHistory label")) return;
    const touch = event.touches[0];
    start = {x:touch.clientX, y:touch.clientY, dirty:dirty?.()};
  }, {passive:true});
  page.addEventListener("touchmove", event => {
    if (!start) return;
    if (event.touches.length !== 1 || !event.cancelable || page.scrollTop > 0) return reset();
    const dx = Math.abs(event.touches[0].clientX - start.x);
    const dy = event.touches[0].clientY - start.y;
    if (!start.drag) {
      if (Math.max(dx, Math.abs(dy)) < 6) return;
      if (dy <= dx) return reset();
      start.drag = true;
      pull.setAttribute("data-drag", "");
    }
    event.preventDefault();
    start.ready = dy >= 64;
    pull.toggleAttribute("data-ready", start.ready);
    pull.style.height = Math.min(86, Math.max(0, dy * .85)) + "px";
    pull.style.setProperty("--turn", dy * 4 + "deg");
    hint.textContent = !start.ready ? "Pull down to refresh" :
      start.dirty ? "Release to discard changes and refresh" : "Release to refresh";
  }, {passive:false});
  page.addEventListener("touchcancel", reset);
  page.addEventListener("touchend", () => {
    const ready = start?.ready && available();
    reset();
    if (ready) refresh();
  });
  return {pull, hint, reset};
}

// Only editors with an explicit save action get Save and Cancel.
export function setupSettings() {
  const dialog = $("sorting"), menu = $("settingsMenu"), title = $("sortTitle"), detail = $("settingsDetail");
  const back = $("settingsBack"), close = $("settingsClose"), cancel = $("settingsCancel");
  const save = $("settingsSave");
  const editors = new Map();
  let active;
  const children = [];
  const motion = settingsMotion(dialog, back, () => {
    const child = children.at(-1);
    return child ? [child.page, child.parent] : active ? [detail, menu] : [dialog];
  });

  function lock(busy) {
    back.disabled = cancel.disabled = close.disabled = busy;
  }

  function librarySummary() {
    const count = $("libraryTracks").textContent;
    $("librarySummary").textContent = $("libraryStats").hidden ? "" : count + (count === "1" ? " track" : " tracks");
  }
  new MutationObserver(librarySummary).observe($("libraryStats"), {attributes:true, attributeFilter:["hidden"]});

  // Native preferences are read on demand. Only show confirmed values from this connection.
  function remember(page, saved) {
    const fields = page.querySelector("fieldset");
    if (!page.dataset.settings || (!saved && fields.disabled)) return;
    const values = fields.elements;
    if (page.id === "idleSettings") $("idleSummary").textContent = +values.minutes.value ? values.minutes.value + " min" : "Off";
    if (page.id === "ledSettings") $("ledSummary").textContent =
      values.duration_s.disabled ? "" : values.duration_s.value + " s";
    if (page.id === "startupSettings") $("startupSummary").textContent =
      values.auto_resume.checked && !values.auto_resume.disabled ? "Auto-resume" : values.volume_mode.selectedOptions[0].textContent;
  }

  // Keep the parent in place under its subpage, including during a back swipe.
  function leaveChild() {
    const {entry, page, parent, heading, backLabel} = children.pop();
    page.hidden = true;
    page.inert = parent.inert = false;
    editors.get(page.id)?.close?.();
    title.textContent = heading;
    back.setAttribute("aria-label", backLabel);
    if (dialog.open) entry.focus({preventScroll:true});
  }
  function leave() {
    motion.reset();
    if (!active) return;
    while (children.length) leaveChild();
    const {page, entry, status, editor, scroll, saved} = active;
    editor.resetPull?.();
    active = null;
    page.hidden = true;
    editor.close?.(saved);
    remember(page, saved);
    if (status) entry.insertBefore(status, entry.lastChild);
    lock(false);
    detail.hidden = $("settingsActions").hidden = true;
    title.textContent = "Settings";
    back.setAttribute("aria-label", menuBackLabel());
    menu.inert = false;
    menu.scrollTop = scroll;
    if (dialog.open) {
      librarySummary();
      (entry.hidden ? back : entry).focus({preventScroll:true});
    }
  }

  function menuBackLabel() {
    return close.hidden ? "Back to connection screen" : "Back to device menu";
  }

  function reset(connected) {
    leave();
    menu.classList.toggle("localOnly", !connected);
    close.hidden = !connected;
    back.setAttribute("aria-label", menuBackLabel());
    for (const id of ["idleSummary", "powerSavingSummary", "startupSummary", "ledSummary"]) $(id).textContent = "";
  }

  function open(id) {
    if (dialog.open && (active || motion.leaving)) return;
    leave();
    const entry = menu.querySelector(`[aria-controls="${id}"]`);
    const page = $(id), editor = editors.get(id) || {};
    const status = entry.querySelector("#sleepLeft, #holdState");
    active = {page, entry, status, editor, scroll: menu.scrollTop};
    title.textContent = entry.querySelector("span").textContent;
    back.setAttribute("aria-label", "Back to settings");
    if (status) close.before(status);
    menu.inert = true;
    page.hidden = detail.hidden = detail.inert = false;
    const library = id === "librarySettings";
    $("settingsActions").hidden = !library && !editor.save && !editor.read;
    $("catalogDownload").hidden = $("catalogRescan").hidden = !library;
    save.hidden = cancel.hidden = !editor.save;
    save.disabled = true;
    const direct = !dialog.open;
    if (direct) {
      librarySummary();
      dialog.showModal();
    }
    page.scrollTop = 0;
    back.focus({preventScroll:true});
    motion.enter(direct);
    return editor.open?.();
  }

  function pop(saved = false) {
    if (close.disabled || motion.leaving) return;
    if (!active) return motion.exit(() => dialog.close());
    if (children.length) {
      children.at(-1).page.inert = true;
      return motion.exit(leaveChild);
    }
    active.saved = saved;
    detail.inert = true;
    motion.exit(leave);
  }

  detail.addEventListener("click", event => {
    const entry = event.target.closest("button[data-subpage]");
    const parent = children.at(-1)?.page || active?.page;
    if (!entry || motion.leaving || !parent?.contains(entry)) return;
    const page = $(entry.getAttribute("aria-controls"));
    children.push({entry, page, parent, heading:title.textContent, backLabel:back.getAttribute("aria-label")});
    parent.inert = true;
    back.setAttribute("aria-label", "Back to " + title.textContent);
    title.textContent = entry.dataset.title || entry.querySelector("span").textContent;
    page.hidden = false;
    page.scrollTop = 0;
    back.focus({preventScroll:true});
    editors.get(page.id)?.open?.(entry);
    motion.enter();
  });

  for (const entry of menu.querySelectorAll("button")) {
    const arrow = icon("right");
    arrow.setAttribute("aria-hidden", "true");
    entry.append(arrow);
    const id = entry.getAttribute("aria-controls");
    if (id) entry.onclick = () => open(id);
  }
  reset(false);
  $("openWelcomeSettings").onclick = $("sort").onclick = () => {
    leave();
    librarySummary();
    dialog.showModal();
    menu.scrollTop = 0;
    motion.enter();
  };
  back.onclick = cancel.onclick = () => pop();
  save.onclick = () => { if (!save.disabled) return active.editor.save(); };
  dialog.oncancel = event => { if (close.disabled || motion.leaving) event.preventDefault(); };
  dialog.onclose = () => { if (!dialog.open) leave(); };

  const device = $("device"), deviceBack = $("deviceBack"), source = $("source"), diagnostics = $("diagnosticsEntry");
  const deviceMotion = settingsMotion(device, deviceBack);
  function showDevice(entry) {
    device.classList.toggle("diagnosticsOnly", entry === diagnostics);
    $("diagnostics").open = entry === diagnostics;
    $("deviceTitle").textContent = entry.querySelector("span").textContent;
  }
  source.addEventListener("click", () => {
    showDevice(source);
    deviceMotion.enter();
  });
  diagnostics.onclick = () => {
    source.click();
    showDevice(diagnostics);
  };
  deviceBack.onclick = () => deviceMotion.exit(() => {
    device.close();
    dialog.showModal();
    (device.classList.contains("diagnosticsOnly") ? diagnostics : source).focus({preventScroll:true});
  });

  // Keep the native device dialog and its polling/cleanup handlers intact.
  const devicePlayer = device.querySelector("form button:last-child");
  devicePlayer.type = "button";
  devicePlayer.setAttribute("aria-label", "Now playing");
  devicePlayer.replaceChildren(close.firstElementChild.cloneNode(true));
  devicePlayer.onclick = close.onclick = () => {
    if (close.disabled || motion.leaving || deviceMotion.leaving) return;
    document.dispatchEvent(new Event("settings-player"));
    if (device.open) deviceMotion.exit(() => device.close());
    else motion.exit(() => dialog.close(), true);
  };

  function register(id, editor) {
    if (editor.read) {
      editor.resetPull = setupRefreshPull($(id), editor.read, {
        blocked: () => detail.inert || close.disabled || editor.busy?.(),
        dirty: editor.dirty
      }).reset;
    }
    editors.set(id, editor);
  }
  return {register, open, lock, reset, done: () => pop(true)};
}

export function fileSize(bytes) {
  const scale = bytes >= 2 ** 30 ? 3 : bytes >= 2 ** 20 ? 2 : 1;
  return (bytes / 1024 ** scale).toFixed(scale === 3 ? 2 : 1) + ["", " KiB", " MiB", " GiB"][scale];
}

export function tagInfo(audio) {
  const tags = audio?.tags || {};
  const labels = ["Title", "Artist", "Album", "Track", "Album artist", "Disc", "Date", "Genre"];
  const keys = ["title", "artist", "album", "track", "albumArtist", "disc", "date", "genre"];
  const lines = [];
  const values = {};
  keys.forEach((key, index) => {
    if (!tags[key]) return;
    values[key] = tags[key];
    lines.push(labels[index] + " · " + values[key]);
  });
  return {...values, tooltip: lines.join("\n")};
}

export function audioDetails(audio, extension = "") {
  if (!audio) return {};
  const codecs = ["", "FLAC", "PCM", "DSD", "DST", "APE", "MP1", "MP2", "MP3", "AAC", "ALAC", "Vorbis", "WMA", "Float PCM"];
  const codec = codecs[audio.codec];
  const dsd = audio.codec === 3 || audio.codec === 4;
  const rate = audio.hz && (dsd && audio.hz % 44100 === 0 ? "DSD" + audio.hz / 44100 : audio.hz / 1000 + " kHz");
  const depth = audio.bits && !dsd && audio.bits + "-bit";
  const channels = audio.channels && (audio.channels === 2 ? "Stereo" : audio.channels === 1 ? "Mono" : audio.channels + " ch");
  const prefix = codec !== extension && !(codec === "DSD" && audio.hz) && codec;
  return {codec, rate, depth, channels, audio: [prefix, rate, depth, channels].filter(Boolean).join(" · ")};
}

export function bitrate(audio) {
  if (!audio?.bps) return "";
  return Math.round(audio.bps / 1000).toLocaleString("en-US") + " kbps";
}

export function fileInfo(item, duration) {
  const parts = [];
  if (item.bytes) parts.push(fileSize(item.bytes));
  const rate = bitrate(item.audio);
  if (rate) parts.push(rate);
  else if (item.bytes && duration) parts.push("≈" + Math.round(item.bytes * 8 / duration).toLocaleString("en-US") + " kbps");
  return parts.join(" · ");
}

// Keep the fallback in place until the local JPEG has decoded. A late load
// from a previous track can only affect the image that was removed.
export function showCover(art, url, lazy = false) {
  if (art.coverUrl === url) return;
  art.coverUrl = url;
  art.querySelector("img")?.remove();
  if (!url) return;
  const image = document.createElement("img");
  image.alt = "";
  image.draggable = false;
  image.decoding = "async";
  if (lazy) image.loading = "lazy";
  image.onload = () => image.classList.add("loaded");
  image.onerror = () => image.remove();
  image.src = url;
  art.append(image);
}

export function icon(name, cls = "") {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  const use = document.createElementNS(svg.namespaceURI, "use");
  use.setAttribute("href", "#" + name);
  svg.append(use);
  if (cls) svg.classList.add(cls);
  return svg;
}

export function notify(text) {
  $("message").textContent = text;
  $("message").hidden = !text;
  clearTimeout(alertTimer);
  if (text) alertTimer = setTimeout(() => notify(""), 6000);
}

export function clock(seconds) {
  const parts = [Math.floor(seconds / 60) % 60, seconds % 60];
  if (seconds >= 3600) parts.unshift(Math.floor(seconds / 3600));
  return parts.map(n => String(n).padStart(2, "0")).join(":");
}
