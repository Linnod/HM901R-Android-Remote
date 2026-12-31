import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { setupAudio } from "../app/src/main/assets/js/audio.js";

function audio(bridge) {
  const elements = {}, commands = [];
  const get = id => elements[id] ??= {
    id, attrs:{}, open:false, classList:{toggle() {}},
    addEventListener(name, listener) { this["on" + name] = listener; },
    append(child) { child.parentElement = this; },
    setAttribute(name, value) { this.attrs[name] = value; },
    matches(selector) { return selector === ":popover-open" && this.open; },
    showPopover() { this.open = true; },
    hidePopover() { this.open = false; },
    close() { this.open = false; this.onclose?.(); },
    scrollIntoView() { this.scrolled = true; }
  };
  const gains = get("gain").children = [get("low"), get("high")];
  const outputs = [0,1,2,3].map(n => get("output" + n));
  const dialogs = ["sorting", "device", "actionDialog"].map(get);
  globalThis.document = {
    body:get("body"), getElementById:get, addEventListener() {},
    querySelectorAll: selector => selector === "dialog[open]" ? dialogs.filter(d => d.open) : [],
    querySelector(selector) {
      if (selector.includes("dialog[open]")) return dialogs.find(d => d.open);
      if (selector.includes(":popover-open") && get("sortOptions").open) return get("sortOptions");
      return null;
    }
  };
  globalThis.window = {Android:bridge, addEventListener() {}};
  const session = {connected:true, playback:{gain:0, output:1, volume:15}};
  let pending;
  const api = {
    act(action, args) {
      commands.push({action, ...args});
      return new Promise((resolve, reject) => { pending = {resolve, reject}; });
    }
  };

  const pages = {
    open(id) { this.current = id; this[id].open(); },
    register(id, editor) { this[id] = editor; },
    lock(value) { this.locked = value; }
  };
  const update = setupAudio(session, api, {
    syncVolume() { get("level").textContent = String(session.playback.volume); }
  }, pages);
  function accept(values, changed = false) {
    const previous = session.playback;
    session.playback = values && {...previous, ...values};
    session.connected = !!values;
    update(previous, changed);
  }
  function confirm(values, error) {
    // createApi accepts the state before resolving the command.
    accept(values);
    pending.resolve({state:session.playback, error});
  }
  function selected(gain, output) {
    assert.deepEqual(gains.filter(b => b.attrs["aria-pressed"] === "true"), [gains[gain]]);
    assert.deepEqual(outputs.filter(b => b.attrs["aria-pressed"] === "true"), [outputs[output]]);
  }
  accept({}, true);
  pages.open("audioSettings");
  return {get, commands, session, api, accept, confirm, selected, pages,
    reply: data => pending.resolve(data), interrupt: () => pending.reject(new Error("Interrupted"))};
}

test("Audio lives only in full-screen settings and has no separate confirmation dialog", async () => {
  const html = await readFile(new URL("../app/src/main/assets/index.html", import.meta.url), "utf8");
  assert.doesNotMatch(html, /id="(?:openOutput|audioSheet|chooseOutput|outputDialog|applyAudio)"|outputNote|Disconnect headphones/);
  const panel = html.match(/<section id="audioSettings"[\s\S]*?<\/section>/)[0];
  for (const id of ["gain", "slider", "outputOptions", "volumeDown", "volumeUp", "audioError"]) {
    assert.equal(panel.split('id="' + id + '"').length, 2, id);
  }
});

test("screen-off keys follow phone sync", () => {
  const changes = [];
  const bridge = {phoneSync:()=>true, setPhoneSync:value=>changes.push(["sync",value]),
    screenOffKeys:()=>true, setScreenOffKeys:value=>changes.push(["keys",value])};
  const {get, commands} = audio(bridge);
  assert.equal(get("phoneSyncOption").hidden, false);
  const toggle = get("phoneSync");
  assert.equal(toggle.checked, true);
  const keys = get("screenOffKeys");
  assert.equal(keys.checked, true);
  assert.equal(get("screenOffOption").hidden, false);
  keys.checked = false;
  keys.onchange();
  toggle.checked = false;
  toggle.onchange();
  assert.ok(get("screenOffOption").hidden && get("screenOffNote").hidden);
  toggle.checked = true;
  toggle.onchange();
  assert.equal(get("screenOffOption").hidden, false);
  assert.equal(keys.checked, false);
  assert.deepEqual(changes, [["keys",false], ["sync",false], ["sync",true]]);
  assert.deepEqual(commands, []);
});

