import { albumCover, coverFor } from "./artwork.js";
import { renderNowPlaying, styleLine } from "./track-layout.js";
import { $, clock, scrollLine } from "./ui.js";

export function createPlayback(session, api) {
  const art = $("art"), large = $("largeCover");
  large.onbeforetoggle = event => {
    if (event.newState === "closed") return large.replaceChildren();
    const image = art.querySelector("img.loaded");
    if (image) large.replaceChildren(image.cloneNode());
    else event.preventDefault();
  };
  const info = $("audioInfo"), resetInfo = scrollLine(info);
  const resetByline = scrollLine($("byline"));
  const toggles = [$("toggle"), $("miniToggle")];
  const seek = $("seek"), miniProgress = $("miniProgress");
  let sampledAt = 0;
  let remaining = false, currentKey, lastTrack;
  $("duration").onclick = () => {
    remaining = !remaining;
    $("duration").title = remaining ? "Show total duration" : "Show remaining time";
    showTime();
  };

  function showDuration(position, duration) {
    const fraction = Math.min(1, position / duration);
    seek.style.setProperty("--fill", fraction * 100 + "%");
    miniProgress.style.transform = "scaleX(" + fraction + ")";
    $("duration").textContent = remaining
      ? "−" + clock(Math.max(0, Math.ceil((duration - position) / 1000)))
      : clock(Math.floor(duration / 1000));
  }

  function showTime() {
    const duration = session.card && session.playback?.mode ? session.playback.duration : 0;
    $("timeline").classList.toggle("active", !!duration);
    if (session.seekStart?.version === session.version && session.seekStart.revision === session.playback?.revision && duration) return;
    if (session.seeking) return;
    if (!duration) miniProgress.style.transform = "scaleX(0)";
    const delta = session.playback?.mode === 1 ? performance.now() - sampledAt : 0;
    const position = session.playback?.mode ? (session.playback.position || 0) + delta : 0;
    const seconds = Math.floor(Math.min(position, duration || Infinity) / 1000);
    $("elapsed").textContent = clock(seconds);
    if (duration) {
      // The target must be strictly before EOF, including fractional last seconds.
      $("seek").max = Math.ceil(duration / 1000) - 1;
      $("seek").value = seconds;
      showDuration(position, duration);
      $("seek").setAttribute("aria-valuetext", $("elapsed").textContent);
    }
  }

  function showState(state) {
    session.playback = state;
    $("art").classList.toggle("active", !!state?.mode);
    $("miniPin").classList.toggle("active", !!state?.mode);
    $("screen").classList.toggle("playing", state?.mode === 1);
    showTime();
    if (!state) {
      for (const id of ["prev", "next", "toggle", "miniToggle"]) $(id).disabled = true;
      return;
    }
    const toggle = state.mode === 1 ? "pause" : "play";
    for (const button of toggles) {
      button.querySelector("use").setAttribute("href", "#" + toggle);
      button.title = state.mode === 1 ? "Pause" : state.mode === 2 ? "Resume" : "Play";
      button.setAttribute("aria-label", button.title);
      button.disabled = !state.mode && (session.order.count === 0 || !!session.rebuilding);
    }
    $("prev").disabled = $("next").disabled = session.order.count === 0;
  }

  function acceptPlayback(data) {
    // A directory or command reply may arrive behind a newer Bluetooth event.
    if (data.sample < session.sample) return;
    const order = session.order = data.order ?? {shuffle:false, repeat:"off"};
    $("shuffle").disabled = $("repeat").disabled = !session.connected;
    $("shuffle").setAttribute("aria-pressed", String(order.shuffle));
    $("shuffle").title = order.shuffle ? "Turn off shuffle" :
      "Shuffle on player";
    $("repeat").classList.toggle("one", order.repeat === "one");
    $("repeat").setAttribute("aria-pressed", String(order.repeat !== "off"));
    const target = "player queue";
    $("repeat").setAttribute("aria-label", {off:"Repeat off", all:"Repeat " + target, one:"Repeat one track"}[order.repeat]);
    $("repeat").title = {off:"Repeat " + target, all:`Repeating ${target} · Switch to repeat one`,
      one:"Repeating one track · Turn off repeat"}[order.repeat];
    // A large local library response can take time to reach the browser.
    // Rebase the clock only when the server has newer player information.
    if (session.sample !== data.sample) {
      session.sample = data.sample;
      sampledAt = performance.now();
    } else if (session.playback && data.state) {
      data = {...data, state:{...data.state, position:session.playback.position}};
    }
    $("name").disabled = !data.state?.mode || (!data.catalogTrack && !order.count);
    showState(data.state);
    const track = data.track;
    const key = !track && data.state?.track_id ? [session.version, data.state.revision].join("/") : null;
    if (key && key !== currentKey) api.request("current", {revision: data.state.revision});
    currentKey = key;
    lastTrack = data.state?.mode || track?.name ? data : null;
    const cover = coverFor(lastTrack?.track);
    if (art.coverUrl !== cover && large.matches(":popover-open")) large.hidePopover();
    albumCover(art, lastTrack?.track);
    albumCover($("miniPin"), lastTrack?.track);
    if (!data.state?.mode) {
      $("duration").textContent = "";
      $("seek").value = 0;
      $("seek").setAttribute("aria-valuetext", "00:00");
    }
    if (!lastTrack) {
      $("miniName").textContent = $("name").textContent = "Select a track";
      $("miniArtist").textContent = $("name").title = "";
      $("byline").textContent = $("byline").title = info.textContent = "";
      $("miniName").removeAttribute("style");
      $("name").removeAttribute("style");
      return;
    }
    refreshTitle();
  }

  function refreshTitle() {
    if (!lastTrack) return;
    const previous = info.textContent, byline = $("byline").textContent;
    const {track, state} = lastTrack, lines = session.layouts.player;
    const visible = renderNowPlaying($("details"), track && {...track, duration: state?.duration || track.duration}, lines);
    [$("miniName"), $("miniArtist")].forEach((element, index) => {
      const row = visible[index];
      element.textContent = row?.text || "";
      // Keep the compact transport at two lines even with large full-screen titles.
      if (row) styleLine(element, {...row.line, size:Math.min(row.line.size, index ? 13 : 15)}, "player");
    });
    if (previous !== info.textContent) resetInfo();
    if (byline !== $("byline").textContent) resetByline();
  }

  setInterval(() => {
    if (session.playback?.mode === 1) showTime();
  }, 200);

  return { acceptPlayback, refreshTitle, showTime, showDuration };
}
