import { $ } from "./ui.js";

const outputLabels = ["3.5 BAL", "3.5 SE", "4.4 BAL", "Line Out"];
const route = ({gain, output}) => ({gain, output});
const matches = (state, target) => state?.gain === target.gain && state.output === target.output;

export function setupAudio(session, api, volume, pages) {
  const panel = $("audioSettings"), popup = $("volumePopup");
  const settings = $("settingsAudio"), error = $("audioError");
  const settingsDialogs = [$("sorting"), $("device")];
  const phoneSync = $("phoneSync"), screenOffKeys = $("screenOffKeys");
  const bridge = window.Android;
  if (bridge?.phoneSync && bridge.setPhoneSync) {
    $("phoneSyncOption").hidden = false;
    phoneSync.checked = bridge.phoneSync();
    screenOffKeys.checked = bridge.screenOffKeys();
    function showKeyOption() {
      $("screenOffOption").hidden = $("screenOffNote").hidden = !phoneSync.checked;
    }
    showKeyOption();
    phoneSync.onchange = () => {
      bridge.setPhoneSync(phoneSync.checked);
      showKeyOption();
    };
    screenOffKeys.onchange = () => bridge.setScreenOffKeys(screenOffKeys.checked);
  }
  const gains = [...$("gain").children], outputs = outputLabels.map((_, n) => $("output" + n));
  let pending, hideTimer, gainTimer, pointer, inAudio = false;

  function dismiss() {
    clearTimeout(hideTimer);
    if (popup.matches(":popover-open")) popup.hidePopover();
  }
  function scheduleHide() {
    clearTimeout(hideTimer);
    if (pointer == null) hideTimer = setTimeout(dismiss, 3000);
  }
  function showVolume() {
    if (!session.connected || !session.playback || document.hidden || inAudio ||
        document.querySelector(":popover-open:not(#volumePopup)")) return;
    const [dialog, other] = document.querySelectorAll("dialog[open]");
    if (other || (dialog && (dialog.inert || !settingsDialogs.includes(dialog)))) return;
    // A modal makes controls outside it inert, even in a visible popover.
    const host = dialog || document.body;
    if (popup.parentElement !== host) host.append(popup);
    // Only the main settings menu can open Audio without leaving another page.
    $("sideAudio").hidden = !!dialog && (dialog === $("device") || !$("settingsDetail").hidden);
    if (!popup.matches(":popover-open")) popup.showPopover();
    scheduleHide();
  }
  window.remoteVolumeKey = showVolume;
  for (const dialog of settingsDialogs) {
    dialog.addEventListener("close", () => {
      if (!dialog.open && popup.parentElement === dialog) dismiss();
    });
  }
  popup.addEventListener("pointerdown", event => {
    if (!event.isPrimary) return;
    pointer = event.pointerId;
    clearTimeout(hideTimer);
  });
  function release(event) {
    if (pointer !== event.pointerId) return;
    pointer = null;
    scheduleHide();
  }
  window.addEventListener("pointerup", release);
  window.addEventListener("pointercancel", release);
  popup.addEventListener("input", scheduleHide);
  popup.addEventListener("wheel", scheduleHide, {passive:true});
  popup.ontoggle = event => {
    if (event.newState === "closed") {
      pointer = null;
      clearTimeout(hideTimer);
    }
  };
  document.addEventListener("visibilitychange", () => { if (document.hidden) dismiss(); });

  function message(text) {
    error.textContent = text;
    error.hidden = !text;
  }
  function locked() {
    return !!pending || !session.playback;
  }
  function render() {
    const state = session.playback;
    const disabled = locked();
    $("slider").disabled = $("sideSlider").disabled = disabled;
    phoneSync.disabled = screenOffKeys.disabled = disabled;
    $("volumeDown").disabled = disabled || state.volume === 0;
    $("volumeUp").disabled = disabled || state.volume === 64;
    panel.setAttribute("aria-busy", String(!!pending));
    if (inAudio) pages.lock(!!pending);
    if (!state) return;
    for (const [buttons, current] of [[gains, state.gain], [outputs, state.output]]) {
      buttons.forEach((button, n) => {
        button.disabled = disabled;
        button.setAttribute("aria-pressed", String(n === current));
      });
    }
  }
  $("sideAudio").onclick = () => {
    if (locked()) return;
    dismiss();
    pages.open("audioSettings");
  };
  pages.register("audioSettings", {
    open() {
      inAudio = true;
      dismiss();
      message("");
      render();
    },
    close() { inAudio = false; }
  });
  for (const [buttons, key] of [[gains, "gain"], [outputs, "output"]]) {
    buttons.forEach((button, n) => button.onclick = () => change(key, n));
  }

  async function change(key, value) {
    const state = session.playback;
    if (locked() || !inAudio || state[key] === value) return;
    if (session.adjusting || api.waiting) return message("Wait for the current adjustment to finish.");
    // Use the last confirmed route for both the guard and the unchanged field.
    const base = route(state), target = {...base, [key]:value};
    message("");
    pending = target;
    render();
    let result;
    try {
      result = await api.act("applyAudio", {base, ...target});
    } catch {
      // An interrupted write has an unknown outcome. Never retry it here.
      result = null;
    }
    // A disconnect or a media change invalidates even a successful old response.
    if (pending !== target) return;
    pending = null;
    render();
    if (!inAudio || !session.playback) return;
    if (result?.error || !matches(result?.state, target) || !matches(session.playback, target)) {
      message(result?.error || "Change not confirmed. Check the current gain and output.");
      error.scrollIntoView({block:"nearest"});
    }
  }

  function update(previous, changed) {
    const state = session.playback;
    if (state) volume.syncVolume();
    if (!changed && state && previous && previous.volume === state.volume && matches(previous, state)) return;
    settings.hidden = !state;
    if (changed || !state) {
      pending = null;
      dismiss();
      $("gainNotice").hidden = true;
    }
    render();
    if (!state) return;
    const icon = state.output === 3 ? "#lineOutIcon" : "#headphonesIcon";
    $("sideIcon").setAttribute("href", icon);
    const gain = state.gain ? "High" : "Low";
    const summary = outputLabels[state.output] + " · " + gain;
    $("audioSummary").textContent = summary;
    if (!previous || changed) return;
    if (inAudio && !pending && !matches(previous, state)) message("");
    if (previous.volume !== state.volume && !session.adjusting && matches(previous, state)) showVolume();
    if (previous.gain !== state.gain && !inAudio) {
      const notice = $("gainNotice");
      notice.textContent = gain + " gain";
      notice.hidden = false;
      clearTimeout(gainTimer);
      gainTimer = setTimeout(() => { notice.hidden = true; }, 1800);
    }
  }
  return update;
}
