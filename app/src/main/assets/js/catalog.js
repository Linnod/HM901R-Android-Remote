import { $, fileSize, listSpinner, notify, scrollLine } from "./ui.js";
import { tabMotion } from "./tabs.js";
import { trackWindow } from "./track-window.js";
import { catalogEntries, emptyLibrary, parentsOf, readLibrary, restoreRoute, trackRoute } from "./catalog-model.js";
import { createTrackOrder, sortEntries, sortPreferences } from "./catalog-sort.js";
import { setupListSearch } from "./list-search.js";
import { selection, setupLibraryActions } from "./library-actions.js";

function libraryDuration(ms) {
  const seconds = Math.floor(ms / 1000), minutes = Math.floor(seconds / 60);
  const hours = Math.floor(minutes / 60), days = Math.floor(hours / 24);
  if (days) return `${days}d ${hours % 24}h ${minutes % 60}m`;
  if (hours) return `${hours}h ${minutes % 60}m`;
  if (minutes) return `${minutes}m ${seconds % 60}s`;
  return `${seconds}s`;
}

export function setupCatalog(session, api, browser, queueView) {
  const rows = $("catalogRows"), sort = $("catalogSort");
  const find = setupListSearch("catalog", draw), {input:search, set:setSearch} = find;
  const stats = $("libraryStats"), notice = $("libraryNotice");
  const views = $("catalogViews").querySelectorAll("button");
  const motion = tabMotion(rows, views);
  let library = emptyLibrary();
  let status, token, version, view = "folders", stack = [], visible = [], playable = [];
  const scroll = [];
  let places = {}, resume;
  try {
    resume = window.sessionStorage?.getItem("playbackView");
    if (resume) resume = JSON.parse(resume);
  } catch { resume = null; }
  window.addEventListener("pagehide", () => {
    try {
      if (token && library.byId.size && session.playback?.mode) {
        window.sessionStorage.setItem("playbackView", JSON.stringify(playbackView()));
      } else window.sessionStorage.removeItem("playbackView");
    } catch { /* Storage can be disabled. */ }
  });
  // A deliberate navigation takes precedence over a delayed player reply.
  for (const event of ["pointerdown", "keydown"])
    window.addEventListener(event, () => { if (session.connected) resume = null; });
  let current, activeRow, windowed, pendingTracks;
  const labels = {folders:"Folders", artists:"Artists", albums:"Albums", tracks:"All tracks"};
  const phases = {download:"Downloading library", ready:"Synced"};

  async function play(ids, index) {
    if (!status.playable) return notify("Connect the matching card and finish library sync to play.");
    return api.act("catalogPlay", {token, ids, index});
  }

  function choose(item) {
    if (item.folder) {
      scroll.push({position:windowed.position(), query:search.value, depth:stack.length});
      if (view === "folders" && search.value.trim()) {
        stack.push(...parentsOf(library, item, stack.at(-1)?.id));
      }
      stack.push(item);
      setSearch(false);
      draw();
    } else {
      search.blur();
      play(playable.map(r => r.id), playable.indexOf(item));
    }
  }

  const actions = setupLibraryActions(rows, item => {
    const order = sorting();
    return selection(item, library.children, entries => sortEntries(entries, order));
  }, play);

  function makeRow(item) {
    const row = browser.createRow(item);
    actions.bind(row, item);
    row.onclick = () => choose(item);
    if (!item.folder) {
      row.dataset.id = item.id;
      if (current === item.id) browser.selectTrack(activeRow = row, true);
      return row;
    }
    const count = item.tracks?.length ?? library.children.get(item.id)?.length ?? 0;
    const detail = document.createElement("span");
    detail.className = "technical";
    const location = item.detail || (view === "folders" && search.value.trim()
      ? parentsOf(library, item).map(r => r.name).join("/") : "");
    detail.textContent = [location, count + (item.kind ? " track" : " item") + (count === 1 ? "" : "s")].filter(Boolean).join(" · ");
    row.querySelector("span").append(detail);
    return row;
  }
  rows.onscroll = () => windowed?.scroll();

  const showPathEnd = scrollLine($("catalogPath"), true);

  function drawPath() {
    const parents = $("catalogParents");
    parents.replaceChildren();
    const names = [labels[view], ...stack.map(item => item.name)];
    $("catalogTitle").textContent = names.at(-1);
    $("catalogTitle").title = names.join(" / ");
    for (const [depth, name] of names.slice(0, -1).entries()) {
      const button = document.createElement("button");
      const label = document.createElement("span");
      label.textContent = button.title = name;
      button.append(label);
      button.onclick = () => {
        let position;
        while (scroll.length && scroll.at(-1).depth >= depth) {
          const previous = scroll.pop();
          if (previous.depth === depth && !previous.query) position = previous.position;
        }
        stack.length = depth;
        setSearch(false);
        draw({position});
      };
      parents.append(button);
    }
    showPathEnd();
  }

  const allTracks = createTrackOrder(() => {
    if (pendingTracks && view === "tracks") {
      draw({...pendingTracks, ready:true});
      motion.refresh();
    }
    pendingTracks = null;
  });

  function resetRows() {
    windowed?.close();
    windowed = null;
    rows.replaceChildren();
    rows.scrollTop = 0;
    activeRow = null;
  }

  function draw({center = false, position, ready = false} = {}) {
    if (!status?.token) return;
    if (!ready) motion.reset();
    const here = stack.at(-1), query = search.value.trim();
    const {mode, reverse, options} = sorting();
    for (const b of views) b.setAttribute("aria-pressed", String(view === b.dataset.view));
    const ordered = view === "tracks" ? allTracks.get(library.tracks, {mode, reverse}) : null;
    const {scope, entries} = catalogEntries(library, view, here, query, ordered);
    visible = entries;
    pendingTracks = !visible ? {center, position} : null;
    search.placeholder = "Search " + scope;
    search.setAttribute("aria-label", search.placeholder);
    sort.title = "Sort by " + options[mode] + (reverse ? " · Descending" : " · Ascending");
    sort.setAttribute("aria-label", sort.title);
    sort.classList.toggle("descending", reverse);
    if (view === "tracks") playable = visible || [];
    else {
      sortEntries(visible, {mode, reverse});
      playable = visible.filter(r => !r.folder);
    }
    $("catalogUp").disabled = !stack.length;
    $("catalogCount").textContent = visible ? visible.length.toLocaleString() : "";
    drawPath();
    resetRows();
    if (!visible) {
      rows.append(listSpinner("Sorting tracks"));
      return;
    }
    if (!visible.length) {
      const empty = document.createElement("div");
      empty.className = "catalogEmpty";
      empty.textContent = query ? "No matching " + scope :
        here ? "This folder is empty" : "No " + view + " yet";
      rows.append(empty);
      return;
    }
    windowed = trackWindow(rows, visible, makeRow);
    if (center) centerTrack();
    else windowed.restore(position);
  }

  // Store small, independent bookmarks, never the tracks inside a group.
  function rememberPlace() {
    const position = windowed?.position() ?? (view === "tracks" ? pendingTracks?.position : undefined);
    places[view] = {position, query:find.open ? search.value : null, history:scroll.slice(),
      route:stack.map(({name, detail, kind, artKey}) => ({name, detail, kind, artKey}))};
  }

  function openView(name) {
    view = name;
    const saved = places[view];
    stack = restoreRoute(library, saved?.route);
    scroll.length = 0;
    const same = saved?.route.length === stack.length;
    if (same) scroll.push(...saved.history);
    const query = same ? saved.query : null;
    setSearch(query != null, query ?? "");
    draw({position:same ? saved.position : undefined});
  }

  for (const button of views) button.onclick = () => motion.switchTo(button, () => {
    if (view === button.dataset.view) return;
    rememberPlace();
    openView(button.dataset.view);
  });
  $("catalogUp").onclick = () => {
    const previous = scroll.pop();
    if (previous) {
      stack.length = previous.depth;
      // Going back to filtered results must not reopen the keyboard.
      setSearch(!!previous.query, previous.query);
    } else stack.pop();
    draw({position:previous?.position});
  };
  // Keep the tap target under the finger until click. Blurring the input
  // on mouse-down can restore the full panel while the keyboard is hiding.
  $("catalogPanel").addEventListener("mousedown", event => {
    if (document.activeElement === search && event.target.closest("button")) event.preventDefault();
  });
  search.oninput = () => draw();
  const sortMenu = $("sortOptions");
  function sorting(section) {
    const kind = stack.at(-1)?.kind;
    section ??= kind === "album" ? "albumTracks" :
      kind === "artist" ? "artistAlbums" : view;
    return sortPreferences(section, localStorage);
  }
  sortMenu.onbeforetoggle = event => {
    if (event.newState !== "open") return;
    search.blur();
    const {options, key, mode, reverse} = sorting();
    const heading = document.createElement("strong");
    heading.textContent = "Sort by";
    sortMenu.replaceChildren(heading);
    function choice(label, selected, field, descending) {
      const button = document.createElement("button");
      button.textContent = label;
      button.setAttribute("aria-pressed", String(selected));
      button.onclick = () => {
        localStorage.setItem(key, field + (descending ? ",desc" : ",asc"));
        sortMenu.hidePopover();
        draw();
      };
      sortMenu.append(button);
    }
    for (const [field, label] of Object.entries(options)) choice(label, field === mode, field, reverse);
    sortMenu.append(document.createElement("hr"));
    choice("↑ Ascending", !reverse, mode, false);
    choice("↓ Descending", reverse, mode, true);
  };
  function positionSort() {
    if (!sortMenu.matches(":popover-open")) return;
    const rect = sort.getBoundingClientRect();
    const below = innerHeight - rect.bottom - 12, above = rect.top - 12;
    sortMenu.style.maxHeight = Math.max(above, below) + "px";
    sortMenu.style.left = Math.max(8, rect.right - sortMenu.offsetWidth) + "px";
    sortMenu.style.top = (below >= above ? rect.bottom + 4 : rect.top - sortMenu.offsetHeight - 4) + "px";
  }
  sortMenu.ontoggle = positionSort;
  // Keyboard dismissal and rotation can both move the anchor after a tap.
  window.addEventListener("resize", positionSort);
  document.addEventListener("keydown", event => {
    if ($("sidePane").inert || $("catalogPanel").hidden || $("catalogTools").hidden || document.querySelector("dialog[open], :popover-open") ||
        event.altKey || event.ctrlKey || event.metaKey || event.repeat || event.isComposing) return;
    if (event.target !== search && event.key === "Backspace") {
      event.preventDefault();
      if (find.open) find.close();
      else $("catalogUp").click();
    }
  });
  $("catalogCancel").onclick = () => api.act("catalogCancel");
  $("catalogRetry").onclick = () => api.act("catalogDownload");
  const syncDialog = $("syncDialog");
  function startSync(action) {
    const rebuild = action === "catalogBuild";
    const create = rebuild && status.missing;
    $("syncNote").textContent = rebuild
      ? "Playback will stop. A successful rebuild clears the queue and saved playback position. Continue?"
      : "Playback and the queue will stay unchanged. Continue?";
    $("syncDescription").textContent = create
      ? "The player will scan the SD card and build a library. The remote will then download it."
      : rebuild
      ? "Use this after adding, removing or moving music. The player will scan the SD card and rebuild the library, then the remote will download it."
      : "The remote will load the library saved on the player without scanning the SD card.";
    $("syncDialogTitle").textContent = create ? "Build library on player?" : rebuild ?
      "Run a full library update?" : "Reload from player?";
    $("confirmSync").onclick = async () => {
      if (!syncDialog.open || status.busy || !status.enabled) return;
      syncDialog.close();
      $("sorting").close();
      await api.act(action);
    };
    syncDialog.showModal();
  }
  $("cancelSync").onclick = () => syncDialog.close();
  $("catalogBuild").onclick = $("catalogRescan").onclick = () => startSync("catalogBuild");
  $("catalogDownload").onclick = () => startSync("catalogDownload");
  $("name").addEventListener("click", event => {
    const track = library.byId.get(current);
    if (!track) return notify("Cannot identify this track in the library.");
    event.stopImmediatePropagation();
    revealTrack(track);
  }, true);

  function revealTrack(track) {
    stack = trackRoute(library, view, track);
    scroll.length = 0;
    setSearch(false);
    draw({center:true});
  }

  function centerTrack() {
    const index = visible.indexOf(library.byId.get(current));
    windowed.show(Math.max(0, index));
  }

  function playbackView() {
    rememberPlace();
    return {token, view, places, ...queueView.context()};
  }

  function rememberPlaybackView() {
    if (token && library.byId.size) resume = playbackView();
  }

  function resumePlaybackView() {
    if (!session.connected || !resume || !token || !library.tracks.length || status.busy || !session.playback) return false;
    const saved = resume;
    resume = null;
    if (saved.token !== token || !Object.hasOwn(labels, saved.view)) return false;
    places = saved.places || {};
    openView(saved.view);
    if (saved.tab === "queue" && session.order?.count) queueView.showQueue();
    return true;
  }

  function highlight(data) {
    if (data.sample < session.sample) return;
    const id = data.catalogTrack;
    if (current === id) return;
    current = id;
    if (activeRow) browser.selectTrack(activeRow, false);
    activeRow = current && rows.querySelector('[data-id="' + current + '"]');
    if (activeRow) browser.selectTrack(activeRow, true);
  }

  function totals(tracks, folders) {
    const count = tracks.toLocaleString() + (tracks === 1 ? " track" : " tracks");
    return folders == null ? count : count + " · " + folders.toLocaleString() + (folders === 1 ? " folder" : " folders");
  }

  let transfer;
  function downloadRate(done, total) {
    const now = performance.now();
    if (!transfer || transfer.total !== total || done < transfer.done) {
      transfer = {done, total, time:now};
    }
    const elapsed = now - transfer.time;
    if (elapsed >= 500) {
      const rate = (done - transfer.done) * 1000 / elapsed;
      const previous = transfer.rate ?? rate;
      transfer = {done, total, time:now, rate:rate + (previous - rate) * Math.exp(-elapsed / 1500)};
    }
    return transfer.rate;
  }

  function showSync({phase, rebuilding, done, total, found, folders}) {
    const panel = $("catalogSync"), progress = $("catalogProgress");
    const downloading = phase === "download";
    const title = downloading ? phases.download :
      rebuilding ? "Creating library on player" : "Opening library";
    if ($("syncTitle").textContent !== title) $("syncTitle").textContent = title;
    const measured = (downloading || phase === "tags") && total > 0 && done >= 0 && done <= total;
    panel.classList.toggle("indeterminate", !measured);
    let detail = {
      open:"Reading library information…", walk:"Scanning the SD card…",
      tags:"Reading track metadata…", count:"Counting free space…",
      compress:"Compressing the library…",
      save:"Saving the library…", verify:"Checking the downloaded library…"
    }[phase] || "";
    if (rebuilding && found != null) detail += "\nFound " + totals(found, folders);
    if (downloading && measured) {
      const kib = bytes => (bytes / 1024).toLocaleString(undefined, {maximumFractionDigits: 1});
      detail = kib(done) + " / " + kib(total) + " KiB";
      const rate = downloadRate(done, total);
      if (rate != null) detail += " · " + kib(rate) + "\u00a0KiB/s";
      detail += "\n" + totals(found) + " in library";
    }
    $("syncDetail").hidden = !detail;
    $("syncDetail").textContent = detail;
    if (measured) {
      const percent = 100 * done / total;
      const whole = Math.floor(percent);
      progress.setAttribute("aria-valuenow", whole);
      $("syncPercent").textContent = whole + "%";
      $("syncArc").setAttribute("stroke-dashoffset", 100 - percent);
    } else {
      progress.removeAttribute("aria-valuenow");
      $("syncPercent").textContent = "";
      $("syncArc").removeAttribute("stroke-dashoffset");
    }
  }

  function update(data) {
    if (!data.catalog) return;
    status = data.catalog;
    const {phase, busy} = status;
    if (phase !== "download" || version !== data.version) transfer = null;
    if (syncDialog.open && (version !== data.version || !status.enabled || busy)) syncDialog.close();
    const empty = status.missing || !status.token || !status.tracks;
    $("catalogStatus").hidden = busy || (!empty && phase === "ready");
    $("catalogStatus").classList.toggle("centered", empty);
    $("catalogSync").hidden = !busy;
    rows.hidden = empty || busy;
    if (rows.hidden || !session.connected || version !== data.version) actions.close();
    if (busy) showSync(status);
    else if (empty) $("catalogSummary").textContent = status.message || (
      !data.info ? "No card mounted" :
      !status.enabled ? "Library unavailable. Check the card and reconnect." :
      phase === "available" ? "The player library is ready to download." :
      phase === "ready" ? "No tracks found. Add music to the SD card, then run a full update in Settings > Library." : "No library yet.");
    else $("catalogSummary").textContent = [status.message || phases[phase],
      totals(status.tracks, status.dirs)].filter(Boolean).join(" · ");
    $("catalogSummary").classList.toggle("problem", phase === "error" && !status.missing);
    $("libraryEntry").hidden = !status.enabled || busy;
    $("catalogDownload").disabled = !!status.missing;
    const failed = phase === "error" || phase === "cancelled";
    $("catalogRetry").hidden = !(failed || phase === "available") || !!status.missing;
    $("catalogRetry").textContent = status.token ? "Download again" : "Download library";
    $("catalogBuild").hidden = !status.enabled || busy || !status.missing;
    $("miniQueue").disabled = busy || session.order?.readable === false;
    if (($("miniQueue").disabled || !status.enabled) && $("catalogPanel").hidden) queueView.showCatalog();
    const replacing = token && status.token && version === data.version;
    version = data.version;
    if (token !== status.token) {
      motion.reset();
      if (replacing) rememberPlace();
      else places = {};
      setSearch(false);
      actions.close();
      token = status.token;
      stack = [];
      scroll.length = 0;
      library = emptyLibrary();
      allTracks.clear();
      pendingTracks = null;
      visible = [];
      playable = [];
      resetRows();
      stats.hidden = true;
      notice.hidden = false;
      if (token) loadRows(token);
      else notice.textContent = "Library not downloaded";
    }
    $("catalogTools").hidden = rows.hidden || !library.byId.size;
    resumePlaybackView();
  }

  async function loadRows(requested) {
    rows.replaceChildren(listSpinner("Loading library"));
    notice.replaceChildren(listSpinner("Loading library"));
    const pending = library;
    const active = () => requested === token && pending === library;
    const index = await readLibrary(api, requested, active);
    if (!active()) return;
    if (!index) {
      rows.replaceChildren();
      notice.textContent = "Library statistics unavailable";
      return;
    }
    library = index;
    const {bytes, duration, tracks} = index;
    $("libraryTracks").textContent = tracks.length.toLocaleString();
    $("libraryArtists").textContent = index.artists.toLocaleString();
    $("libraryAlbums").textContent = index.albums.toLocaleString();
    $("libraryFolders").textContent = index.folders.toLocaleString();
    $("libraryDuration").textContent = libraryDuration(duration);
    $("librarySize").textContent = bytes ? fileSize(bytes) : "0 B";
    notice.hidden = true;
    stats.hidden = false;
    $("catalogTools").hidden = rows.hidden || !library.byId.size;
    if (!resumePlaybackView()) openView(view);
    // Warm the default Tracks order between interactions. A new card or a
    // manual sort may have replaced it by the time the browser is idle.
    if (!allTracks.started) window.requestIdleCallback?.(() => {
      if (library === index && !allTracks.started) allTracks.get(index.tracks, sorting("tracks"));
    });
  }
  return {update, highlight, rememberPlaybackView, motion, find};
}
