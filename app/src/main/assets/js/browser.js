import { albumCover } from "./artwork.js";
import { $, clock, fileInfo, icon } from "./ui.js";
import { styleLine, trackValues, visibleLines } from "./track-layout.js";

export function createBrowser(session) {
  function selectTrack(row, active) {
    const {playback} = session;
    if (active && playback.duration) {
      const time = row.querySelector("time");
      const value = clock(Math.floor(playback.duration / 1000));
      if (time.textContent !== value) time.textContent = value;
    }
    if (row.classList.contains("selected") !== Boolean(active)) {
      row.classList.toggle("selected", Boolean(active));
      row.querySelector("svg").replaceWith(active
        ? $("trackState").content.firstElementChild.cloneNode(true) : icon("note"));
    }
  }

  function createRow(item) {
    const row = document.createElement("button");
    row.className = item.folder ? "row folder" : "row";
    row.title = item.name;
    const text = document.createElement("span");
    const art = document.createElement("i");
    art.className = "rowArt";
    art.setAttribute("aria-hidden", "true");
    art.append(icon(item.folder ? "folder" : "note"));
    albumCover(art, item, true);
    row.append(art, text);
    if (item.folder) {
      text.textContent = item.name;
      row.append(icon("right", "arrow"));
    } else {
      const time = document.createElement("time");
      const values = trackValues(item);
      row.refreshTitle = () => {
        const visible = visibleLines(session.layouts.list, values);
        while (text.childElementCount > visible.length) text.lastChild.remove();
        visible.forEach(({text: value, line}, i) => {
          const el = text.children[i] || text.appendChild(document.createElement("span"));
          if (i) el.className = "technical";
          styleLine(el, line, "list");
          // Keep the units and middle dots with the preceding word on narrow rows.
          el.textContent = value.replace(/(\d+)-bit\b/g, "$1\u2011bit").replace(/ (kHz|kbps|·)/g, "\u00a0$1");
        });
        row.setAttribute("aria-label", visible.map(row => row.text).join(", ") || item.name);
      };
      row.refreshTitle();
      text.title = [item.name, values.tooltip, values.audio, fileInfo(item, item.duration)].filter(Boolean).join("\n");
      if (item.duration) time.textContent = clock(Math.floor(item.duration / 1000));
      row.append(time);
    }
    return row;
  }

  function refreshTitles() {
    for (const list of [$("listRows"), $("catalogRows")]) {
      for (const row of list.children || []) row.refreshTitle?.();
    }
  }

  return {createRow, selectTrack, refreshTitles};
}
