import { albumCover } from "./artwork.js";
import { $, icon } from "./ui.js";
import { defaults, fields, formatLines, layoutKey, lineColor, moveLine, readLayouts, styleLine,
  toggleField, trackValues } from "./track-layout.js";
import { setupLineDrag } from "./line-drag.js";

const example = {name:"02 Blinded.flac", duration:202000, bytes:24619000,
  audio:{hz:44100, channels:2, bits:16, bps:975000, codec:1, tags:{title:"Blinded", artist:"As I Lay Dying",
    albumArtist:"As I Lay Dying", album:"Shaped by Fire", track:"2", date:"2019", genre:"Metalcore", disc:"1"}}};
const names = ["First line", "Second line", "Third line"];
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const reduced = matchMedia("(prefers-reduced-motion: reduce)");

function button(label, symbol, handler) {
  const b = document.createElement("button");
  b.type = "button";
  b.setAttribute("aria-label", label);
  if (symbol) b.append(icon(symbol));
  b.onclick = handler;
  return b;
}

function actions(container, undo, reset) {
  const bar = document.createElement("div");
  bar.className = "layoutActions";
  const revert = button("Undo", "undoIcon", undo), restore = button("Reset", "resetIcon", reset);
  revert.append("Undo");
  restore.append("Reset");
  bar.append(revert, restore);
  container.append(bar);
  return {bar, revert, restore};
}

