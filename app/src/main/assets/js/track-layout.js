import { audioDetails, bitrate, clock, fileSize, tagInfo } from "./ui.js";

export const layoutKey = "hm901rTrackLines";
export const fields = {
  title: "Title", artist: "Artist", album: "Album", albumArtist: "Album artist",
  track: "Track №", disc: "Disc №", date: "Date", genre: "Genre",
  file: "File name", name: "Full file name", format: "Format",
  codec: "Codec", rate: "Sample rate", depth: "Bit depth", channels: "Channels",
  bitrate: "Bitrate", duration: "Duration", size: "File size"
};

function joinFields(keys) {
  return keys.flatMap((id, i) => i ? [{sep:" · "}, id] : [id]);
}

function line(keys, size, color, weight = 400) {
  return {blocks:joinFields(keys), size, weight, italic:false, color, hidden:false};
}

export function defaults(key) {
  return key === "list"
    ? [line(["track", "title"], 15, "text"), line(["artist", "format", "bitrate"], 12, "muted"),
       line([], 12, "muted")]
    : [line(["title"], 26, "text", 650), line(["artist", "album", "date"], 15, "accent"),
       line(["format", "rate", "depth", "channels", "bitrate"], 12, "muted")];
}

function validBlocks(blocks) {
  return Array.isArray(blocks) && blocks.every(block =>
    typeof block === "string" ? Object.hasOwn(fields, block)
      : typeof block?.sep === "string" && block.sep.length <= 8);
}

export function readLayouts(storage) {
  let saved;
  try { saved = JSON.parse(storage.getItem(layoutKey)); }
  catch { /* Rebuild damaged preferences from defaults. */ }
  function read(key) {
    const lines = defaults(key);
    const rows = saved?.[key];
    if (!Array.isArray(rows) || rows.length !== lines.length) return lines;
    return lines.map((row, i) => {
      if (!rows[i]) return row;
      const {blocks, size, weight, italic, color, hidden} = rows[i];
      if (validBlocks(blocks)) row.blocks = blocks;
      if (Number.isInteger(size) && size >= 8 && size <= 48) row.size = size;
      if ([400, 500, 650, 700].includes(weight)) row.weight = weight;
      if (typeof italic === "boolean") row.italic = italic;
      if (typeof color === "string" && /^(text|accent|muted|#[a-f0-9]{6})$/i.test(color)) row.color = color.toLowerCase();
      row.hidden = hidden === true;
      return row;
    });
  }
  return {list:read("list"), player:read("player")};
}

// A checkbox edits the field and the gap beside it as a single operation.
export function toggleField(blocks, id) {
  const next = blocks.slice();
  const i = next.indexOf(id);
  if (i < 0) {
    if (typeof next.at(-1) === "string") next.push({sep:" · "});
    next.push(id);
  } else {
    next.splice(i, 1);
    if (next[i]?.sep !== undefined) next.splice(i, 1);
    else if (next[i - 1]?.sep !== undefined) next.splice(i - 1, 1);
  }
  return next;
}

export function moveLine(lines, from, to) {
  const next = lines.slice();
  next.splice(to, 0, ...next.splice(from, 1));
  return next;
}

function trackFile(name = "") {
  const dot = name.lastIndexOf(".");
  const file = dot > 0 ? name.slice(0, dot) : name;
  const format = dot > 0 ? name.slice(dot + 1).toUpperCase().replace(/^FLA$/, "FLAC") : "";
  return {file, format};
}

export function trackValues(item) {
  const {file, format: extension} = trackFile(item.name);
  const format = item.audio?.format || extension;
  const tags = tagInfo(item.audio);
  return {...tags, file, name: item.name, format, title: tags.title || file,
    artist: tags.artist || tags.albumArtist, ...audioDetails(item.audio, format),
    bitrate: bitrate(item.audio), size: item.bytes && fileSize(item.bytes),
    duration: item.duration && clock(Math.floor(item.duration / 1000))};
}

export function formatLines(lines, values) {
  const result = lines.map(({blocks, hidden}) => {
    if (hidden) return "";
    // Keep literal runs intact. A missing tag skips its following separator run
    // and leaves the previous run pending until another value is available.
    let text = "", pending = "", present = true;
    for (const block of blocks) {
      if (typeof block !== "string") {
        if (present) pending += block.sep;
      } else {
        present = !!values[block];
        if (present) {
          text += pending + values[block];
          pending = "";
        }
      }
    }
    const formatted = present ? text + pending : text;
    return formatted.trim() ? formatted : "";
  });
  if (!result.some(Boolean)) {
    const fallback = lines.findIndex(row => !row.hidden && row.blocks.length);
    if (fallback >= 0) result[fallback] = values.file || "Title unavailable";
  }
  return result;
}

export function lineColor(color) {
  if (color.startsWith("#")) return color;
  return color === "text" ? "var(--track-text,#f0f5f4)" : "var(--" + color + ")";
}

export function styleLine(element, line, key) {
  element.style.fontSize = "calc(" + line.size + "px * var(--" + key + "-scale))";
  element.style.fontWeight = line.weight;
  element.style.fontStyle = line.italic ? "italic" : "normal";
  element.style.color = lineColor(line.color);
}

// Collapse gaps when tags are missing. The first visible line occupies the title slot.
export function visibleLines(lines, values) {
  return formatLines(lines, values).map((text, i) => ({text, line:lines[i]})).filter(row => row.text);
}

export function renderNowPlaying(details, track, lines) {
  const name = details.querySelector(".trackName");
  const byline = details.querySelector(".trackByline");
  const info = details.querySelector(".trackInfo");
  const values = trackValues(track || {});
  name.title = track?.name ? "Show current track · " + track.name : "Show current track";
  if (values.tooltip) name.title += "\n" + values.tooltip;
  byline.title = values.tooltip;
  const visible = track?.name ? visibleLines(lines, values) : [{text:"Title unavailable", line:lines[0]}];
  [name, byline, info].forEach((element, index) => {
    const row = visible[index];
    element.textContent = row?.text || "";
    if (row) styleLine(element, row.line, "player");
  });
  return visible;
}
