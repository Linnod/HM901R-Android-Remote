import { icon, showCover } from "./ui.js";
import { settingsMotion } from "./settings-motion.js";

function node(tag, name, text) {
  const el = document.createElement(tag);
  if (name) el.className = name;
  if (text) el.textContent = text;
  return el;
}

function button(name, label, action) {
  const el = node("button", name);
  el.type = "button";
  el.setAttribute("aria-label", label);
  el.onclick = action;
  return el;
}

const paths = {
  auto:"M12 3 14.5 9.5 21 12l-6.5 2.5L12 21l-2.5-6.5L3 12l6.5-2.5Z M20 2v5m-2.5-2.5h5",
  vinyl:"M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0Z M15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z M5.5 11a7 7 0 0 1 5-5.5 M18.5 13a7 7 0 0 1-5 5.5",
  local:"M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z M3 17l5-5 5 5 3-3 5 5 M17 8a1.5 1.5 0 1 1-3 0 1.5 1.5 0 1 1 3 0",
  search:"M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 1 1 15 0Z M16 16l5 5",
  link:"M6 18 18 6 M7 6h11v11",
  check:"M5 12l4 4 10-10"
};
function glyph(name) {
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg"), path = document.createElementNS(ns, "path");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  path.setAttribute("d", paths[name]);
  svg.append(path);
  return svg;
}

// Only the app's local image handler serves artwork. A source page is opened
// separately by Android, using the result ID rather than a URL from the DOM.
function localImage(path) {
  if (typeof path !== "string" || !path.startsWith("/")) return;
  try {
    const url = new URL(path, location.href);
    if (url.origin === location.origin) return url.href;
  } catch {}
}

function resultCard(item, action) {
  const card = node("article", "artCard"), source = item.source || "Cover art";
  const choose = button("artChoice", ["Use cover from " + source, item.detail].filter(Boolean).join(" · "),
    () => action("choose", item.id));
  choose.append(icon("note"), glyph("check"));
  const url = localImage(item.preview);
  if (url) {
    const image = node("img");
    image.alt = "";
    image.loading = "lazy";
    image.decoding = "async";
    image.draggable = false;
    image.onerror = () => image.remove();
    image.src = url;
    choose.append(image);
  }
  const size = node("span", "artSize");
  choose.append(size);
  card.append(choose);
  if (item.page) {
    const link = button("artSource", "Open source page · " + source, () => action("link", item.id));
    link.append(node("span", "", source), glyph("link"));
    card.append(link);
  } else card.append(node("strong", "artSource", source));
  if (item.detail?.length > 46) {
    const more = node("details", "artDetail"), heading = node("summary");
    heading.append(node("span", "", item.detail), icon("downIcon"));
    more.append(heading);
    card.append(more);
  } else if (item.detail) card.append(node("div", "artDetail", item.detail));
  return {card, choose, size, item};
}

// A page's social preview can be a site logo. Wait for a decision, even
// when sharing from a browser launched the app with no gallery open.
function previewPage(event, send) {
  const {path, host, album, width, height} = event;
  const url = localImage(path);
  if (document.getElementById("artPreview")) return;
  const dialog = node("dialog"), image = node("img"), actions = node("div");
  dialog.id = "artPreview";
  dialog.setAttribute("aria-labelledby", "artPreviewTitle");
  const title = node("h2", "", album || "Shared image");
  title.id = "artPreviewTitle";
  const source = node("p", "", host + " · " + width + " × " + height);
  const cancel = button("", "Cancel", () => finish(false));
  const label = album == null ? "Add to gallery" : "Use cover";
  const apply = button("", label, () => finish(true));
  cancel.textContent = "Cancel";
  apply.textContent = label;
  apply.disabled = true;
  image.alt = "Cover preview";
  image.draggable = false;
  image.onload = () => { apply.disabled = false; };
  image.onerror = () => { source.textContent = "Could not display this image."; };
  actions.append(cancel, apply);
  dialog.append(title, source, image, actions);
  document.body.append(dialog);
  const motion = !matchMedia("(prefers-reduced-motion: reduce)").matches;
  const frames = [{opacity:0, transform:"translateY(12px) scale(.97)"}, {opacity:1, transform:"none"}];
  let leaving = false;
  async function finish(accept) {
    if (leaving) return;
    leaving = true;
    if (motion) await dialog.animate(frames, {duration:125, direction:"reverse", easing:"ease-out"}).finished;
    dialog.close();
    dialog.remove();
    send({action:"confirmShare", path, accept});
  }
  dialog.oncancel = e => { e.preventDefault(); finish(false); };
  dialog.onclose = () => finish(false);
  dialog.showModal();
  if (motion) dialog.animate(frames, {duration:170, easing:"ease-out"});
  if (url) image.src = url;
  else finish(false);
}