test("gain and output apply immediately with one change at a time", async () => {
  const {get, commands, confirm, selected, pages} = audio();
  const buttons = ["high", "output2", "slider", "sideSlider", "volumeDown", "volumeUp"];
  selected(0, 1);
  await get("low").onclick();
  await get("output1").onclick();
  assert.equal(commands.length, 0);
  const high = get("high").onclick();
  assert.deepEqual(commands, [{action:"applyAudio", base:{gain:0, output:1}, gain:1, output:1}]);
  selected(0, 1);
  for (const id of buttons) assert.ok(get(id).disabled, id);
  await get("high").onclick();
  await get("output2").onclick();
  assert.equal(commands.length, 1);
  assert.ok(pages.locked);
  confirm({gain:1});
  await high;
  selected(1, 1);
  assert.ok(!pages.locked);
  const output = get("output3").onclick();
  assert.deepEqual(commands[1], {action:"applyAudio", base:{gain:1, output:1}, gain:1, output:3});
  await get("output2").onclick();
  assert.ok(pages.locked);
  confirm({output:3, volume:7});
  await output;
  selected(1, 3);
  assert.equal(get("level").textContent, "7");
  assert.equal(get("audioSummary").textContent, "Line Out · High");
  assert.equal(get("sideIcon").attrs.href, "#lineOutIcon");
  assert.ok(get("audioError").hidden && !pages.locked);
  for (const id of buttons) assert.equal(get(id).disabled, false, id);
  assert.equal(commands.length, 2);
});

test("the side shortcut opens settings with the latest route without sending a command", async () => {
  const {get, pages, commands, accept, selected} = audio();
  pages.audioSettings.close();
  pages.current = null;
  await get("output0").onclick();
  await get("high").onclick();
  accept({output:2});
  window.remoteVolumeKey();
  assert.ok(get("volumePopup").open);
  get("sideAudio").onclick();
  assert.ok(!get("volumePopup").open);
  assert.equal(pages.current, "audioSettings");
  selected(0, 2);
  assert.deepEqual(commands, []);
});

test("the rocker opens an interactive slider inside Settings and the shortcut opens Audio", () => {
  const {get, pages, commands} = audio();
  pages.audioSettings.close();
  pages.current = null;
  get("sorting").open = true;
  get("settingsDetail").hidden = true;
  window.remoteVolumeKey();
  assert.ok(get("volumePopup").open);
  assert.equal(get("volumePopup").parentElement, get("sorting"));
  assert.equal(get("sideAudio").hidden, false);
  get("sideAudio").onclick();
  assert.ok(!get("volumePopup").open);
  assert.equal(pages.current, "audioSettings");
  assert.deepEqual(commands, []);
});

test("player volume changes appear over editors and device info without replacing the current page", () => {
  const {get, pages, session, accept, commands} = audio();
  pages.audioSettings.close();
  const popup = get("volumePopup");
  for (const id of ["sorting", "device"]) {
    get(id).open = true;
    get("settingsDetail").hidden = id === "device";
    accept({volume:session.playback.volume + 1});
    assert.ok(popup.open);
    assert.equal(popup.parentElement, get(id));
    assert.ok(get("sideAudio").hidden);
    get(id).close();
    assert.ok(!popup.open);
  }
  window.remoteVolumeKey();
  assert.ok(popup.open);
  assert.equal(popup.parentElement, document.body);
  assert.equal(get("sideAudio").hidden, false);
  assert.deepEqual(commands, []);
  accept(null, true);
});

