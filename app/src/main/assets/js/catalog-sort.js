import { album, albumArtist, artist, tags } from "./catalog-model.js";
import { orderTracks } from "./track-order.js";

const compare = new Intl.Collator(undefined, {numeric:true, sensitivity:"base"}).compare;
const title = r => tags(r).title || r.name;
const number = v => parseInt(v, 10) || 0;
const byNumber = (a,b) => number(tags(a).disc) - number(tags(b).disc) ||
  number(tags(a).track) - number(tags(b).track) || a.id - b.id;

const song = {title:"Title", artist:"Artist", album:"Album", number:"Disc / track", date:"Year", duration:"Duration"};
const optionsBySection = {
  artists:{artist:"Artist", duration:"Duration"},
  albums:{album:"Album", artist:"Artist", date:"Year", duration:"Duration"},
  artistAlbums:{album:"Album", date:"Year", duration:"Duration"},
  tracks:song,
  folders:{name:"File name", ...song},
  albumTracks:{number:"Disc / track", title:"Title", artist:"Artist", duration:"Duration"}
};

export function sortPreferences(section, storage) {
  const options = {...optionsBySection[section], device:"Player order"};
  const key = "hm901rSort_" + section;
  const [mode, direction] = (storage.getItem(key) || "").split(",");
  return {options, key, mode:Object.hasOwn(options, mode) ? mode : Object.keys(options)[0],
    reverse:direction === "desc"};
}

export function sortEntries(entries, order) {
  return entries.sort(entryOrder(entries, order));
}

function entryOrder(entries, {mode, reverse}) {
  const order = {
    title:(a,b) => compare(title(a),title(b)), device:(a,b) => a.id-b.id,
    name:(a,b) => compare(a.name,b.name), number:byNumber,
    artist:(a,b) => compare(artist(a),artist(b)) || compare(album(a),album(b)) || byNumber(a,b),
    album:(a,b) => compare(album(a),album(b)) || compare(albumArtist(a),albumArtist(b)) || byNumber(a,b),
    date:(a,b) => compare(tags(a).date || "",tags(b).date || ""),
    duration:(a,b) => (a.duration || 0)-(b.duration || 0)
  }[mode];
  // Group sort keys come from the group's first track, except total duration.
  if (mode === "duration") {
    for (const group of entries) if (group.tracks)
      group.totalMs = group.tracks.reduce((ms, t) => ms + (t.duration || 0), 0);
  }
  function compareFolders(a,b) {
    if (mode === "device") return Math.abs(a.id ?? a.tracks[0].id) - Math.abs(b.id ?? b.tracks[0].id);
    if (a.tracks && b.tracks) {
      if (mode === "duration") return a.totalMs - b.totalMs;
      if (mode === "date") return order(a.tracks[0], b.tracks[0]);
      if (mode === "artist" && a.kind === "album") return compare(a.detail, b.detail) || compare(a.name, b.name);
    }
    return compare(a.name,b.name) || compare(a.detail || "",b.detail || "");
  }
  return (a,b) => {
    if (!!a.folder !== !!b.folder) return a.folder ? -1 : 1;
    const diff = a.folder ? compareFolders(a,b) : order(a,b);
    return (reverse ? -1 : 1) * (diff || a.id-b.id || 0);
  };
}

// Sort once per library and order. The UI can request another sort while the
// previous one is yielding to input. Only the current result can replace it.
export function createTrackOrder(ready, pause) {
  let current;
  function get(tracks, {mode, reverse}) {
    if (current?.tracks === tracks && current.mode === mode) {
      if (current.reverse === reverse) return current.items;
      if (current.items) {
        current = {tracks, mode, reverse, items:current.items.slice().reverse()};
        return current.items;
      }
    }
    const order = current = {tracks, mode, reverse};
    const compare = entryOrder(tracks, order);
    if (tracks.length <= 512) order.items = tracks.slice().sort(compare);
    else {
      orderTracks(tracks, compare, () => order === current, pause).then(items => {
        if (order !== current) return;
        order.items = items;
        ready();
      });
    }
    return order.items;
  }
  return {get, clear() { current = null; }, get started() { return !!current; }};
}
