export const tags = r => r.audio?.tags || {};
export const artist = r => tags(r).artist || tags(r).albumArtist || "Unknown artist";
export const albumArtist = r => tags(r).albumArtist || artist(r);
const albumTag = r => tags(r).album?.trim() ? tags(r).album : "";
export const album = r => albumTag(r) || "Unknown album";

// Native artwork already normalizes album and album artist. Untagged tracks
// have file-specific art keys, but still belong to "Unknown album" by artist.
function albumKey(track) {
  if (track.artKey && albumTag(track)) return track.artKey;
  return JSON.stringify([albumArtist(track), album(track)]);
}

function addArtwork(entry, track) {
  if (track.artKey && albumTag(track)) {
    entry.artKey ??= track.artKey;
    entry.albumTags ??= tags(track);
  }
  if (track.cover) entry.cover ??= track.cover;
}

// Work from leaves up so a multi-disc album can share its art with CD1 and
// CD2. A single directory on the way to an album is still a navigation row.
function folderArtwork(children) {
  const folders = (children.get(0) || []).filter(r => r.folder);
  for (const dir of folders) {
    for (const item of children.get(dir.id) || []) if (item.folder) folders.push(item);
  }
  const summaries = new Map(), pictures = new Map(), albums = new Map();
  for (const dir of folders.reverse()) {
    let identity, direct = false, branches = 0;
    for (const item of children.get(dir.id) || []) {
      let key;
      if (item.folder) {
        key = summaries.get(item.id);
        if (key === undefined) continue;
        branches++;
      } else {
        direct = true;
        key = albumTag(item) ? albumKey(item) : item.cover || null;
        if (key) {
          if (!pictures.has(key)) pictures.set(key, {});
          addArtwork(pictures.get(key), item);
        }
      }
      if (!key || (identity !== undefined && identity !== key)) {
        identity = null;
        break;
      }
      identity = key;
    }
    summaries.set(dir.id, identity);
    if (identity && (direct || branches > 1)) albums.set(dir, identity);
  }
  for (const [dir, key] of albums) Object.assign(dir, pictures.get(key));
}

export function group(tracks, byArtist) {
  const groups = new Map();
  for (const track of tracks) {
    const key = byArtist ? artist(track) : albumKey(track);
    if (!groups.has(key)) groups.set(key, {
      folder:true, name:byArtist ? artist(track) : album(track),
      detail:byArtist ? "" : albumArtist(track), tracks:[], kind:byArtist ? "artist" : "album"
    });
    const entry = groups.get(key);
    entry.tracks.push(track);
    if (!byArtist) addArtwork(entry, track);
  }
  return [...groups.values()];
}

export function emptyLibrary() {
  return {byId:new Map(), children:new Map(), tracks:[]};
}

// Index each WebView page before requesting the next one. Keep the index
// private until every page belongs to the same mounted library.
export async function readLibrary(api, token, active) {
  const {byId, children, tracks} = emptyLibrary();
  const artists = new Set(), albums = new Set();
  let offset = 0, duration = 0, bytes = 0;
  while (active()) {
    const page = await api.request("catalogRows", {token, offset, limit:256});
    if (!active() || !page?.rows || (page.more && !page.rows.length)) return null;
    for (const r of page.rows) {
      byId.set(r.id, r);
      if (!children.has(r.parent)) children.set(r.parent, []);
      children.get(r.parent).push(r);
      if (r.folder) continue;
      r.search = [r.name, ...Object.values(tags(r))].join(" ").toLocaleLowerCase();
      tracks.push(r);
      artists.add(artist(r));
      albums.add(albumKey(r));
      duration += r.duration || 0;
      bytes += r.bytes || 0;
    }
    offset += page.rows.length;
    if (!page.more) {
      folderArtwork(children);
      return {byId, children, tracks, duration, bytes,
        artists:artists.size, albums:albums.size, folders:offset - tracks.length};
    }
  }
  return null;
}

// The Tracks tab may still be sorting. Its completed array is shared with
// future searches, so a filter always returns a new list.
export function catalogEntries({children, tracks}, view, here, query, orderedTracks) {
  let scope = view, entries;
  if (view === "folders") {
    const rows = children.get(here?.id || 0) || [];
    const nested = rows.some(row => row.folder);
    scope = nested ? "folders and files" : "tracks";
    entries = [...rows];
    if (query && nested) {
      for (const row of entries) {
        if (row.folder) for (const child of children.get(row.id) || []) entries.push(child);
      }
    }
  } else if (here?.kind === "album") {
    scope = "tracks";
    entries = here.tracks.slice();
  } else if (here?.kind === "artist") {
    scope = "albums";
    entries = group(here.tracks, false);
  } else if (view === "tracks") {
    entries = orderedTracks;
  } else {
    entries = group(tracks, view === "artists");
  }
  if (query && entries) {
    const words = query.toLocaleLowerCase().split(/\s+/);
    entries = entries.filter(row => {
      const text = scope === "tracks" ? row.search : row.name.toLocaleLowerCase();
      return words.every(word => text.includes(word));
    });
  }
  return {scope, entries};
}

export function parentsOf({byId}, item, until) {
  const parents = [];
  while (item.parent && item.parent !== until) {
    item = byId.get(item.parent);
    parents.push(item);
  }
  return parents.reverse();
}

export function trackRoute(library, view, track) {
  if (view === "folders") return parentsOf(library, track);
  if (view === "tracks") return [];
  const containing = (items, byArtist) => group(items, byArtist).find(g => g.tracks.includes(track));
  const artistGroup = view === "artists" && containing(library.tracks, true);
  const albumGroup = containing(artistGroup?.tracks || library.tracks, false);
  return artistGroup ? [artistGroup, albumGroup] : [albumGroup];
}

// Folder IDs can change on a library refresh. Stop at the last surviving
// parent. A tagged album can keep its identity even if its display case changes.
export function restoreRoute({children, tracks}, route = []) {
  const stack = [];
  for (const entry of route) {
    const options = entry.kind ? group(stack.at(-1)?.tracks || tracks, entry.kind === "artist")
      : children.get(stack.at(-1)?.id || 0) || [];
    const match = options.find(row => {
      if (!row.folder) return false;
      if (entry.kind === "album" && entry.artKey) return row.artKey === entry.artKey;
      return row.name === entry.name && row.detail === entry.detail;
    });
    if (!match) break;
    stack.push(match);
  }
  return stack;
}