export function setupDisplay(session, browser, player, settings) {
  const root = $("trackDisplay"), edit = $("lineFields"), style = $("lineStyle");
  const history = [], layouts = session.layouts = readLayouts(localStorage);
  const views = {list:$("listLayout"), player:$("playerLayout")};
  let key, index, typing, pendingRefresh, track = example, values = trackValues(track);
  const current = () => layouts[key][index];
  const persist = () => localStorage.setItem(layoutKey, JSON.stringify(layouts));
  persist();

  // All slots share the same field picker and style page, including empty lines.
  for (const group of root.querySelectorAll(".layoutLines")) {
    names.forEach((name, i) => {
      const row = document.createElement("button");
      row.type = "button";
      row.dataset.title = name;
      row.dataset.subpage = "";
      row.setAttribute("aria-controls", edit.id);
      row.setAttribute("aria-keyshortcuts", "Alt+ArrowUp Alt+ArrowDown");
      if (group.dataset.view === "list" && !i) {
        const art = document.createElement("i");
        art.className = "rowArt";
        art.append(icon("note"));
        row.append(art);
      }
      row.append(document.createElement("span"));
      if (group.dataset.view === "list" && !i) row.append(document.createElement("time"));
      row.append(icon("editLine"));
      group.append(row);
    });
  }
  const mainActions = actions(root, undo, () => commit({list:defaults("list"), player:defaults("player")}));
  const fieldActions = actions(edit, undo, resetLine), styleActions = actions(style, undo, resetLine);
  const visibility = button("Hide line", null, () => patch({hidden:!current().hidden}));
  fieldActions.bar.prepend(visibility);

  function overview() {
    albumCover(views.player.querySelector(".trackArt"), track);
    albumCover(views.list.querySelector(".rowArt"), track);
    for (const [view, group] of Object.entries(views)) {
      const lines = layouts[view], texts = formatLines(lines, values);
      group.querySelectorAll(".layoutLines button").forEach((row, i) => {
        const line = lines[i], text = row.querySelector("span");
        const empty = !line.blocks.length;
        row.classList.toggle("emptyLine", empty || line.hidden);
        if (empty || line.hidden) {
          text.removeAttribute("style");
          text.textContent = empty ? "Add " + names[i].toLowerCase() : names[i] + " hidden";
        } else {
          styleLine(text, line, view);
          text.textContent = texts[i] || "No data for this track";
        }
        row.setAttribute("aria-label", names[i] + " · " + text.textContent);
      });
    }
    views.list.querySelector("time").textContent = values.duration || "";
    mainActions.revert.disabled = !history.length;
    mainActions.restore.disabled = same(layouts.list, defaults("list")) && same(layouts.player, defaults("player"));
  }

  function preview() {
    if (edit.hidden) return;
    const line = current(), hidden = line.hidden || !line.blocks.length;
    const text = hidden ? "Line hidden" : formatLines(layouts[key], values)[index] || "No data for this track";
    for (const page of [edit, style]) {
      const el = page.querySelector(".lineSample");
      el.classList.toggle("largeText", !hidden && line.size > 24);
      if (!hidden) styleLine(el, line, key);
      else el.removeAttribute("style");
      if (el.textContent !== text) {
        el.textContent = text;
        el.scrollLeft = el.scrollTop = 0;
        if (!reduced.matches && !page.hidden) el.animate([{opacity:.55}, {opacity:1}], {duration:155});
      }
    }
    visibility.hidden = !line.blocks.length;
    visibility.textContent = line.hidden ? "Show line" : "Hide line";
    visibility.setAttribute("aria-label", visibility.textContent);
    const previous = history.at(-1);
    for (const actions of [fieldActions, styleActions]) {
      actions.revert.disabled = !previous || previous.key !== key || previous.index !== index;
      actions.restore.disabled = same(line, defaults(key)[index]);
    }
  }

  function update(next) {
    const listChanged = layouts.list !== next.list;
    const playerChanged = layouts.player !== next.player;
    Object.assign(layouts, next);
    persist();
    if (listChanged) {
      clearTimeout(pendingRefresh);
      pendingRefresh = setTimeout(browser.refreshTitles, 75);
    }
    if (playerChanged) player.refreshTitle();
    overview();
    preview();
  }

  function commit(next, source) {
    if (same(next, layouts)) return;
    if (!source || typing !== source) {
      history.push({before:{...layouts}, key, index});
      if (history.length > 40) history.shift();
    }
    typing = source;
    update(next);
  }
  function patch(changes, source) {
    const rows = layouts[key].slice();
    rows[index] = {...current(), ...changes};
    commit({...layouts, [key]:rows}, source);
  }
  function resetLine() {
    patch(defaults(key)[index]);
    refreshEditors();
  }
  function undo() {
    const entry = history.pop();
    if (!entry) return;
    typing = null;
    update(entry.before);
    refreshEditors();
  }

  const cancelDrag = setupLineDrag(root, (view, from, to) => {
    commit({...layouts, [view]:moveLine(layouts[view], from, to)});
  });
  $("sorting").addEventListener("cancel", event => {
    if (cancelDrag()) event.preventDefault();
  });

  function expandFields(open) {
    $("moreFields").setAttribute("aria-expanded", open);
    $("moreFields").firstElementChild.textContent = open ? "Fewer fields" : "More fields";
    $("extraFields").inert = !open;
    $("extraFields").classList.toggle("expanded", open);
  }
  $("moreFields").onclick = () => {
    const opening = $("extraFields").inert;
    expandFields(opening);
    if (!opening) {
      renderFields();
      edit.scrollTo({top:0, behavior:reduced.matches ? "instant" : "smooth"});
    }
  };
  function renderFields() {
    const selected = current().blocks.filter(block => typeof block === "string");
    const keys = [...new Set([...selected, "title", "artist", "album", "format", "bitrate", ...Object.keys(fields)])];
    const main = $("mainFields"), other = $("extraFields").firstElementChild;
    main.replaceChildren();
    other.replaceChildren();
    const count = Math.max(5, selected.length);
    if (keys.length === count) expandFields(false);
    $("moreFields").hidden = keys.length === count;
    keys.forEach((id, i) => {
      const label = document.createElement("label"), name = document.createElement("span");
      const sample = document.createElement("small"), check = document.createElement("input");
      name.textContent = fields[id];
      sample.textContent = values[id] || "—";
      check.type = "checkbox";
      check.value = id;
      check.checked = selected.includes(id);
      check.onchange = () => patch({blocks:toggleField(current().blocks, id), hidden:false});
      label.append(name, sample, check);
      (i < count ? main : other).append(label);
    });
  }

  const size = $("lineSize"), minus = size.previousElementSibling, plus = size.parentElement.lastElementChild;
  const weight = $("lineWeight"), italic = $("lineItalic"), color = $("lineColor"), custom = $("customColor");
  function sizeLimits() {
    minus.disabled = current().size <= +size.min;
    plus.disabled = current().size >= +size.max;
  }
  function step(delta) {
    patch({size:current().size + delta});
    size.value = current().size;
    sizeLimits();
  }
  minus.onclick = () => step(-1);
  plus.onclick = () => step(1);
  size.oninput = () => {
    if (size.validity.valid) patch({size:size.valueAsNumber}, size);
    sizeLimits();
  };
  size.onblur = () => { typing = null; size.value = current().size; };
  weight.onchange = () => patch({weight:+weight.value});
  italic.onchange = () => patch({italic:italic.checked});
  color.onchange = () => {
    patch({color:color.value === "custom" ? custom.value : color.value});
    renderColor();
    if (color.value === "custom") custom.select();
  };
  custom.oninput = () => {
    if (!custom.value || !custom.validity.valid) return;
    const value = "#" + custom.value.replace("#", "").toLowerCase();
    patch({color:value}, custom);
    $("lineSwatch").style.background = value;
  };
  custom.onblur = () => { typing = null; renderColor(); };
  function renderColor() {
    const value = current().color;
    color.value = value.startsWith("#") ? "custom" : value;
    custom.parentElement.hidden = color.value !== "custom";
    custom.value = color.value === "custom" ? value : "#94f3d0";
    $("lineSwatch").style.background = lineColor(value);
  }

  function renderOrder() {
    const blocks = current().blocks, group = $("lineOrder").querySelector(".settingGroup");
    const positions = blocks.flatMap((block, i) => typeof block === "string" ? [i] : []);
    $("lineOrder").hidden = blocks.length < 2;
    group.replaceChildren();
    blocks.forEach((block, i) => {
      if (typeof block !== "string") {
        const label = document.createElement("label"), input = document.createElement("input");
        input.type = "text";
        input.maxLength = 8;
        input.value = block.sep;
        input.spellcheck = false;
        input.oninput = () => {
          const next = current().blocks.slice();
          next[i] = {sep:input.value};
          patch({blocks:next}, input);
        };
        input.onblur = () => { typing = null; };
        label.append("Separator", input);
        group.append(label);
        return;
      }
      const row = document.createElement("div"), name = document.createElement("span");
      row.className = "orderedField";
      name.textContent = fields[block];
      row.append(name);
      for (const delta of [-1, 1]) {
        const j = positions[positions.indexOf(i) + delta];
        const move = button("Move " + fields[block] + (delta < 0 ? " up" : " down"), "downIcon", () => {
          const next = current().blocks.slice();
          [next[i], next[j]] = [next[j], next[i]];
          patch({blocks:next});
          renderOrder();
          if (!reduced.matches) {
            for (const pos of [i, j]) group.children[pos].animate(
              [{transform:"translateY(" + (pos === i ? delta : -delta) * 20 + "px)", opacity:.4}, {transform:"none", opacity:1}],
              {duration:190, easing:"ease-out"});
          }
        });
        move.disabled = j === undefined;
        row.append(move);
      }
      group.append(row);
    });
  }
  function renderStyle() {
    size.value = current().size;
    sizeLimits();
    weight.value = current().weight;
    italic.checked = current().italic;
    renderColor();
    renderOrder();
  }
  function refreshEditors() {
    if (!edit.hidden) renderFields();
    if (!style.hidden) renderStyle();
  }
  settings.register("trackDisplay", {open:overview, close:cancelDrag});
  settings.register("lineFields", {
    open(entry) {
      key = entry.parentElement.dataset.view;
      index = Array.from(entry.parentElement.children).indexOf(entry);
      expandFields(false);
      renderFields();
      preview();
    },
    close() { key = index = typing = null; }
  });
  settings.register("lineStyle", {open:renderStyle, close() { typing = null; }});

  return function updatePreview({track:item, state}) {
    const next = item?.name ? {...item, duration:state?.duration || item.duration} : example;
    if (next === track || same(next, track)) return;
    track = next;
    values = trackValues(track);
    if (root.hidden) return;
    overview();
    preview();
    for (const input of edit.querySelectorAll("input[type=checkbox]")) {
      input.previousElementSibling.textContent = values[input.value] || "—";
    }
  };
}
