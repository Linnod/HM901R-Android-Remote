import { setupArtwork } from "./artwork.js";
import { askAction, $, notify, setupSettings } from "./ui.js";
import { setupCatalog } from "./catalog.js";
import { setupDisplay } from "./display.js";
import { setupFontSizes } from "./font-size.js";
import { setupDacMode } from "./dac-mode.js";
import { setupDiagnostics } from "./diagnostics.js";
import { setupNative } from "./native.js";
import { createApi } from "./api.js";
import { createConnection } from "./connection.js";
import { createBattery } from "./battery.js";
import { createBrowser } from "./browser.js";
import { createControls } from "./controls.js";
import { setupPlayerSheet } from "./player-sheet.js";
import { setupAudio } from "./audio.js";
import { createPlayback } from "./playback.js";
import { setupQueue } from "./queue.js";
import { setupPhone } from "./phone.js";

for (const target of document.querySelectorAll(".loading, #commandStatus")) {
  target.prepend($("loadingRecord").content.cloneNode(true));
}

// The backdrop targets the dialog itself, just like clicks on its padding.
for (const dialog of document.querySelectorAll("dialog")) {
  function onBackdrop(event) {
    if (event.target !== dialog || !dialog.open) return false;
    const {left, right, top, bottom} = dialog.getBoundingClientRect();
    return event.clientX < left || event.clientX >= right || event.clientY < top || event.clientY >= bottom;
  }
  let pressedOutside = false;
  dialog.addEventListener("pointerdown", event => {
    pressedOutside = event.button === 0 && onBackdrop(event);
  });
  dialog.addEventListener("pointercancel", () => { pressedOutside = false; });
  dialog.addEventListener("click", event => {
    const dismiss = pressedOutside && onBackdrop(event);
    pressedOutside = false;
    if (!dismiss) return;
    // Honor the same cancellation guards as Escape.
    if (dialog.requestClose) dialog.requestClose();
    else if (dialog.dispatchEvent(new Event("cancel", {cancelable:true})) && dialog.open) dialog.close();
  });
}

setupFontSizes();
const settings = setupSettings();

function applyTheme(input) {
  input.checked = true;
  document.documentElement.dataset.theme = input.value;
}

const themes = Array.from($("themes").querySelectorAll("input"));
applyTheme(themes.find(input => input.value === document.documentElement.dataset.theme) || themes[0]);
$("themes").onchange = ({target}) => {
  applyTheme(target);
  localStorage.setItem("hm901rTheme", target.value);
};

const session = {
  version: -1, connected: false, card: null,
  playback: null, sample: -1,
  adjusting: false, seekStart: null, seeking: false
};

export const api = createApi(session, {accept, onBusy: () => volume.resetVolume()});
export const browser = createBrowser(session);
export const player = createPlayback(session, api);
const updateQueue = setupQueue(session, api, browser);
const catalog = setupCatalog(session, api, browser, updateQueue);
const updateArtwork = setupArtwork();
const updatePreview = setupDisplay(session, browser, player, settings);
const volume = createControls(session, api, player.showTime, player.showDuration);
const sheet = setupPlayerSheet(updateQueue);
const updateAudio = setupAudio(session, api, volume, settings);
const showBattery = createBattery(session, api, settings);

const updateDac = setupDacMode(session, api, settings);
const diagnostics = setupDiagnostics(session, api);
const updateNative = setupNative(session, api, settings);
const connectPrompt = setupPhone(sheet, catalog.motion, {library:catalog.find, queue:updateQueue.find});

const connection = createConnection(session, api, connectPrompt);
export function accept(data) {
  if (data.version < session.version) return;
  if (data.version === session.version && data.sample < session.sample) {
    // Events can overtake a large reply. Keep its one-off results.
    if (data.sleepSeconds != null) updateNative({sleepSeconds:data.sleepSeconds}, false);
    if (data.error || data.warning) notify(data.error || data.warning);
    return;
  }
  connection.update(data);
  const changed = session.version !== data.version;
  const wasConnected = session.connected;
  if (wasConnected && !data.mode) catalog.rememberPlaybackView();
  session.connected = !!data.mode;
  session.card = data.info;
  session.gauge = data.gauge;
  session.rebuilding = data.catalog?.rebuilding;
  session.libraryEnabled = session.connected && !!data.catalog?.enabled;
  session.version = data.version;
  $("lastSync").textContent = data.lastRequestMs == null
    ? "—" : new Date(data.lastRequestMs).toTimeString().slice(0, 8);
  $("welcome").hidden = session.connected;
  for (const id of ["screen", "reboot", "powerOff", "playerDisconnect", "sort", "source"]) $(id).hidden = !session.connected;
  // A failed Bluetooth retry should leave the connection screen's settings open.
  if (wasConnected !== session.connected || (changed && session.connected)) {
    $("actionDialog").close();
    $("sorting").close();
    settings.reset(session.connected);
  }
  const previous = session.playback;
  if (changed || previous?.output !== data.state?.output || previous?.gain !== data.state?.gain)
    volume.resetVolume();
  if (changed) session.sample = -1;
  updateArtwork(data, changed);
  player.acceptPlayback(data);
  updatePreview(data);
  catalog.highlight(data);
  updateQueue(changed);
  if (changed || !session.playback) sheet.reset(!!session.playback?.mode);
  updateDac(data);
  updateAudio(previous, changed);
  updateNative(data, changed);
  showBattery();
  diagnostics.update(data, changed);
  catalog.update(data);
  sheet.syncSide();
  if (data.error || data.warning) notify(data.error || data.warning);
}

$("playerDisconnect").onclick = () => askAction("Disconnect from HM901R?",
  "Playback will continue. Choose Connect to reconnect.", "Disconnect", connection.disconnect);
for (const action of ["reboot", "powerOff"]) {
  const restart = action === "reboot";
  $(action).onclick = () => askAction(restart ? "Restart the player?" : "Turn off the player?",
    "A staged firmware update may install at the next boot.", restart ? "Restart" : "Power off",
    () => api.act(action, {confirm:action}));
}
document.addEventListener("visibilitychange", () => connection.check(true));
setInterval(() => connection.check(), 10000);
connection.check(true);
