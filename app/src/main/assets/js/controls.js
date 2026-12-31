import { $, clock, notify } from "./ui.js";

export function createControls(session, api, showTime, showDuration) {
  const slider = $("slider"), side = $("sideSlider");
  let volumeTimer, volumeEdit = 0, drag, thumbClick;

  function displayVolume(level) {
    if (level == null || (slider.value === String(level) && side.value === String(level) &&
        $("level").value === String(level))) return;
    slider.value = side.value = $("level").value = $("sideLevel").value = level;
    const percent = (level * 100 / side.max) + "%";
    side.style.setProperty("--level", percent);
    slider.style.setProperty("--fill", percent);
    $("sideTrack").classList.toggle("quiet", level < 12);
  }

  function syncVolume() {
    if (!session.adjusting) displayVolume(session.playback?.volume);
  }

  function resetVolume() {
    thumbClick = null;
    clearTimeout(volumeTimer);
    volumeTimer = null;
    ++volumeEdit;
    session.adjusting = false;
    if (drag) drag.cancelled = true;
    syncVolume();
  }

  const rangeHint = $("rangeHint");
  function hideRangeHint() {
    rangeHint.hidden = true;
  }

  function rangeTarget(input, clientX) {
    const rect = input.getBoundingClientRect();
    // The native thumb travels between points 8px inside each end.
    const width = Math.max(1, rect.width - 16);
    const x = clientX - rect.left - 8;
    const max = Number(input.max);
    const value = Number(input.value);
    const offset = x - width * value / max;
    if (Math.abs(offset) < 8) {
      if (input.id !== "slider" || Math.abs(offset) < 2) return value;
      return Math.max(0, Math.min(max, value + Math.sign(offset)));
    }
    return Math.round(max * Math.max(0, Math.min(1, x / width)));
  }

  function previewRange(event) {
    const input = event.currentTarget;
    if (input.disabled || event.pointerType === "touch") return hideRangeHint();
    const target = event.buttons ? Number(input.value) : rangeTarget(input, event.clientX);
    rangeHint.textContent = input.id === "seek" ? clock(target) : String(target);
    rangeHint.style.left = event.clientX + "px";
    rangeHint.style.top = input.getBoundingClientRect().top - 6 + "px";
    rangeHint.hidden = false;
  }

  for (const input of [$("slider"), $("seek")]) {
    input.addEventListener("pointerenter", previewRange);
    input.addEventListener("pointermove", previewRange);
    input.addEventListener("pointerleave", hideRangeHint);
    input.addEventListener("pointercancel", hideRangeHint);
    input.addEventListener("input", () => {
      if (!rangeHint.hidden && input.matches(":hover"))
        rangeHint.textContent = input.id === "seek" ? clock(Number(input.value)) : input.value;
    });
  }
  window.addEventListener("blur", hideRangeHint);
  window.addEventListener("resize", hideRangeHint);

  $("prev").onclick = () => api.act("prev");
  $("shuffle").onclick = () => api.act("shuffle", {enabled: !session.order.shuffle});
  $("repeat").onclick = () => api.act("repeat", {repeat: {off:2, all:1, one:0}[session.order.repeat]});
  $("next").onclick = () => api.act("next");
  $("miniToggle").onclick = $("toggle").onclick = () => {
    if (session.playback.mode) api.act(session.playback.mode === 1 ? "pause" : "resume");
    else if (session.order && session.order.count !== 0) api.act("resume");
  };
  function cancelSeek() {
    session.seekStart = null;
    showTime();
  }
  $("seek").onpointerdown = event => {
    if (event.isPrimary && event.button === 0)
      session.seekStart = {version: session.version, revision: session.playback.revision};
  };
  $("seek").onpointercancel = cancelSeek;
  window.addEventListener("pointerup", event => {
    // A click without a value change emits no change event.
    if (!event.isPrimary || !session.seekStart) return;
    const start = session.seekStart;
    setTimeout(() => { if (session.seekStart === start) cancelSeek(); }, 0);
  });
  $("seek").oninput = event => {
    session.seekStart ??= {version: session.version, revision: session.playback.revision};  // Keyboard adjustment.
    $("elapsed").textContent = clock(Number(event.target.value));
    showDuration(Number(event.target.value) * 1000, session.playback.duration);
    event.target.setAttribute("aria-valuetext", $("elapsed").textContent);
  };
  $("seek").onchange = async event => {
    const start = session.seekStart;
    session.seekStart = null;
    if (start && start.version === session.version && start.revision === session.playback?.revision) {
      session.seeking = true;
      try {
        await api.act("seek", {position: Number(event.target.value) * 1000, revision: start.revision});
      } finally {
        session.seeking = false;
      }
    } else {
      notify("Playback changed. Choose a position in the current track.");
    }
    showTime();
  };
  for (const input of [slider, side]) {
    input.onpointerdown = event => {
      if (!event.isPrimary || event.button !== 0 || input.disabled) return;
      drag = {id:event.pointerId};
      thumbClick = null;
      if (input !== slider || event.pointerType !== "mouse") return;
      const value = Number(slider.value);
      const target = rangeTarget(slider, event.clientX);
      if (Math.abs(target - value) === 1) thumbClick = {value, target, x:event.clientX};
    };
    input.oninput = () => {
      if (drag?.cancelled) return syncVolume();
      thumbClick = null;
      clearTimeout(volumeTimer);
      volumeTimer = null;
      ++volumeEdit;
      session.adjusting = Number(input.value) !== session.playback?.volume || api.waiting;
      displayVolume(input.value);
    };
    input.onchange = sendVolume;
    input.addEventListener("wheel", wheelVolume, {passive:false});
  }
  window.addEventListener("pointercancel", event => {
    if (event.pointerId !== drag?.id) return;
    drag = null;
    resetVolume();
  });
  window.addEventListener("pointerup", event => {
    if (event.pointerId === drag?.id) drag = null;
  });
  slider.onclick = event => {
    const click = thumbClick;
    thumbClick = null;
    if (!click || Math.abs(event.clientX - click.x) > 2 || Number(slider.value) !== click.value) return;
    queueVolume(click.target);
    if (!rangeHint.hidden) rangeHint.textContent = String(click.target);
  };

  async function sendVolume() {
    volumeTimer = null;
    if (!session.connected || slider.disabled || !session.adjusting) return;
    if (api.waiting) {
      volumeTimer = setTimeout(sendVolume, 80);
      return;
    }
    const edit = volumeEdit;
    const volume = Number(slider.value);
    const {gain, output} = session.playback;
    if (volume !== session.playback.volume) {
      const result = await api.act("volume", {volume, gain, output});
      if ((!result || result.error) && !$("audioSettings").hidden) {
        $("audioError").textContent = result?.error || "Could not confirm the volume. Check the player.";
        $("audioError").hidden = false;
      }
    }
    if (edit !== volumeEdit) return;
    session.adjusting = false;
    syncVolume();
  }
  function wheelVolume(event) {
    if (!session.connected || slider.disabled || !event.deltaY || event.ctrlKey || event.metaKey ||
        event.buttons || Math.abs(event.deltaX) > Math.abs(event.deltaY)) return;
    event.preventDefault();
    stepVolume(-Math.sign(event.deltaY));
  }
  $("volumeDown").onclick = () => stepVolume(-1);
  $("volumeUp").onclick = () => stepVolume(1);
  function stepVolume(direction) {
    if (!session.connected || slider.disabled) return;
    const current = Number(slider.value);
    const next = Math.max(Number(slider.min), Math.min(Number(slider.max), current + direction));
    if (next === current) return;
    queueVolume(next);
  }

  function queueVolume(next) {
    displayVolume(next);
    ++volumeEdit;
    session.adjusting = true;
    // Send only the latest target in each burst, including while Bluetooth is busy.
    volumeTimer ??= setTimeout(sendVolume, 80);
  }
  return {resetVolume, syncVolume};
}