test("volume never covers a confirmation or another popover", () => {
  const {get, pages, accept} = audio();
  pages.audioSettings.close();
  get("actionDialog").open = true;
  window.remoteVolumeKey();
  assert.ok(!get("volumePopup").open);
  get("sorting").open = true;
  accept({volume:16});
  assert.ok(!get("volumePopup").open);
  get("actionDialog").close();
  get("sorting").close();
  get("sortOptions").showPopover();
  window.remoteVolumeKey();
  assert.ok(!get("volumePopup").open);
});

test("full-screen Audio and the rocker share controls, confirmation guards and volume limits", async () => {
  const {get, accept, pages, confirm, selected, commands} = audio();
  const change = get("output2").onclick();
  assert.ok(pages.locked);
  await get("high").onclick();
  assert.equal(commands.length, 1);
  confirm({output:2});
  await change;
  assert.ok(!pages.locked);
  selected(0,2);
  accept({volume:0});
  assert.ok(get("volumeDown").disabled && !get("volumeUp").disabled);
  accept({volume:64});
  assert.ok(!get("volumeDown").disabled && get("volumeUp").disabled);
  window.remoteVolumeKey();
  assert.equal(get("volumePopup").open, false);
});

test("refusal leaves the menu open with the actual route and keeps the next change independent", async () => {
  const {get, commands, accept, confirm, selected} = audio();
  accept({gain:1, output:2, volume:5});
  selected(1, 2);
  const output = get("output0").onclick();
  assert.deepEqual(commands[0], {action:"applyAudio", base:{gain:1, output:2}, gain:1, output:0});
  accept({output:1});
  selected(1, 1);
  confirm({gain:0, output:3, volume:2}, "Switch refused");
  await output;
  selected(0, 3);
  assert.equal(get("level").textContent, "2");
  assert.equal(get("audioError").textContent, "Switch refused");
  assert.ok(!get("audioError").hidden && get("audioError").scrolled);
  const retry = get("output1").onclick();
  assert.deepEqual(commands[1], {action:"applyAudio", base:{gain:0, output:3}, gain:0, output:1});
  assert.ok(get("audioError").hidden);
  confirm({output:1});
  await retry;
  assert.ok(get("audioError").hidden);
});

test("a stale, absent or interrupted reply never overrides live state or repeats the write", async () => {
  const {get, commands, accept, reply, interrupt, selected} = audio();
  const output = get("output2").onclick();
  accept({gain:1, output:3});
  reply({state:{gain:0, output:2}});
  await output;
  selected(1, 3);
  assert.match(get("audioError").textContent, /not confirmed/);
  for (const stop of [() => reply(null), interrupt]) {
    const change = get("low").onclick();
    stop();
    await change;
    selected(1, 3);
    assert.ok(!get("audioError").hidden);
    assert.equal(get("slider").disabled, false);
  }
  assert.equal(commands.length, 3);
});

test("busy controls, dismissal and disconnection block unintended writes", async () => {
  const {get, commands, session, api, accept, reply, pages} = audio();
  session.adjusting = true;
  await get("high").onclick();
  session.adjusting = false;
  api.waiting = true;
  await get("output3").onclick();
  api.waiting = false;
  pages.audioSettings.close();
  await get("high").onclick();
  pages.open("audioSettings");
  assert.equal(commands.length, 0);
  const change = get("high").onclick();
  accept(null, true);
  reply(null);
  await change;
  assert.equal(commands.length, 1);
  assert.ok(get("settingsAudio").hidden && get("slider").disabled);
  assert.ok(get("volumeDown").disabled && get("volumeUp").disabled);
});

test("changing media invalidates the old output reply even if the Audio menu has reopened", async () => {
  const {get, accept, reply, pages, selected} = audio();
  const output = get("output2").onclick();
  accept({gain:0, output:2}, true);
  pages.audioSettings.close();
  pages.open("audioSettings");
  reply({state:{gain:0, output:2}});
  await output;
  selected(0, 2);
  assert.ok(get("audioError").hidden);
});