export function createArtGallery(send) {
  const dialog = node("dialog"), heading = node("div", "artHeading");
  dialog.id = "artGallery";
  dialog.setAttribute("aria-label", "Album artwork");
  const back = button("artBack", "Back", close);
  back.append(icon("back"));
  heading.append(back, node("h2", "", "Album artwork"));
  const motion = settingsMotion(dialog, back);
  const body = node("div", "artBody"), albumInfo = node("div", "artAlbum");
  const current = node("div", "trackArt active"), record = node("span", "record");
  record.append(icon("recordLabel", "vinylLabel"));
  current.setAttribute("aria-hidden", "true");
  current.append(record);
  const title = node("strong"), subtitle = node("span"), selection = node("span", "artSelection");
  const meta = node("div", "artMeta");
  meta.append(title, subtitle, selection);
  albumInfo.append(current, meta);

  const options = node("div", "artOptions");
  const modes = {auto:"Auto", vinyl:"Vinyl", local:"Photos"};
  const choices = new Map(), cards = new Map();
  for (const [id, label] of Object.entries(modes)) {
    const choice = button("", label, () => id === "local" ? action("pick") : action("choose", id));
    choice.append(glyph(id), label);
    choices.set(id, choice);
    options.append(choice);
  }
  const controls = node("div", "artControls");
  controls.append(albumInfo, options);

  const results = node("div", "artResults"), bar = node("div", "artBar");
  const count = node("h3"), edit = button("artEdit", "Edit search", () => editQuery(form.hidden, true));
  const form = node("form", "artQuery");
  form.hidden = true;
  function field(name, hint) {
    const label = node("label", "", name), input = node("input");
    input.type = "text";
    input.maxLength = 256;
    input.name = name.toLowerCase();
    input.enterKeyHint = hint;
    input.autocomplete = "off";
    input.spellcheck = false;
    input.required = true;
    input.oninput = validate;
    label.append(input);
    form.append(label);
    return input;
  }
  const artist = field("Artist", "next"), album = field("Album", "search");
  const search = node("button", "artSearch");
  search.type = "submit";
  search.append(glyph("search"), "Search");
  form.append(search);
  bar.append(count, edit);
  const status = node("div", "artStatus"), grid = node("div", "artGrid");
  const retry = button("artRetry", "Try again", () => {
    if (busy || body.inert) return;
    busy = true;
    retry.hidden = true;
    status.textContent = "Searching…";
    status.classList.add("artBusy");
    action("retry");
  });
  retry.textContent = "Try again";
  retry.hidden = true;
  status.setAttribute("role", "status");
  const saving = node("div", "artSaving", "Saving artwork…");
  saving.setAttribute("role", "status");
  saving.hidden = true;
  const web = node("div", "artWeb");
  for (const [provider, label] of [["google", "Google Images"], ["yandex", "Yandex Images"]]) {
    const link = button("", label, () => {
      if (!key || motion.leaving || body.inert) return;
      const tags = form.hidden ? query : {artist:artist.value.trim(), album:album.value.trim()};
      document.activeElement?.blur();
      send({action:"web", key, provider, ...tags});
    });
    link.append(node("span", "", label), glyph("link"));
    web.append(link);
  }
  web.append(node("p", "", "Share an image or link with HM901R Remote. For a web page, you can preview the cover first."));
  results.append(bar, form, status, retry, grid, web);
  body.append(controls, results);
  dialog.append(heading, body, saving);
  document.body.append(dialog);

  let key, query, enabled, busy, savingTimer;
  function action(name, value) {
    if (key == null || motion.leaving || body.inert) return;
    if (name === "choose") setSaving(true);
    send(value == null ? {action:name, key} : {action:name, key, value});
  }
  function setSaving(active) {
    if (active === body.inert) return;
    body.inert = active;
    clearTimeout(savingTimer);
    if (active) savingTimer = setTimeout(() => { saving.hidden = false; }, 250);
    else saving.hidden = true;
  }
  function validate() {
    const who = artist.value.trim(), what = album.value.trim();
    web.hidden = !who && !what;
    retry.hidden = !form.hidden || busy || !enabled || cards.size > 0 || !query.artist || !query.album;
    // A corrected query replaces an in-flight lookup. Don't repeat the same one.
    search.disabled = !enabled || !who || !what || (busy && who === query.artist && what === query.album);
  }
  function editQuery(show, focus = false) {
    form.hidden = !show;
    edit.setAttribute("aria-expanded", String(show));
    edit.setAttribute("aria-label", show ? "Cancel editing" : "Edit search");
    edit.replaceChildren(show ? icon("closeIcon") : glyph("search"), show ? "Cancel" : "Edit search");
    artist.value = query.artist;
    album.value = query.album;
    validate();
    if (show && focus) (artist.value && !album.value ? album : artist).focus();
  }
  artist.onkeydown = event => {
    if (event.key === "Enter" && !event.isComposing) {
      event.preventDefault();
      album.focus();
    }
  };
  form.onsubmit = event => {
    event.preventDefault();
    if (search.disabled || body.inert || motion.leaving) return;
    query = {artist:artist.value.trim(), album:album.value.trim()};
    document.activeElement?.blur();
    busy = true;
    editQuery(false);
    status.textContent = "Searching…";
    results.scrollTop = body.scrollTop = 0;
    send({action:"search", key, ...query});
  };
  function reveal() {
    const field = document.activeElement;
    if (field !== artist && field !== album) return;
    requestAnimationFrame(() => {
      if (field === document.activeElement) field.scrollIntoView({block:"center", inline:"nearest"});
    });
  }
  form.addEventListener("focusin", reveal);
  window.addEventListener("resize", reveal);

  // Keep decoded thumbnails, scroll position and expanded attribution intact
  // as the native search returns additional providers and full image sizes.
  function populate(items, selected) {
    const ids = new Set();
    for (const item of items) {
      if (ids.has(item.id)) continue;
      const {id, source, detail, page, preview, width, height} = item;
      let row = cards.get(id);
      if (!row || row.item.preview !== preview || row.item.source !== source ||
          row.item.detail !== detail || row.item.page !== page) {
        row?.card.remove();
        row = resultCard(item, action);
        cards.set(id, row);
      }
      const next = grid.children[ids.size];
      if (next !== row.card) grid.insertBefore(row.card, next || null);
      ids.add(id);
      row.choose.setAttribute("aria-pressed", String(selected === id));
      row.size.textContent = width > 0 && height > 0 ? width + " × " + height : "";
    }
    for (const [id, row] of cards) {
      if (ids.has(id)) continue;
      row.card.remove();
      cards.delete(id);
    }
    count.textContent = "Results" + (ids.size ? " · " + ids.size : "");
  }

  function update(event) {
    if (event.type === "sharePreview") return previewPage(event, send);
    if (!dialog.open || motion.leaving || event.key !== key) return;
    if (event.type !== "gallery") return;
    const {items = [], selected} = event;
    const failed = body.inert && !event.saving && event.error;
    enabled = event.enabled;
    busy = event.busy;
    setSaving(!!event.saving);
    edit.disabled = !enabled;
    if (!enabled && !form.hidden) editQuery(false);
    for (const [id, choice] of choices) choice.setAttribute("aria-pressed", String(id === selected));
    populate(items, selected);
    validate();
    selection.textContent = ({auto:"Automatic", local:"From Photos",
      shared:"Shared image", vinyl:"Vinyl"})[selected]
      || cards.get(selected)?.item.source || "Custom artwork";
    status.textContent = event.error || event.message || (busy ? "Searching…" : items.length ? "" : "No covers found.");
    status.classList.toggle("artBusy", !!busy);
    if (failed) status.scrollIntoView({block:"nearest", inline:"nearest"});
  }

  function open(track) {
    if (track?.artKey == null || (dialog.open && key === track.artKey && !motion.leaving)) return;
    if (key != null) dismiss();
    motion.reset();
    key = track.artKey;
    const tags = track.audio?.tags || {};
    query = {artist:tags.albumArtist || tags.artist || "", album:tags.album || ""};
    title.textContent = query.album || "Unknown album";
    subtitle.textContent = [query.artist || "Unknown artist", tags.date].filter(Boolean).join(" · ");
    // Keep this preview in sync with the same album in the player and lists.
    current.dataset.artKey = key;
    showCover(current, localImage(track.cover));
    if (!dialog.open) dialog.showModal();
    update({type:"gallery", key, busy:true, enabled:false,
      selected:track.cover ? null : "vinyl",
      message:"Loading artwork…"});
    editQuery(false);
    body.scrollTop = results.scrollTop = controls.scrollTop = 0;
    back.focus({preventScroll:true});
    motion.enter();
    send({action:"gallery", key});
  }
  function dismiss() {
    const previous = key;
    key = null;
    setSaving(false);
    delete current.dataset.artKey;
    if (previous != null) send({action:"dismiss", key:previous});
  }
  function close() {
    if (!dialog.open || motion.leaving) return;
    dismiss();
    motion.exit(() => dialog.close());
  }
  dialog.oncancel = event => { event.preventDefault(); close(); };
  dialog.onclose = () => {
    if (dialog.open) return;
    dismiss();
    populate([]);
    showCover(current);
  };
  return {open, close, update, get visible() { return dialog.open; }};
}
