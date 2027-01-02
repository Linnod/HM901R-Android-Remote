import assert from "node:assert/strict";
import test from "node:test";
import { createApi } from "../app/src/main/assets/js/api.js";
import { createConnection } from "../app/src/main/assets/js/connection.js";
import { catalogEntries, group, readLibrary, restoreRoute, trackRoute } from "../app/src/main/assets/js/catalog-model.js";
import { createTrackOrder, sortEntries, sortPreferences } from "../app/src/main/assets/js/catalog-sort.js";
import { trackWindow } from "../app/src/main/assets/js/track-window.js";
import { orderTracks } from "../app/src/main/assets/js/track-order.js";
import { defaults, formatLines, layoutKey, moveLine, readLayouts, toggleField, trackValues, visibleLines } from "../app/src/main/assets/js/track-layout.js";
import { setupPhone } from "../app/src/main/assets/js/phone.js";
import { setupPlayerSheet } from "../app/src/main/assets/js/player-sheet.js";
import { setupNative, showHold } from "../app/src/main/assets/js/native.js";
import { setupFontSizes } from "../app/src/main/assets/js/font-size.js";
import { setupDacMode } from "../app/src/main/assets/js/dac-mode.js";
import { firmwareLabel } from "../app/src/main/assets/js/diagnostics.js";
import { setupCharging } from "../app/src/main/assets/js/battery.js";
import { historyFault, readHistoryPage, setupBatteryHistory } from "../app/src/main/assets/js/battery-history.js";
import { currentTicks, historyWindow, traceHistory } from "../app/src/main/assets/js/history-plot.js";
import { addPage, comparison, dischargeAxis, eligible, historyGroups, historyRing, sampleTime } from "../app/src/main/assets/js/history-model.js";
import { notify, setupRefreshPull, showCover } from "../app/src/main/assets/js/ui.js";
import { selection } from "../app/src/main/assets/js/library-actions.js";

function inZone(t, zone) {
  const saved = process.env.TZ;
  t.after(() => {
    if (saved === undefined) delete process.env.TZ;
    else process.env.TZ = saved;
  });
  process.env.TZ = zone;
}

const epoch = 1798759853;
test("History zoom anchors a sample, pans within bounds and returns to the full range", () => {
  assert.deepEqual(historyWindow(101,0,100,30,2,0),[15,65]);
  assert.deepEqual(historyWindow(101,15,65,30,1,.2),[5,55]);
  assert.deepEqual(historyWindow(101,15,65,30,1,-1),[50,100]);
  assert.deepEqual(historyWindow(101,15,65,30,1,1),[0,50]);
  assert.deepEqual(historyWindow(101,15,65,30,.25,0),[0,100]);
  assert.deepEqual(historyWindow(101,15,65,65,100,0),[64,65]);
  assert.deepEqual(historyWindow(2,0,1,1,2,0),[0,1]);
  assert.deepEqual(historyWindow(1,0,0,0,2,0),[0,0]);
});

test("History current scale includes zero and rounds both signs to a common step", () => {
  assert.deepEqual(currentTicks(-250,-23),[-300,-200,-100,0]);
  assert.deepEqual(currentTicks(-250,520),[-300,0,300,600]);
  assert.deepEqual(currentTicks(20,520),[0,200,400,600]);
  assert.deepEqual(currentTicks(0,0),[-1,0,1]);
  assert.deepEqual(currentTicks(-0.2,0.1),[-1,0,1]);
});

test("History curves and fills respect samples, gaps, sharp peaks and equal cycle counts", () => {
  const xs = [0,1,7,9,10,10,12,17], ys = [-240,-20,-270,-5,80,40,120,10];
  const points = ys.map((y,i) => ({y,cut:i === 3 || i === 7}));
  const moves = [], ends = [], edges = [];
  const path = {
    moveTo(x,y) { moves.push([x,y]); },
    bezierCurveTo(x1,y1,x2,y2,x,y) {
      const i = ys.indexOf(y);
      assert.equal(x,xs[i]);
      assert(xs[i-1] <= x1 && x1 <= x2 && x2 <= x);
      for (const v of [y1,y2]) assert(v >= Math.min(y,ys[i-1]) && v <= Math.max(y,ys[i-1]));
      ends.push(y);
    }
  };
  const area = {moveTo(){}, bezierCurveTo(){}, lineTo(x,y){edges.push([x,y]);}, closePath(){}};
  traceHistory(path,area,points,i=>xs[i],p=>p.y,0);
  assert.deepEqual(moves,[[0,-240],[9,-5],[17,10]]);
  assert.deepEqual(ends,[-20,-270,80,40,120]);
  assert.deepEqual(edges,[[7,0],[0,0],[12,0],[9,0],[17,0],[17,0]]);
});

test("Settings and history refresh require a released downward pull at the top while idle", t => {
  const events = {};
  let busy = false, calls = 0;
  const page = {
    prepend(){}, scrollTop:0, getAttribute:() => String(busy),
    addEventListener:(name, fn) => { events[name] = fn; }
  };
  const pull = {style:{removeProperty(){},setProperty(){}},removeAttribute(){},setAttribute(){},toggleAttribute(){}};
  const original = globalThis.document;
  t.after(() => { globalThis.document = original; });
  globalThis.document = {
    createElement:tag => tag === "div" ? pull : {},
    getElementById:() => ({content:{cloneNode(){}}})
  };
  pull.append = () => {};
  let blocked = false;
  const {hint, reset} = setupRefreshPull(page, () => calls++, {blocked:()=>blocked, dirty:()=>true});
  const touch = (clientY,clientX=0) => ({
    touches:[{clientX,clientY}], target:{closest:()=>null}, cancelable:true, preventDefault(){}
  });
  function drag(y,x) {
    events.touchstart(touch(0));
    events.touchmove(touch(y,x));
  }
  page.scrollTop = 20;
  drag(100); events.touchend();
  page.scrollTop = 0;
  busy = true;
  drag(100); events.touchend();
  busy = false;
  drag(80,120); events.touchend();
  drag(80); blocked = true; events.touchend();
  drag(80); blocked = false; events.touchend();
  drag(80); reset(); events.touchend();
  events.touchstart({...touch(0), target:{closest:()=>({})}});
  events.touchmove(touch(80)); events.touchend();
  drag(80); events.touchcancel(); events.touchend();
  drag(80); events.touchmove(touch(20)); events.touchend();
  drag(80);
  assert.match(hint.textContent, /discard changes/);
  assert.equal(calls,0);
  events.touchend();
  assert.equal(calls,1);
});

test("History waits between attempts, retains the exact request and cancels during backoff", async t => {
  const original = globalThis.setTimeout;
  t.after(() => { globalThis.setTimeout = original; });
  let resume, active = true;
  globalThis.setTimeout = (callback,ms) => {
    assert.equal(ms,25);
    resume = callback;
  };
  const calls = [], position = "18446744073709551615";
  const api = {request: async (action,args) => {
    calls.push([action,args]);
    return {page:calls.length === 2 ? {position,next:"0"} : {retryAfterMs:25}};
  }};
  const read = () => readHistoryPage(api,1,position,()=>active);
  const result = read();
  await Promise.resolve();
  assert.equal(calls.length,1);
  resume();
  assert.deepEqual(await result,{position,next:"0"});
  assert.deepEqual(calls,Array(2).fill(["batteryHistoryPage",{ring:1,position}]));
  const cancelled = read();
  await Promise.resolve();
  active = false;
  resume();
  assert.equal(await cancelled,undefined);
  assert.equal(calls.length,3);
});

test("History surfaces terminal errors without issuing another request", async () => {
  let calls = 0;
  const api = {request:async () => { calls++; return {error:"Pull down to refresh"}; }};
  await assert.rejects(readHistoryPage(api,0,"1",()=>true),/Pull down to refresh/);
  assert.equal(calls,1);
});

const reading = (utc, ticks, flags = 0) => ({utc, ticks, flags});
const curvePage = (position, next, records) => ({installation:5, ring:0, position, next, crc:1, gap:false, lost:0, records});
function curve(...records) {
  const ring = historyRing("1");
  addPage(ring, curvePage("1","0",records));
  return historyGroups(ring,false)[0].points;
}

test("A blocked journal can be cleared only after confirmation on the same connection", async t => {
  const saved = {document:globalThis.document, ResizeObserver:globalThis.ResizeObserver};
  t.after(() => Object.assign(globalThis, saved));
  const nodes = {}, calls = [];
  const node = () => ({
    showModal() { this.open = true; }, close() { this.open = false; },
    style:{removeProperty() {}}, content:{cloneNode() {}}, addEventListener() {}, prepend() {},
    append() {}, setAttribute() {}, removeAttribute() {}, toggleAttribute() {}, replaceChildren() {}, focus() {}
  });
  globalThis.document = {getElementById:id => nodes[id] ??= node(), createElement:node};
  globalThis.ResizeObserver = class { observe() {} };
  const session = {connected:true, version:1};
  let view, cleared = false;
  setupBatteryHistory(session, {async request(action, args) {
    calls.push(action);
    if (action === "batteryHistoryClear") {
      assert.deepEqual(args, {confirmed:true});
      cleared = true;
      return {clearing:true};
    }
    return {history:cleared ? {phase:4, curve:"0", health:"0"} : {phase:5, error:3}};
  }}, {register(name, handlers) { view = handlers; }});
  await view.open();
  assert.match(nodes.historyStatus.textContent, /Error 3/);
  nodes.historyClear.onclick();
  assert.equal(nodes.actionDialog.open, true);
  assert.equal(nodes.actionTitle.textContent, "Clear battery history?");
  assert.match(nodes.actionNote.textContent, /permanently delete all discharge and health readings/);
  assert.equal(nodes.confirmAction.textContent, "Delete");
  nodes.cancelAction.onclick();
  assert.equal(nodes.actionDialog.open, false);
  nodes.confirmAction.onclick();
  nodes.historyClear.onclick();
  session.version++;
  nodes.confirmAction.onclick();
  assert.deepEqual(calls, ["batteryHistoryInfo"]);
  view.close();
  await view.open();
  nodes.historyClear.onclick();
  await nodes.confirmAction.onclick();
  assert.equal(nodes.actionDialog.open, false);
  assert.deepEqual(calls.slice(-2), ["batteryHistoryClear", "batteryHistoryInfo"]);
  assert.match(nodes.historyStatus.textContent, /No saved/);
});

test("Blocked battery history explains the fault without suggesting refresh", () => {
  assert.match(historyFault(3), /could not recover the battery history index/);
  for (const code of [1, 2, 3, 4, 5, 6, 7, 8]) {
    const message = historyFault(code);
    assert.match(message, /stopped recording battery history/);
    assert.ok(message.endsWith(`(Error ${code})`));
    assert.doesNotMatch(message, /refresh|retry/i);
  }
});

test("Battery history keeps exact cursors, page order, older selections and boundaries across power cycles", () => {
  const ring = historyRing("18446744073709551615");
  const page = curvePage(ring.next,"18446744073709551611",[
    reading(epoch+600,5000,0x4000), reading(epoch+660,5341), reading(epoch+780,6024,0x400)
  ]);
  addPage(ring,page);
  addPage(ring,page);
  assert.equal(ring.pages.size,1);
  assert.throws(() => addPage(ring,{...page,crc:4}),/Refresh/);
  const selected = historyGroups(ring,false)[0].points[1];
  addPage(ring,{...curvePage(ring.next,"0",[reading(epoch,0),reading(epoch+60,341,0x1000)]),gap:true,lost:3});
  const groups = historyGroups(ring,false);
  assert.equal(groups.length,1);
  const points = groups[0].points;
  assert.equal(points[3],selected);
  assert.deepEqual(points.map(p => p.cut),[true,false,true,false,true]);
  assert.deepEqual(points.map(p => p.lost),[3,0,0,0,0]);
  assert.deepEqual([...dischargeAxis(points).x],[0,60,600,660,780]);
});

test("Only original UTC anchors with ticks can date missing readings, also after loading older data", t => {
  inZone(t,"Asia/Kathmandu");
  const ring = historyRing("2");
  addPage(ring,curvePage("2","1",[reading(0,256),reading(0,768),reading(epoch+200,1024)]));
  const first = historyGroups(ring,false)[0].points[0];
  assert.equal(first.time,epoch+65);
  addPage(ring,curvePage("1","0",[reading(epoch,0,0x4000)]));
  const points = historyGroups(ring,false)[0].points;
  assert.deepEqual(points.map(p=>p.time),[epoch,epoch+45,epoch+155,epoch+200]);
  assert.equal(first.utc,0);
  assert.equal(sampleTime(first),"≈ 1 Jan 2027 · 05:16:38");
  assert.equal(sampleTime(points[0]),"1 Jan 2027 · 05:15:53");
});

test("No inferred date crosses FIRST, closing, gap, reset, unavailable timer or timer rollback", () => {
  for (const [left,right,a,b] of [[0,0x4000,0,256],[0x1000,0,0,256],[0,0x400,0,256],
    [0,0x800,0,256],[0,0,null,256],[0,0,0,null],[0,0,800,600]]) {
    for (const reverse of [false,true]) {
      const points = curve(reading(reverse?0:epoch,a,left),reading(reverse?epoch:0,b,right));
      assert.equal(sampleTime(points[reverse?0:1]),"No date");
      assert.equal(points[1].cut,true);
    }
  }
  const unknown = curve(reading(0,0),reading(0,256));
  assert.deepEqual(dischargeAxis(unknown).labels,["#1\nNo date","#2\nNo date"]);
  assert.equal(dischargeAxis(unknown).undated,2);
  assert.equal(curve(reading(1577836800,512),reading(0,513))[1].time,1577836800);
  assert.equal(curve(reading(0,0),reading(1577836800,256))[0].time,0);
});

test("A clock rollback breaks the curve without changing record order or the next interval", () => {
  const points = curve(reading(epoch,0),reading(epoch+60,341),reading(epoch-60,682),
    reading(epoch,1024),reading(epoch+120,1),reading(epoch+180,342,0x1000),reading(epoch+240,683));
  assert.deepEqual(points.map(p=>p.cut),[false,false,true,false,true,false,true]);
  const x = dischargeAxis(points).x;
  assert.ok(x[2]>x[1]);
  assert.equal(x[3]-x[2],60);
  assert.equal(x[4]-x[3],120);
  assert.deepEqual([...dischargeAxis(curve(reading(epoch,0),reading(epoch,2),reading(epoch+60,341))).x],
    [0,0,60]);
});

test("Local midnight and DST affect labels only, not the elapsed distance", t => {
  inZone(t,"Europe/Madrid");
  const pair = iso => {
    const utc = Date.parse(iso)/1000;
    const axis = dischargeAxis(curve(reading(utc,0),reading(utc+37,210)));
    assert.equal(axis.x[1],37);
    return axis.labels;
  };
  assert.deepEqual(pair("2026-12-31T22:59:53Z"),["23:59:53\n31 Dec 2026","00:00:30\n1 Jan 2027"]);
  assert.deepEqual(pair("2026-03-29T00:59:53Z"),["01:59:53\n29 Mar 2026","03:00:30\n29 Mar 2026"]);
  assert.deepEqual(pair("2026-10-25T00:59:53Z"),["02:59:53\n25 Oct 2026","02:00:30\n25 Oct 2026"]);
});

function healthRing() {
  const ring = historyRing("5");
  for (let i = 5; i > 0; i--) {
    const nominal = [0,1900,1800,2000,1995,1710][i];
    addPage(ring, {installation:7, ring:1, position:String(i), next:String(i-1), crc:i,
      records:[{reason:2, flags:0x4000, utc:epoch+i*60, ticks:i*341,
        raw:{cycles:i, status:0, nominal_capacity:nominal * 2}, values:{nominal_capacity_mAh:nominal}}]});
  }
  return ring;
}

test("Health startup readings share one comparison series but not time anchors or connecting lines", () => {
  const ring = healthRing();
  const groups = historyGroups(ring,true,new Set());
  assert.equal(groups.length,1);
  const points = groups[0].points;
  assert.ok(points.every(p=>p.cut));
  points[2].utc = 0;
  assert.equal(sampleTime(historyGroups(ring,true,new Set())[0].points[2]),"No date");
});

test("Health series split at every profile field, POR, counter regression, loss and replacement", () => {
  for (const field of ["device_name","design_capacity","empty_voltage","charge_term_current","full_soc_threshold",
    "status","cycles","gap","reset","replacement"]) {
    const ring = healthRing(), replacements = new Set();
    const points = historyGroups(ring,true,replacements)[0].points;
    if (field === "replacement") replacements.add(points[2].key);
    else if (field === "gap" || field === "reset") points[2][field] = true;
    else for (const p of points.slice(2)) p.raw[field] = field === "cycles" ? 1 : 2;
    assert.deepEqual(historyGroups(ring,true,replacements).map(g => g.points.length), [3,2], field);
  }
});

test("Only selected comparable endpoints after three establish a signed change from median FullCapNom", () => {
  const points = historyGroups(healthRing(),true,new Set())[0].points;
  const selected = new Set(points.map(p => p.key));
  assert.equal(comparison(points,points[2],selected), null);
  const trend = comparison(points,points[3],selected);
  assert.equal(trend.median,1900);
  assert.equal(Math.round(trend.change),5);
  assert.equal(Math.round(comparison(points,points[4],selected).change),-10);
  for (const patch of [{reason:1},{reset:true},{gap:true},{raw:{nominal_capacity:0}},
    {raw:{nominal_capacity:2000,status:2}}]) assert.equal(eligible({...points[0],...patch}),false);
  selected.delete(points[0].key);
  assert.equal(comparison(points,points[3],selected),null);
});

test("Device info decodes Native versions and preserves unassigned package numbers", () => {
  for (const [number, version] of [
    [0, "0000"], [1, "1.0"], [2, "2.0"], [3, "0003"], [200, "0200"],
    [201, "2.1"], [202, "2.2"], [210, "2.10"], [300, "3.0"], [9999, "99.99"],
    [10000, "10000"], [0xffffffff, "4294967295"]
  ]) {
    assert.equal(firmwareLabel(number, 0xabcdef), "Native " + version + " (00ABCDEF)");
  }
});

test("Device info names package 2 independently of the displayed CRC", () => {
  for (const [crc, label] of [[0x3beeb830, "3BEEB830"], [0xc80b8823, "C80B8823"]]) {
    assert.equal(firmwareLabel(2, crc), "Native 2.0 (" + label + ")");
    assert.equal(firmwareLabel(3, crc), "Native 0003 (" + label + ")");
  }
  assert.equal(firmwareLabel(2, 0x6eb4f2fa), "Native 2.0 (6EB4F2FA)");
  assert.equal(firmwareLabel(2, 0), "Native 2.0 (00000000)");
});

test("DAC selection waits for snapshots, blocks double taps and ignores stale completions", async t => {
  const buttons = [0,1,2].map(() => ({setAttribute(name, value) { this[name] = value; }}));
  const summary = {}, status = {}, session = {version:1, connected:true};
  const previous = globalThis.document;
  t.after(() => { globalThis.document = previous; });
  globalThis.document = {getElementById: id => ({
    dacSummary:summary, dacStatus:status, dacSettings:{querySelectorAll:() => buttons}
  })[id]};
  const calls = [];
  let editor, finish;
  function send(action, args) {
    calls.push([action, args]);
    return new Promise(resolve => { finish = resolve; });
  }
  const update = setupDacMode(session, {request:send, act:send}, {register(id, value) { editor = value; }});
  update({});
  assert.equal(summary.textContent, "—");
  const read = editor.open();
  assert.ok(buttons.every(b => b.disabled));
  update({dacMode:0});
  finish({});
  await read;
  buttons[0].onclick();
  const write = buttons[1].onclick();
  buttons[2].onclick();
  assert.equal(summary.textContent, "OS");
  assert.deepEqual(calls, [["readDacMode", undefined], ["setDacMode", {mode:1}]]);
  update({dacMode:2});
  finish({error:"Rejected"});
  await write;
  assert.equal(summary.textContent, "NOS");
  assert.equal(buttons[2]["aria-pressed"], "true");
  assert.equal(status.textContent, "Rejected");
  const late = buttons[0].onclick();
  editor.close();
  session.version++;
  session.connected = false;
  update({dacMode:0});
  finish({error:"Old session"});
  await late;
  assert.equal(summary.textContent, "—");
  assert.equal(status.textContent, "");
  assert.ok(buttons.every(b => b.disabled));
});

const turn = () => new Promise(resolve => setImmediate(resolve));

test("library actions play only the requested track, recursive folder, artist or album", () => {
  const song = id => ({id});
  const folder = id => ({id, folder:true});
  const tracks = [song(8), song(3)];
  const children = new Map([[1, [song(9), folder(2)]], [2, [folder(4), ...tracks]], [4, [song(7)]]]);
  const select = item => selection(item, children, rows => rows.sort((a,b) => a.id - b.id));
  assert.deepEqual(select(song(9)), {label:"Play only this track", ids:[9]});
  assert.deepEqual(select(folder(1)), {label:"Play folder & subfolders", ids:[3,7,8,9]});
  assert.deepEqual(select(folder(99)).ids, []);
  assert.deepEqual(select({folder:true, kind:"artist", tracks}), {label:"Play all tracks", ids:[8,3]});
  assert.deepEqual(select({folder:true, kind:"album", tracks}), {label:"Play album", ids:[8,3]});
  assert.equal(children.get(1)[0].id, 9);
});

test("Power saving validates delays and preserves Playback settings in both directions", async () => {
  const values = {prev_restart_threshold:3, seek_step_seconds:10, seek_speed:10, reshuffle_on_repeat:true, idle_delay_seconds:65535};
  const inputs = Object.keys(values).map(name => ({
    name, type:typeof values[name] === "boolean" ? "checkbox" : "number", validity:{valid:true}
  }));
  const delay = inputs.at(-1), idle = {type:"checkbox"}, buttons = {}, handlers = {};
  const fields = {elements:{idle_delay_seconds:delay}, querySelectorAll: () => [delay]};
  const playback = {querySelectorAll: () => inputs.slice(0, -1)};
  const section = (id, form) => ({id, dataset:{settings:"PLAYBACK_SETTINGS"}, querySelector:() => form,
    setAttribute() {}, removeAttribute() {}});
  const node = () => ({append() {}, add() {}, setAttribute() {}, addEventListener(type, fn) { this[type] = fn; }});
  globalThis.document = {getElementById: id => id === "idleEnabled" ? idle : (buttons[id] ??= node()),
    querySelectorAll: () => [section("playbackSettings", playback), section("powerSavingSettings", fields)], createElement: node};
  globalThis.Option = class {};
  const request = async (action, data) => {
    assert.equal(data.name, "PLAYBACK_SETTINGS");
    if (action === "saveSettings") {
      assert.deepEqual(Object.keys(data.values), Object.keys(values));
      Object.assign(values, data.values);
    }
    return {settings:{...values}};
  };
  setupNative({version:1, connected:true}, {request}, {register(id, editor) { handlers[id] = editor; }, lock() {}, done() {}});
  await buttons.sort.click();
  assert.equal(buttons.powerSavingSummary.textContent, "Off");
  const editor = handlers.powerSavingSettings;
  await editor.open();
  assert.ok(!idle.checked && delay.disabled && buttons.settingsSave.disabled);
  assert.equal(Number(delay.value), 10);
  assert.equal(editor.dirty(), false);
  idle.checked = true;
  fields.oninput();
  assert.equal(editor.dirty(), true);
  assert.ok(!delay.disabled && !buttons.settingsSave.disabled);
  delay.value = "3601";
  delay.validity.valid = false;
  fields.oninput();
  assert.ok(buttons.settingsSave.disabled);
  delay.value = "0";
  delay.validity.valid = true;
  fields.oninput();
  await editor.save();
  assert.equal(values.idle_delay_seconds, 0);
  assert.equal(buttons.powerSavingSummary.textContent, "Immediately");
  assert.equal(values.reshuffle_on_repeat, true);
  await editor.read();
  assert.ok(idle.checked && !delay.disabled && buttons.settingsSave.disabled);
  idle.checked = false;
  fields.oninput();
  assert.ok(delay.disabled);
  await editor.save();
  assert.equal(values.idle_delay_seconds, 65535);
  assert.equal(buttons.powerSavingSummary.textContent, "Off");
  editor.close();
  values.idle_delay_seconds = 42;
  await handlers.playbackSettings.open();
  assert.equal(buttons.powerSavingSummary.textContent, "42 s");
  inputs[1].value = "15";
  playback.oninput();
  await handlers.playbackSettings.save();
  assert.equal(values.seek_step_seconds, 15);
  assert.equal(values.idle_delay_seconds, 42);
  handlers.playbackSettings.close();
  await editor.open();
  delay.value = "10";
  fields.oninput();
  await editor.save();
  assert.equal(values.seek_step_seconds, 15);
  assert.equal(buttons.powerSavingSummary.textContent, "10 s");
  delete globalThis.Option;
});

test("charging switch and read-only meter follow the player, including failed writes and remote changes", async () => {
  const group = {setAttribute() {}, removeAttribute() {}}, input = {}, status = {}, error = {};
  const nodes = {allowCharging:group, chargingSwitch:input, chargingStatus:status, chargingError:error};
  globalThis.document = {getElementById: id => nodes[id]};
  const session = {version:1, connected:true, playback:{charging:false, charging_enabled:true}};
  const requests = [];
  let reply;
  const sync = setupCharging(session, {act(action, args) {
    requests.push([action, args]);
    return new Promise(resolve => { reply = resolve; });
  }});
  sync();
  assert.equal(status.textContent, "On");
  assert.equal(status.onclick, undefined);
  assert.ok(input.checked && !input.disabled);
  input.checked = false;
  const pending = input.onchange();
  assert.ok(input.checked && input.disabled);
  await input.onchange();
  assert.deepEqual(requests, [["charging", {enabled:false}]]);
  reply({error:"Not confirmed"});
  await pending;
  assert.equal(error.textContent, "Not confirmed");
  assert.ok(input.checked && !input.disabled);
  input.checked = false;
  const retry = input.onchange();
  session.playback.charging_enabled = false;
  sync();
  reply({});
  await retry;
  assert.equal(error.textContent, "");
  assert.equal(status.textContent, "Off");
  assert.ok(!input.checked && !input.disabled);
  session.playback.charging_enabled = true;
  sync();
  assert.ok(input.checked);
  assert.equal(status.textContent, "On");
  session.playback.charging_enabled = null;
  sync();
  assert.ok(input.disabled);
  assert.equal(status.textContent, "—");
  session.playback.charging_enabled = false;
  sync();
  input.checked = true;
  const reconnect = input.onchange();
  assert.deepEqual(requests[2], ["charging", {enabled:true}]);
  session.connected = false;
  session.version++;
  reply({error:"Stale reply"});
  await reconnect;
  assert.equal(error.textContent, "");
  sync();
  assert.equal(status.textContent, "—");
  assert.ok(!input.checked && input.disabled);
  assert.equal(requests.length, 3);
});

test("font controls restore independent valid sizes, save each step and reset all three", () => {
  const saved = new Map([["hm901rFont_list","115"],["hm901rFont_player","103"],["hm901rFont_ui","140"]]);
  const css = {}, reset = {}, outputs = {};
  const controls = ["list","player","ui"].map(name => ({
    id:name + "Size", name, value:100, defaultValue:100, min:80, max:name === "ui" ? 120 : 140, step:5,
    previousElementSibling:{}, nextElementSibling:{}, style:{setProperty() {}}, setAttribute() {},
    get valueAsNumber() { return Number(this.value); },
    stepUp() { this.value = this.valueAsNumber + 5; },
    stepDown() { this.value = this.valueAsNumber - 5; },
    dispatchEvent(event) { this["on" + event.type](); }
  }));
  const panel = {querySelectorAll: () => controls, querySelector: key => outputs[key] ??= {}};
  globalThis.document = {
    getElementById: id => ({fontSettings:panel, resetFontSizes:reset})[id],
    documentElement:{style:{setProperty(name, value) { css[name] = Number(value); }}}
  };
  const old = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
  Object.defineProperty(globalThis, "localStorage", {configurable:true, value:{
    getItem: key => saved.get(key), setItem: (key, value) => saved.set(key, String(value))
  }});
  try {
    setupFontSizes();
    assert.deepEqual(css, {"--list-scale":1.15, "--player-scale":1, "--ui-scale":1});
    controls[0].previousElementSibling.onclick();
    controls[1].nextElementSibling.onclick();
    controls[2].value = 120;
    controls[2].oninput();
    assert.ok(controls[2].nextElementSibling.disabled);
    assert.equal(outputs['output[for="uiSize"]'].value, "120%");
    assert.deepEqual([...saved.values()], ["110","105","120"]);
    reset.onclick();
    assert.deepEqual([...saved.values()], ["100","100","100"]);
    assert.deepEqual(Object.values(css), [1,1,1]);
  } finally {
    if (old) Object.defineProperty(globalThis, "localStorage", old);
    else delete globalThis.localStorage;
  }
});

test("the header lock and HOLD label follow the same state on events, disconnect and reconnect", () => {
  const elements = {holdBadge: {hidden:true}, holdState: {textContent:""}};
  globalThis.document = {getElementById: id => elements[id]};
  for (const [state, label] of [
    [{hold:false}, "Off"], [{hold:true}, "On"], [undefined, "On"], [{hold:false}, "Off"],
    [{hold:true}, "On"], [null, ""], [{hold:true}, "On"]
  ]) {
    showHold(state);
    assert.equal(elements.holdState.textContent, label);
    assert.equal(elements.holdBadge.hidden, label !== "On");
  }
});

test("the bridge serializes commands while still receiving player events", async () => {
  const messages = [], updates = [];
  globalThis.window = {};
  globalThis.document = {getElementById: () => ({})};
  globalThis.Android = {post(id, body) { messages.push({id, body: JSON.parse(body)}); }};
  const session = {version:4, sample:9};
  const api = createApi(session, {accept: data => updates.push(data)});
  const first = api.request("settings", {name:"BUTTONS"});
  const second = api.request("queueView", {offset:32});
  await turn();
  assert.equal(messages.length, 1);
  assert.deepEqual(messages[0].body, {version:4, action:"settings", name:"BUTTONS"});
  window.remoteReply("old-page-1", {});
  window.remoteEvent({version:3, sample:12});
  window.remoteEvent({version:4, sample:8});
  window.remoteEvent({version:4, sample:9, error:"Volume rejected"});
  window.remoteEvent({version:4, sample:10});
  assert.deepEqual(updates.map(update => update.sample), [9, 10]);
  window.remoteReply(messages[0].id, {settings:{}});
  assert.deepEqual(await first, {settings:{}});
  await turn();
  assert.equal(messages.length, 2);
  assert.notEqual(messages[1].id, messages[0].id);
  window.remoteReply(messages[0].id, {wrong:true});
  window.remoteReply(messages[1].id, {page:{}});
  assert.deepEqual(await second, {page:{}});
  window.remoteEvent({version:5, sample:0, manualDisconnect:true});
  assert.equal(updates.at(-1).manualDisconnect, true);
});

test("page reads update their list without repainting unchanged playback or hiding changes", async t => {
  const saved = {document:globalThis.document, window:globalThis.window, Android:globalThis.Android};
  t.after(() => Object.assign(globalThis, saved));
  const session = {version:4, sample:9, order:{id:5, index:10}};
  const updates = [], nodes = {};
  let reply;
  globalThis.window = {};
  globalThis.document = {getElementById:id => nodes[id] ??= {}};
  globalThis.Android = {post(id) { window.remoteReply(id, reply); }};
  const api = createApi(session, {accept(data) {
    if (data.broken) throw new Error("Render failed");
    updates.push(data);
  }});
  for (const action of ["catalogRows", "queueView"]) {
    reply = {...session, rows:[{id:5}]};
    assert.equal(await api.request(action), reply);
  }
  assert.equal(updates.length, 0);
  for (const change of [{order:{id:6, index:10}}, {order:{id:5, index:11}},
    {sample:10}, {version:5}, {error:"Read failed"}, {warning:"Warning"}]) {
    reply = {...session, ...change};
    await api.request("queueView");
    assert.equal(updates.at(-1), reply);
  }
  reply = {...session, broken:true};
  try {
    assert.equal(await api.request("next"), reply);
    assert.match(nodes.message.textContent, /update the screen/);
  } finally { notify(""); }
});

function connectionScreen(t, hidden = false) {
  const saved = {document:globalThis.document, window:globalThis.window, Android:globalThis.Android};
  t.after(() => Object.assign(globalThis, saved));
  const nodes = {}, calls = [], pending = [];
  globalThis.document = {hidden, getElementById:id => nodes[id] ??= {}};
  globalThis.window = {};
  globalThis.Android = {post(id, body) {
    pending.push(id);
    const {action, version, ...args} = JSON.parse(body);
    calls.push([action, args]);
  }};
  const session = {version:1, sample:0, connected:false};
  const api = createApi(session, {accept(data) {
    session.connected = !!data.mode;
    session.sample = data.sample;
    connection.update(data);
  }});
  const connection = createConnection(session, api, "Tap to connect");
  const snapshot = data => ({version:1, sample:session.sample + 1, ...data});
  return {
    calls, button:nodes.connect, disconnect:connection.disconnect,
    async check(foreground = false) { connection.check(foreground); await turn(); },
    event(data) { window.remoteEvent(snapshot(data)); },
    async reply(data) {
      assert.equal(pending.length, 1);
      window.remoteReply(pending.shift(), snapshot(data));
      await turn();
    }
  };
}

test("a hidden launch and a late first poll defer the initial connection until the UI is visible", async t => {
  const ui = connectionScreen(t, true);
  await ui.check(true);
  await ui.check();
  assert.deepEqual(ui.calls, []);
  document.hidden = false;
  await ui.check(true);
  await ui.check(true);
  assert.deepEqual(ui.calls, [["poll", {foreground:true}]]);
  document.hidden = true;
  await ui.reply({mode:null});
  await ui.check();
  assert.equal(ui.calls.length, 1);
  document.hidden = false;
  await ui.check(true);
  assert.deepEqual(ui.calls[1], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:null, error:"Not paired"});
  await ui.check();
  await ui.check(true);
  assert.equal(ui.calls.length, 2);
  assert.equal(ui.button.disabled, false);
});

test("returning after an unexpected loss reconnects once and only polls while visible", async t => {
  const ui = connectionScreen(t);
  await ui.check(true);
  await ui.reply({mode:null});
  assert.deepEqual(ui.calls[1], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:"bluetooth"});
  await ui.check();
  assert.deepEqual(ui.calls[2], ["poll", {}]);
  await ui.reply({mode:"bluetooth"});
  document.hidden = true;
  await ui.check();
  ui.event({mode:null});
  await ui.check();
  assert.equal(ui.calls.length, 3);
  document.hidden = false;
  await ui.check(true);
  await ui.check(true);
  await ui.check();
  assert.equal(ui.calls.length, 4);
  assert.deepEqual(ui.calls[3], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:null, error:"Player unavailable"});
  await ui.check();
  assert.deepEqual(ui.calls[4], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:"bluetooth"});
  await ui.check(true);
  assert.deepEqual(ui.calls[5], ["poll", {foreground:true}]);
  await ui.reply({mode:"bluetooth"});
});

test("manual disconnect survives visibility changes and an explicit connect re-enables retries", async t => {
  const ui = connectionScreen(t);
  await ui.check(true);
  await ui.reply({mode:null, manualDisconnect:true});
  await ui.check(true);
  await ui.check();
  assert.equal(ui.calls.length, 1);
  ui.button.onclick();
  await turn();
  assert.deepEqual(ui.calls[1], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:"bluetooth"});
  ui.event({mode:null});
  await ui.check(true);
  assert.deepEqual(ui.calls[2], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:"bluetooth"});
  ui.disconnect();
  await ui.check(true);
  assert.deepEqual(ui.calls[3], ["disconnect", {}]);
  await ui.reply({mode:null, manualDisconnect:true});
  document.hidden = true;
  await ui.check();
  document.hidden = false;
  await ui.check(true);
  await ui.check();
  assert.equal(ui.calls.length, 4);
});

test("a foreground poll can discover a lost link while manual notification disconnect wins over retry", async t => {
  const ui = connectionScreen(t);
  await ui.check(true);
  await ui.reply({mode:"bluetooth"});
  await ui.check(true);
  await ui.reply({mode:null, error:"Disconnected"});
  assert.deepEqual(ui.calls[2], ["connect", {mode:"bluetooth"}]);
  await ui.reply({mode:"bluetooth"});
  document.hidden = true;
  ui.event({mode:null, manualDisconnect:true});
  document.hidden = false;
  await ui.check(true);
  assert.equal(ui.calls.length, 3);
});

test("albums take the first available cover within the same album artist", () => {
  const song = (albumArtist, cover) => ({audio:{tags:{artist:"Guest", albumArtist, album:"Live"}}, cover});
  const first = song("Band"), second = song("Band", "/art/0.jpg");
  const tracks = [first, song("Guest"), second, song("Band", "/art/629.jpg")];
  const albums = group(tracks, false);
  assert.equal(albums.length, 2);
  assert.equal(albums[0].cover, second.cover);
  assert.equal(albums[1].cover, undefined);
  assert.equal(group(tracks, true)[0].cover, undefined);
  assert.equal(first.cover, undefined);
});

test("album counts, rows, folders and bookmarks agree with native album identity", async () => {
  const song = (id, artist, album, artKey, cover) => ({
    id, parent:-1, name:id + ".flac", artKey, cover, audio:{tags:{artist, album}}
  });
  const first = song(1, "West Pier", "Blue Hour", "blue");
  const second = song(2, "WEST PIER", "Blue  Hour", "blue", "/a.jpg");
  const dir = {folder:true, id:-1, parent:0, name:"Music"};
  const library = await readLibrary({request:async () => ({rows:[dir, first, second]})}, "v1", () => true);
  const albums = group(library.tracks, false);
  assert.equal(library.albums, 1);
  assert.equal(albums.length, 1);
  assert.deepEqual(albums[0].tracks, [first, second]);
  assert.equal(albums[0].cover, "/a.jpg");
  assert.equal(dir.artKey, "blue");
  assert.equal(dir.cover, albums[0].cover);
  const route = trackRoute(library, "albums", second);
  const reordered = {...library, tracks:[second, first]};
  assert.deepEqual(restoreRoute(reordered, route)[0].tracks, [second, first]);
  assert.deepEqual(restoreRoute(reordered, [{kind:"album", name:"Blue Hour", detail:"West Pier"}]), []);
});

test("tracks without album tags still share Unknown album by artist despite file-specific art keys", async () => {
  const song = (id, artist, album) => ({id, parent:0, name:id + ".flac", artKey:"file" + id,
    audio:{tags:{artist, album}}});
  const rows = [song(1, "Band"), song(2, "Band", "  "), song(3, "Solo")];
  const library = await readLibrary({request:async () => ({rows})}, "v1", () => true);
  const albums = group(library.tracks, false);
  assert.equal(library.albums, 2);
  assert.equal(albums.length, 2);
  assert.equal(albums[0].name, "Unknown album");
  assert.equal(albums[0].artKey, undefined);
  assert.deepEqual(albums[0].tracks, rows.slice(0, 2));
});

test("recursive folder search uses names and folder playback keeps the chosen display order", async () => {
  const music = {folder:true, id:-1, parent:0, name:"Music"};
  const songs = [1,2,3].map(id => ({id, parent:-1, name:id + ".flac", audio:{tags:{artist:"Band"}}}));
  const library = await readLibrary({request:async () => ({rows:[music, ...songs]})}, "v1", () => true);
  const find = (folder, query) => catalogEntries(library, "folders", folder, query).entries;
  assert.deepEqual(find(null, "Band"), []);
  assert.deepEqual(find(null, "2.flac"), [songs[1]]);
  assert.deepEqual(find(music, "Band"), songs);
  assert.deepEqual(trackRoute(library, "folders", songs[1]), [music]);
  const order = sortPreferences("folders", {getItem:key => key === "hm901rSort_folders" ? "name,desc" : null});
  const sort = rows => sortEntries(rows, order);
  assert.deepEqual(sort(find(music, "")).map(row => row.id), [3,2,1]);
  assert.deepEqual(selection(music, library.children, sort).ids, [3,2,1]);
  assert.deepEqual(library.children.get(music.id), songs);
});

test("a replacement library retires pending track sorting and keeps its player order intact", async () => {
  let completed = 0;
  const sorted = createTrackOrder(() => completed++, turn);
  const tracks = Array.from({length:600}, (_, id) => ({id, name:String(id)}));
  const order = {mode:"device", reverse:true};
  assert.equal(sorted.get(tracks, order), undefined);
  sorted.clear();
  const replacement = [{id:1, search:"one"}, {id:2, search:"two"}];
  const items = sorted.get(replacement, order);
  await turn();
  assert.equal(completed, 0);
  assert.deepEqual(items.map(row => row.id), [2,1]);
  assert.deepEqual(catalogEntries({tracks:replacement}, "tracks", null, "two", items).entries, [replacement[1]]);
  assert.equal(sorted.get(replacement, order), items);
  assert.deepEqual(sorted.get(replacement, {...order, reverse:false}), replacement);
  assert.deepEqual(replacement.map(row => row.id), [1,2]);
});

test("art keeps one image, ignores late loads and restores the fallback on a decode error", () => {
  let image;
  const art = {querySelector: () => image, append: el => { image = el; }};
  const saved = globalThis.document;
  try {
    globalThis.document = {createElement: () => ({
      classList: new Set(), remove() { if (image === this) image = null; }
    })};
    showCover(art, "/art/0.jpg", true);
    const old = image;
    assert.equal(old.loading, "lazy");
    showCover(art, "/art/0.jpg", true);
    assert.equal(image, old);
    showCover(art, "/art/600.jpg");
    old.onload();
    assert.equal(image.classList.has("loaded"), false);
    image.onload();
    assert.ok(image.classList.has("loaded"));
    showCover(art);
    assert.equal(image, null);
    showCover(art, "/art/0.jpg");
    image.onerror();
    assert.equal(image, null);
  } finally { globalThis.document = saved; }
});

test("album folders pick up shared artwork across discs and keep mixed folders plain", async () => {
  const dir = (id, parent = 0) => ({id, parent, folder:true, name:"Directory"});
  const track = (id, parent, album, cover) => ({id, parent, name:"Song", artKey:album, cover,
    audio:{tags:{album, artist:"Band"}}});
  const rows = [dir(-2, -1), dir(-4, -2), dir(-1), dir(-3, -2), dir(-5, -1), dir(-6), dir(-7, -6),
    dir(-8, -1), track(1,-3,"Blue"), track(2,-3,"Blue","/a.jpg"), track(3,-4,"Blue"),
    track(4,-5,"Red","/r.jpg"), track(5,-7,"Green"), track(6,-8,"Pink","/p.jpg"), track(7,-8,"Yellow")];
  const api = {request: async (_, {offset}) => ({rows:rows.slice(offset,offset+4),more:offset+4 < rows.length})};
  const {byId} = await readLibrary(api, "mounted", () => true);
  for (const id of [-2,-3,-4]) {
    assert.equal(byId.get(id).cover, "/a.jpg");
    assert.equal(byId.get(id).artKey, "Blue");
  }
  assert.equal(byId.get(-5).cover, "/r.jpg");
  assert.equal(byId.get(-7).artKey, "Green");
  for (const id of [-1,-6,-8]) assert.equal(byId.get(id).artKey, undefined);
});

test("the library loads in bounded pages and aborts on a card change or stalled read", async () => {
  const all = Array.from({length:513}, (_, i) => ({id:i+1, parent:-1, name:"Song " + i, duration:500, bytes:1500}));
  all[0] = {id:-1, parent:0, name:"Folder", folder:true};
  all[1].audio = {tags:{artist:"Test Artist", album:"One"}};
  const seen = [];
  const api = {
    async request(action, {token, offset, limit}) {
      assert.equal(action, "catalogRows");
      assert.equal(token, "current");
      assert.equal(limit, 256);
      if (offset > 0) assert.ok(all[offset - 1].search, "previous page indexed before the next request");
      seen.push(offset);
      return {rows:all.slice(offset,offset+limit), more:offset+limit < all.length};
    }
  };
  const index = await readLibrary(api, "current", () => true);
  assert.deepEqual(index.tracks, all.slice(1));
  assert.equal(index.byId.get(513), all[512]);
  assert.equal(index.tracks[0].search, "song 1 test artist one");
  assert.equal(index.children.get(-1).length, 512);
  assert.equal(index.folders, 1);
  assert.equal(index.artists, 2);
  assert.equal(index.albums, 2);
  assert.equal(index.duration, 512 * 500);
  assert.equal(index.bytes, 512 * 1500);
  assert.deepEqual(seen, [0,256,512]);
  seen.length = 0;
  assert.equal(await readLibrary(api, "current", () => !seen.length), null);
  assert.deepEqual(seen, [0]);
  const stuck = {request: async () => ({rows:[], more:true})};
  assert.equal(await readLibrary(stuck, "current", () => true), null);
  let valid = true;
  const changed = {request: async () => { valid = false; return {rows:[{id:2}], more:false}; }};
  assert.equal(await readLibrary(changed, "current", () => valid), null);
});

test("sorting paged tracks keeps ties, the last partial page and original player order intact", async () => {
  const tracks = Array.from({length:5003}, (_, id) => ({id, disc:(id * 17) % 23}));
  const original = tracks.slice();
  for (const direction of [1, -1]) {
    const compare = (a,b) => direction * (a.disc - b.disc);
    const ordered = await orderTracks(tracks, compare, () => true, turn);
    assert.deepEqual(ordered, original.slice().sort(compare));
    assert.deepEqual(tracks, original);
  }
});

test("Tracks jumps to a distant song and keeps wrapped rows anchored in a bounded window", () => {
  const items = Array.from({length:20000}, (_, i) => i);
  const padding = new Map(), children = [];
  let created = 0, observing = false;
  globalThis.ResizeObserver = class {
    observe() { observing = true; }
    disconnect() { observing = false; }
  };
  globalThis.document = {createDocumentFragment: () => ({nodes:[], append(row) { this.nodes.push(row); }})};
  const rows = {
    children, scrollTop:0, clientHeight:600,
    classList:{add() {}, remove() {}},
    style:{
      setProperty(key, value) { padding.set(key, parseFloat(value)); },
      removeProperty(key) { padding.delete(key); }
    },
    get firstElementChild() { return children[0]; },
    get lastElementChild() { return children.at(-1); },
    replaceChildren(fragment) { children.length = 0; this.append(fragment); },
    append(fragment) { children.push(...fragment.nodes); },
    prepend(fragment) { children.unshift(...fragment.nodes); }
  };
  const list = trackWindow(rows, items, id => {
    created++;
    return {
      id, offsetHeight:id % 2 ? 63 : 104,
      get offsetTop() {
        return children.slice(0, children.indexOf(this)).reduce((y, row) => y + row.offsetHeight, padding.get("--above"));
      },
      remove() { children.splice(children.indexOf(this), 1); }
    };
  });
  assert.equal(list.show(19200).id, 19200);
  assert.ok(created < 80);
  for (const index of [-8, 2, -8]) {
    const anchor = children.at(index), first = children[0];
    rows.scrollTop = anchor.offsetTop + 17;
    list.scroll();
    assert.notEqual(children[0], first);
    assert.ok(children.includes(anchor));
    assert.equal(rows.scrollTop - anchor.offsetTop, 17);
    assert.ok(children.length < 80);
    assert.ok(children.every((row, i) => row.id === children[0].id + i));
  }
  const previous = list.position();
  rows.clientHeight = 0;
  rows.scrollTop = 0;
  list.scroll();
  assert.deepEqual(list.position(), previous);
  rows.clientHeight = 600;
  list.scroll();
  assert.equal(children[0].id, 0);
  list.restore(previous);
  assert.deepEqual(list.position(), previous);
  assert.equal(list.show(19999).id, 19999);
  assert.equal(padding.get("--below"), 0);
  rows.clientHeight = 0;
  const behindQueue = list.show(11500);
  rows.clientHeight = 600;
  list.scroll();
  assert.equal(behindQueue.offsetTop + behindQueue.offsetHeight / 2 - rows.scrollTop, 300);
  assert.ok(created < 300);
  list.close();
  assert.equal(observing, false);
  assert.equal(padding.size, 0);
  delete globalThis.ResizeObserver;
});

test("a dragged line keeps its contents, typography and visibility without changing the undo snapshot", () => {
  const rows = defaults("player");
  Object.assign(rows[0], {size:32, italic:true, color:"#ffaabb", weight:700, hidden:true});
  const snapshot = structuredClone(rows);
  const moved = moveLine(rows, 0, 2);
  assert.deepEqual(moved, [snapshot[1], snapshot[2], snapshot[0]]);
  assert.deepEqual(moveLine(moved, 2, 0), snapshot);
  assert.deepEqual(rows, snapshot);
  const list = defaults("list");
  assert.deepEqual(moveLine(list, 2, 1)[1].blocks, []);
});

test("checking and unchecking fields preserves user separators and removes dangling ones", () => {
  const original = ["title", {sep:" / "}, "artist", {sep:" · "}, "date"];
  const first = toggleField(original, "title");
  assert.deepEqual(first, ["artist", {sep:" · "}, "date"]);
  assert.deepEqual(toggleField(first, "artist"), ["date"]);
  assert.deepEqual(toggleField(["date"], "date"), []);
  assert.deepEqual(toggleField(original, "artist"), ["title", {sep:" / "}, "date"]);
  assert.deepEqual(toggleField(toggleField(original, "date"), "date"), original);
  assert.deepEqual(toggleField([], "bitrate"), ["bitrate"]);
  const lines = [{blocks:["album", {sep:" "}, {sep:"· "}, "artist"]}];
  assert.deepEqual(formatLines(lines, {artist:"Test", album:"First"}), ["First · Test"]);
});

test("track lines use available tags and hide empty rows including the technical line", () => {
  const item = {name:"Intro.fla", audio:{hz:44100, bits:16, channels:2, bps:975000,
    tags:{albumArtist:"Test", date:"1994", track:"01"}}};
  const values = trackValues(item);
  assert.deepEqual(formatLines(defaults("list"), values),
    ["01 · Intro", "Test · FLAC · 975 kbps", ""]);
  const lines = defaults("player");
  assert.deepEqual(formatLines(lines, values), ["Intro", "Test · 1994", "FLAC · 44.1 kHz · 16-bit · Stereo · 975 kbps"]);
  lines[2].blocks = ["depth", {sep: " / "}, "rate", {sep: " / "}, "channels"];
  assert.equal(formatLines(lines, values)[2], "16-bit / 44.1 kHz / Stereo");
  lines[2].blocks = [];
  assert.deepEqual(formatLines(lines, values), ["Intro", "Test · 1994", ""]);
  lines[0].blocks = [];
  assert.deepEqual(formatLines(lines, values), ["", "Test · 1994", ""]);
  assert.deepEqual(formatLines(lines, trackValues({name:"Intro.flac"})), ["", "Intro", ""]);
  assert.equal(trackValues({name:"Test.dsf", audio:{codec:3, hz:2822400, bits:1, channels:2}}).audio,
    "DSD64 · Stereo");
});

test("all six lines keep independent fields and styles after a restart", () => {
  const prefs = new Map();
  const storage = {getItem: key => prefs.get(key) ?? null};
  const layouts = readLayouts(storage);
  layouts.list[0].size = 18;
  layouts.player[1].blocks = ["album", {sep:" / "}, "date"];
  layouts.player = moveLine(layouts.player, 0, 2);
  Object.assign(layouts.list[2], {blocks:["duration"], size:48, italic:true, weight:500, color:"#ffddee"});
  Object.assign(layouts.player[2], {blocks:["name"], size:8, hidden:true});
  prefs.set(layoutKey, JSON.stringify(layouts));
  assert.deepEqual(readLayouts(storage), layouts);
});

test("empty or hidden slots collapse in both views without borrowing another line's style", () => {
  for (const key of ["list", "player"]) {
    const lines = defaults(key);
    lines[0].blocks = [];
    lines[1].hidden = true;
    Object.assign(lines[2], {blocks:["title"], size:31});
    assert.deepEqual(visibleLines(lines, {title:"Intro"}), [{line:lines[2], text:"Intro"}]);
    lines[2].hidden = true;
    assert.deepEqual(visibleLines(lines, {title:"Intro"}), []);
  }
});

test("damaged track preferences fall back without losing valid lines and styles", () => {
  const layouts = {list: defaults("list"), player: defaults("player")};
  layouts.player[0] = {blocks:["bad"], size:141, weight:100, italic:"yes", color:"invalid"};
  layouts.player[1].blocks = [{sep:"too many characters"}];
  layouts.player[1].size = 28;
  layouts.player[2].blocks = [];
  const restored = readLayouts({getItem: () => JSON.stringify(layouts)});
  assert.deepEqual(restored.player[0], defaults("player")[0]);
  assert.deepEqual(restored.player[1], {...defaults("player")[1], size:28});
  assert.deepEqual(restored.player[2].blocks, []);
  assert.deepEqual(readLayouts({getItem: () => "{"}).player, defaults("player"));
});

// Drive the handlers installed by setupPhone, including the browser's cancelable
// touchend. A prevented touchend suppresses the click on the original row.
function swipeScreen({canOpen = true, withPlayer = false, searches = {}} = {}) {
  const handlers = {}, nodes = {}, calls = [];
  const get = id => nodes[id] ??= {
    id, dataset:{}, hidden: ["collection","message"].includes(id), inert:id.endsWith("SearchBar"), disabled:false,
    classList:{toggle() {}}, attrs:{}, setAttribute(key, value) { this.attrs[key] = value; },
    addEventListener(type, handler, options) {
      if (id !== "screen") return;
      if (type === "touchend" || type === "touchmove") assert.equal(options.passive, false);
      handlers[type] = handler;
    },
    blur() { calls.push("blur " + id); },
    click() { calls.push(id); this.onclick?.(); }
  };
  const tabs = ["folders", "artists", "albums", "tracks"].map(name => ({
    click() { calls.push(name); current = this; }
  }));
  let current = tabs[0], blocked = false;
  tabs.forEach((tab, i) => {
    tab.previousElementSibling = tabs[i-1];
    tab.nextElementSibling = tabs[i+1];
  });
  get("catalogViews").querySelector = selector => selector === '[aria-pressed="true"]' ? current : null;
  get("catalogViews").firstElementChild = {matches: selector => get("catalogViews").querySelector(selector) === tabs[0]};
  get("art").getBoundingClientRect = () => ({top:122});
  globalThis.document = {getElementById:get, querySelector: s => s === "header" ? get("header") : blocked ? {} : null, addEventListener() {}};
  globalThis.window = {matchMedia: () => ({matches:true}), addEventListener() {}};
  const moves = [];
  const sheet = withPlayer ? setupPlayerSheet({
    showQueue() { get("collection").hidden = false; },
    showCatalog() { get("collection").hidden = true; }
  }, {
    settle(n, animate, vertical) { calls.push(["settle", n, !!vertical]); },
    pull(from, to, vertical, sign) { return distance => calls.push(["pull", from, to, vertical ? distance : distance * sign]); }
  }) : {
    page:"library",
    startHorizontal() { return false; },
    start(up) { if (!up) return false; calls.push("start"); return canOpen; },
    drag(up) { calls.push(["drag", up]); },
    finish(commit) { calls.push(["finish", commit]); }
  };
  setupPhone(sheet, {
    drag(dx) { moves.push(dx); },
    finish() { moves.push("reset"); }
  }, searches);

  let touchY;
  const point = (dx = 0, dy = 0) => ({clientX:160 + dx, clientY:touchY + dy});
  const parents = {
    expandPlayer:"transportFooter",
    deviceMenu:"devicePanel", devicePanel:"playerDrawer", openDeviceMenu:"playerHeader", listRows:"collection",
    listHeader:"collection", queueStatus:"collection", queueSearch:"listHeader",
    catalogFilter:"catalogPanel", catalogPath:"catalogFilter", catalogSearch:"catalogFilter",
    playerHeader:"devicePanel", playerPower:"playerHeader", playerDisconnect:"playerHeader",
    art:"playerDrawer", details:"playerDrawer", miniQueue:"transportFooter",
    recordStage:"playerDrawer", timeline:"playerDrawer", seek:"timeline",
    duration:"timeline", buttons:"transportFooter", toggle:"buttons", shuffle:"buttons"
  };
  const buttons = ["playerPower", "playerDisconnect", "miniQueue", "toggle", "shuffle", "duration"];
  function start(id, count = 1, y = 300) {
    touchY = y;
    const target = get(id);
    target.closest = selector => {
      const selectors = selector.split(/,\s*/);
      for (let node = id; node; node = parents[node]) {
        if (selectors.includes("#" + node) || (buttons.includes(node) && selectors.includes("button")) ||
            (["catalogSearch","queueSearch"].includes(node) && selectors.includes(".searchBar")) ||
            (["seek","slider","catalogSearch","queueSearch"].includes(node) && selectors.includes("input"))) return get(node);
      }
      return null;
    };
    handlers.touchstart({target, touches:Array(count).fill(point())});
  }
  function dispatch(type, touches, changedTouches = []) {
    const event = {touches, changedTouches, cancelable:true, defaultPrevented:false,
      preventDefault() { this.defaultPrevented = true; }};
    handlers[type](event);
    return event.defaultPrevented;
  }
  function end(dx, dy, count = 1) { return dispatch("touchend", [], Array(count).fill(point(dx, dy))); }
  return {
    get, calls, start, end, moves, sheet,
    move(dx, dy, count = 1) { return dispatch("touchmove", Array(count).fill(point(dx,dy))); },
    cancel() { handlers.touchcancel(); },
    block(value) { blocked = value; },
    swipe(id, dx, dy) { start(id); return end(dx,dy); }
  };
}

test("search pulls start at the header or the list edge and never hijack scrolling or path gestures", () => {
  for (const queue of [false,true]) {
    const moves = [];
    const find = {open:false, drag(dy) { moves.push(dy); }, finish(commit, down) { if (commit) this.open = down; }};
    const {swipe, start, move, cancel, end, get, sheet} = swipeScreen({
      withPlayer:true, searches:queue ? {queue:find} : {library:find}
    });
    sheet.reset();
    if (queue) get("miniQueue").click();
    const rows = queue ? "listRows" : "catalogRows", header = queue ? "listHeader" : "catalogPath";
    get(rows).scrollTop = 90;
    start(rows); get(rows).scrollTop = 0;
    assert.equal(end(0,100), false);
    start(rows); assert.ok(move(3,53)); cancel();
    assert.deepEqual(moves,[53]);
    assert.ok(!find.open);
    assert.ok(swipe(rows,0,110));
    assert.ok(find.open);
    assert.equal(swipe(rows,1,-120), false);
    assert.ok(find.open);
    start(queue ? "queueSearch" : "catalogSearch", 1, queue ? 24 : 70);
    assert.ok(end(0, queue ? -20 : -58));
    assert.ok(!find.open);
    get(rows).scrollTop = 85;
    assert.ok(swipe(header,1,92));
    assert.ok(find.open);
    assert.equal(sheet.page, queue ? "queue" : "library");
  }
});

test("the library follows a finger and settles on short or cancelled drags", () => {
  const {start, move, end, cancel, moves, calls} = swipeScreen();
  start("catalogRows");
  move(-24, 2);
  end(-25, 2);
  start("catalogViews");
  move(-70, 5);
  cancel();
  assert.deepEqual(moves, [-24, "reset", -70, "reset"]);
  assert.deepEqual(calls, []);
});

test("horizontal swipes between library tabs never toggle the queue", () => {
  const {swipe, calls, get} = swipeScreen();
  swipe("catalogRows", 90, 0);
  assert.deepEqual(calls, []); // No tab before Folders when the player is unavailable.
  for (const id of ["catalogRows", "catalogViews", "catalogRows"]) assert.ok(swipe(id, -90, 8));
  assert.deepEqual(calls, ["blur catalogSearch", "artists", "blur catalogSearch", "albums", "blur catalogSearch", "tracks"]);
  calls.length = 0;
  swipe("catalogRows", -90, 0);
  assert.equal(get("collection").hidden, true);
  assert.deepEqual(calls, []);
  assert.ok(swipe("catalogViews", 90, 0));
  assert.deepEqual(calls, ["blur catalogSearch", "albums"]);
  calls.length = 0;
  get("collection").hidden = false;
  assert.equal(swipe("listRows", 0, 0), false);
  assert.equal(swipe("listRows", -5, 120), false);
  for (const id of ["listRows", "listActions", "queueStatus"]) {
    swipe(id, -90, 0);
    swipe(id, 90, 0);
    swipe(id, 0, 90);
    swipe(id, 0, -90);
  }
  assert.equal(get("collection").hidden, false);
  assert.deepEqual(calls, []);
});

test("a fast upward swipe advances one level without changing the library or queue", () => {
  const {swipe, calls, get} = swipeScreen();
  for (const hidden of [true, false]) {
    get("collection").hidden = hidden;
    for (const id of ["expandPlayer", "miniQueue", "transportFooter"]) {
      swipe(id, 0, 90);
      swipe(id, -90, 0);
      assert.deepEqual(calls, [], id);
      assert.ok(swipe(id, 8, -90), id);
      assert.deepEqual(calls, ["start", ["finish", true]], id);
      assert.equal(get("collection").hidden, hidden);
      calls.length = 0;
    }
  }
});

test("mini-player follows upward motion only past the intent threshold and commits at 44 pixels", () => {
  const {start, move, end, calls} = swipeScreen();
  start("expandPlayer");
  assert.equal(move(0, -8), false);
  assert.equal(move(10, -15), false);
  assert.deepEqual(calls, []);
  assert.ok(move(5, -16));
  assert.ok(move(4, -35));
  assert.deepEqual(calls, ["start", ["drag",16], ["drag",35]]);
  assert.ok(end(3, -44));
  assert.deepEqual(calls.at(-1), ["finish",true]);
  assert.equal(end(3, -90), false);
});

test("an interrupted, short or diagonal lift returns to the mini-player", () => {
  const {start, move, end, cancel, calls} = swipeScreen();
  for (const stop of [() => end(0, -43), () => end(60, -80), cancel, () => move(0, -60, 2)]) {
    start("expandPlayer");
    move(0, -25);
    stop();
    assert.deepEqual(calls, ["start", ["drag",25], ["finish",false]]);
    calls.length = 0;
    assert.equal(end(0, -90), false);
  }
});

test("vertical gestures lift the player, open the device menu and return to the list", () => {
  const {start, move, end, get, swipe, calls, sheet} = swipeScreen({withPlayer:true});
  sheet.reset();
  assert.ok(get("fullPlayer").inert);
  assert.ok(!get("expandPlayer").inert);
  start("expandPlayer");
  assert.ok(move(3, -96));
  assert.deepEqual(calls.at(-1), ["pull", "library", "player", 96]);
  end(3, -750);
  assert.ok(!get("fullPlayer").inert);
  assert.ok(get("sidePane").inert);
  assert.equal(swipe("art", 3, -120), false);
  assert.equal(sheet.page, "player");
  swipe("openDeviceMenu", 0, 120);
  assert.equal(sheet.page, "device");
  assert.ok(!get("deviceMenu").inert && get("sidePane").inert);
  swipe("deviceMenu", 0, -120);
  assert.equal(sheet.page, "player");
  assert.ok(window.remoteBack());
  assert.ok(get("fullPlayer").inert && !get("sidePane").inert);
  assert.deepEqual(calls.filter(([op]) => op === "settle").map(([,level]) => level),
    ["library", "player", "device", "player", "library"]);
});

test("the moving header keeps both controls active, toggles, and follows cancelled pulls", () => {
  const {get, sheet, start, move, cancel, calls, swipe} = swipeScreen({withPlayer:true});
  const toggle = get("openDeviceMenu");
  function check(open) {
    assert.equal(sheet.page, open ? "device" : "player");
    assert.equal(toggle.attrs["aria-expanded"], String(open));
    assert.equal(get("deviceMenu").inert, !open);
    for (const id of ["playerHeader", "playerDisconnect", "openDeviceMenu", "playerPower"])
      assert.equal(get(id).inert, false, id);
  }
  sheet.reset(true);
  check(false);
  toggle.click();
  check(true);
  toggle.click();
  check(false);
  start("playerDisconnect");
  assert.ok(move(0, 60));
  assert.deepEqual(calls.at(-1), ["pull", "player", "device", 60]);
  cancel();
  check(false);
  assert.ok(swipe("playerPower", 0, 90));
  check(true);
  start("playerPower");
  assert.ok(move(0, -55));
  assert.deepEqual(calls.at(-1), ["pull", "device", "player", 55]);
  cancel();
  check(true);
  assert.ok(swipe("playerHeader", 0, -75));
  check(false);
});

test("from Now playing swipe right to browse, left for queue, and reverse to return", () => {
  const {sheet, swipe, get, start, move, end, cancel} = swipeScreen({withPlayer:true});
  sheet.reset(true);
  swipe("art", 105, -2);
  assert.equal(sheet.page, "library");
  for (let i=0; i<3; i++) swipe("catalogRows", -88, 3);
  assert.equal(sheet.page, "library");
  swipe("catalogRows", -88, 3);
  assert.equal(sheet.page, "player");
  start("art"); move(-95,3); cancel();
  assert.equal(sheet.page, "player");
  swipe("art", -110, 0);
  assert.equal(sheet.page, "queue");
  assert.ok(!get("collection").hidden && !get("sidePane").inert);
  swipe("listRows", 4, 125);
  assert.equal(sheet.page, "queue");
  swipe("listRows", 105, 3);
  assert.equal(sheet.page, "player");
  get("miniQueue").disabled = true;
  assert.equal(swipe("art", -88, 2), false);
  assert.equal(sheet.page, "player");
  start("art"); move(100,2); end(10,3);
  assert.equal(sheet.page, "player");
});

test("a horizontal swipe dismisses the device menu into either list and Back skips the menu", () => {
  for (const [target, dx, destination] of [["deviceMenu", 108, "library"], ["art", -96, "queue"]]) {
    const {sheet, calls, swipe, start, move, cancel, end, get} = swipeScreen({withPlayer:true});
    sheet.reset(true);
    swipe("playerHeader", 0, 105);
    start(target);
    assert.ok(move(dx, 4));
    assert.deepEqual(calls.at(-1), ["pull", "device", destination, dx]);
    cancel();
    assert.equal(sheet.page, "device");
    assert.ok(!get("deviceMenu").inert);
    start(target); move(dx, 2); end(10, 0);
    assert.equal(sheet.page, "device");
    assert.ok(swipe(target, dx, 1));
    assert.equal(sheet.page, destination);
    assert.ok(get("deviceMenu").inert && !get("sidePane").inert);
    assert.equal(get("collection").hidden, destination === "library");
    if (destination === "queue") {
      assert.ok(sheet.back());
      assert.equal(sheet.page, "player");
      assert.ok(sheet.back());
      assert.equal(sheet.page, "library");
    }
  }
});

test("a disabled queue cannot be opened through the device menu", () => {
  const {sheet, get, swipe} = swipeScreen({withPlayer:true});
  sheet.reset(true);
  get("miniQueue").disabled = true;
  get("openDeviceMenu").click();
  assert.equal(swipe("deviceMenu", -90, 0), false);
  assert.equal(sheet.page, "device");
  assert.ok(swipe("deviceMenu", 90, 0));
  assert.equal(sheet.page, "library");
});

test("the outer edges lead to Now playing and folding returns to the same list", () => {
  const {sheet, calls, swipe, start, move, end, cancel, get} = swipeScreen({withPlayer:true});
  sheet.reset();
  for (const [page, target, dx] of [["library", "catalogRows", 96], ["queue", "listRows", -96]]) {
    if (page === "queue") get("miniQueue").click();
    start(target);
    assert.ok(move(dx, 2));
    assert.deepEqual(calls.at(-1), ["pull", page, "player", dx]);
    cancel();
    assert.equal(sheet.page, page);
    start(target);
    move(dx, 2);
    end(-dx, 2);
    assert.equal(sheet.page, page);
    assert.ok(swipe(target, dx, 1));
    assert.equal(sheet.page, "player");
    swipe("art", 0, 100);
    assert.equal(sheet.page, page);
  }
});

test("swiping the tab strip keeps the inner tabs and wraps only at the two ends", () => {
  const {sheet, calls, swipe} = swipeScreen({withPlayer:true});
  sheet.reset();
  for (const tab of ["artists", "albums", "tracks"]) {
    swipe("catalogViews", -90, 0);
    assert.equal(calls.at(-1), tab);
    assert.equal(sheet.page, "library");
  }
  swipe("catalogViews", -90, 0);
  assert.equal(sheet.page, "player");
  swipe("art", 92, 0);
  assert.equal(swipe("expandPlayer", 90, 0), false);
  for (const tab of ["albums", "artists", "folders"]) {
    swipe("catalogRows", 90, 0);
    assert.equal(calls.at(-1), tab);
    assert.equal(sheet.page, "library");
  }
  swipe("catalogViews", 90, 0);
  assert.equal(sheet.page, "player");
});

test("the top of the vinyl separates the device pull-down from a fold to the library", () => {
  const {sheet, calls, start, move, end, swipe, get} = swipeScreen({withPlayer:true});
  sheet.reset(true);
  start("recordStage", 1, 121);
  move(0, 130);
  end(0, 260);
  assert.equal(sheet.page, "device");
  swipe("deviceMenu", 1, -115);
  start("recordStage", 1, 122);
  move(1, 86);
  assert.deepEqual(calls.at(-1), ["pull", "player", "library", 86]);
  end(2, 123);
  assert.deepEqual(calls.at(-1), ["settle", "library", true]);
  get("expandPlayer").click();
  get("art").getBoundingClientRect = () => ({top:60});
  start("recordStage", 1, 95);
  end(0, 115);
  assert.equal(sheet.page, "library");
});

test("a queue origin survives an upward swipe, the device menu, and a cancelled horizontal preview", () => {
  const {sheet, calls, start, move, end, swipe, cancel, get} = swipeScreen({withPlayer:true});
  sheet.reset();
  get("miniQueue").click();
  assert.equal(sheet.page, "queue");
  swipe("expandPlayer", 2, -110);
  swipe("art", 0, -105);
  swipe("playerHeader", 0, 95);
  swipe("deviceMenu", 0, -98);
  start("art"); move(100, 1); cancel();
  assert.equal(sheet.page, "player");
  start("art"); move(4, 125);
  assert.deepEqual(calls.at(-1), ["pull", "player", "queue", 125]);
  end(4, 9);
  assert.equal(sheet.page, "player");
  swipe("art", 0, 90);
  assert.deepEqual(calls.at(-1), ["settle", "queue", true]);
  assert.ok(!get("collection").hidden);
  swipe("listRows", 100, 2);
  assert.ok(sheet.back());
  assert.equal(sheet.page, "queue");
  swipe("expandPlayer", 0, -95);
  swipe("art", 110, 0);
  swipe("expandPlayer", 0, -101);
  swipe("art", 0, 135);
  assert.equal(sheet.page, "library");
});

test("Android Back unwinds the queue and player without cycling or losing the swipe origin", () => {
  const {sheet, swipe, get} = swipeScreen({withPlayer:true});
  const pop = expected => {
    assert.ok(sheet.back());
    assert.equal(sheet.page, expected);
  };
  sheet.reset(true);
  swipe("art", -110, 0);
  pop("player");
  pop("library");
  assert.equal(sheet.back(), false);
  get("miniQueue").click();
  get("expandPlayer").click();
  pop("queue");
  pop("library");
  assert.equal(sheet.back(), false);
  get("expandPlayer").click();
  swipe("art", -110, 0);
  pop("player");
  swipe("art", 0, 110);
  assert.equal(sheet.page, "queue");
  pop("library");
});

test("a new session or unavailable queue falls back to the library", () => {
  for (const reason of ["session","hidden","disabled","duringDrag"]) {
    const {sheet, start, move, end, swipe, get} = swipeScreen({withPlayer:true});
    sheet.reset(true);
    swipe("art", -110, 0);
    swipe("expandPlayer", 0, -90);
    if (reason === "session") sheet.reset(true);
    else if (reason !== "duringDrag") get("miniQueue")[reason] = true;
    start("art"); move(0, 110);
    if (reason === "duringDrag") get("miniQueue").disabled = true;
    end(0, 115);
    assert.equal(sheet.page, "library", reason);
    assert.ok(get("collection").hidden);
  }
});

test("lifting the expanded player never takes a gesture or opens a panel", () => {
  const {sheet, calls, start, move, end} = swipeScreen({withPlayer:true});
  sheet.reset(true);
  for (const id of ["art","details","playerHeader","toggle"]) {
    start(id);
    assert.equal(move(0, -70), false);
    assert.equal(end(0, -125), false);
    assert.equal(sheet.page, "player");
  }
  assert.deepEqual(calls, [["settle","player",false]]);
});

test("cancelled and reversed gestures settle back, resetting the session retires the drag", () => {
  const {start, move, end, cancel, calls, sheet} = swipeScreen({withPlayer:true});
  sheet.reset(true);
  for (const finish of [cancel, () => end(0, -70), () => end(0, 37)]) {
    start("art");
    assert.ok(move(0, 30));
    finish();
    assert.equal(sheet.page,"player");
    assert.deepEqual(calls.at(-1), ["settle", "player", false]);
  }
  start("art");
  move(0, 65);
  sheet.reset();
  end(0, 120);
  assert.deepEqual(calls.at(-1), ["settle", "library", false]);
  assert.equal(sheet.back(), false);
});

test("seeking and unavailable controls retain their gestures", () => {
  const {start, move, end, calls} = swipeScreen();
  for (const dy of [90,-90]) {
    start("seek");
    assert.equal(move(0, dy), false);
    assert.equal(end(0, dy), false);
  }
  assert.deepEqual(calls, []);
  const refused = swipeScreen({canOpen:false});
  refused.swipe("expandPlayer", 0, -100);
  assert.deepEqual(refused.calls, ["start"]);
});

test("taps, short and diagonal drags, list scrolling and path scrolling do not switch panels", () => {
  const {start, move, end, swipe, calls} = swipeScreen();
  for (const [id, dx, dy] of [
    ["catalogRows", 0, 0], ["catalogViews", -43, 0], ["catalogRows", -80, 60],
    ["details", 60, -80], ["catalogRows", 0, -100], ["catalogPath", -110, 0],
    ["catalogSearch", -90, 0], ["seek", 0, -90], ["miniQueue", 0, 0],
    ["details", 0, 0], ["transportFooter", 0, -43]
  ]) assert.equal(swipe(id, dx, dy), false, id);
  start("catalogRows");
  move(3, -21);
  assert.equal(end(-100, -30), false); // A vertical scroll that bent sideways.
  start("details");
  move(20, 1);
  assert.equal(end(30, -110), false);
  assert.deepEqual(calls, []);
  start("catalogRows");
  assert.ok(move(-20, 1));
  assert.ok(end(-44, 0)); // A real swipe must suppress the row click.
  assert.equal(swipe("catalogRows", 0, 0), false); // The next tap is independent.
});

test("empty, cancelled, multi-touch and stale gestures cannot navigate", () => {
  const {get, start, move, end, cancel, block, calls} = swipeScreen();
  assert.equal(end(-90, 0), false);
  for (const count of [0, 2]) {
    start("catalogRows", count);
    assert.equal(end(-90, 0), false);
    start("catalogRows");
    assert.equal(end(-90, 0, count), false);
    start("catalogRows");
    assert.equal(move(-90, 0, count), false);
    assert.equal(end(-90, 0), false);
  }
  start("catalogRows");
  cancel();
  assert.equal(end(-90, 0), false);
  start("catalogRows");
  get("screen").hidden = true;
  assert.equal(end(-90, 0), false);
  get("screen").hidden = false;
  start("catalogRows");
  get("collection").hidden = false;
  assert.equal(end(-90, 0), false);
  get("collection").hidden = true;
  start("catalogRows");
  block(true);
  end(-90, 0);
  start("details");
  block(false);
  assert.equal(end(0, -90), false);
  assert.deepEqual(calls, []);
});

test("unavailable library tools block tab changes independently of the mini-player", () => {
  const {get, swipe, calls} = swipeScreen();
  get("catalogTools").hidden = true;
  swipe("catalogRows", -90, 0);
  assert.deepEqual(calls, []);
  get("miniQueue").disabled = true;
  swipe("expandPlayer", 0, -90);
  assert.deepEqual(calls, ["start", ["finish",true]]);
});

test("Back respects protected operations, nested settings and sharing logs offline", () => {
  const nodes = {}, calls = [];
  const get = id => nodes[id] ??= {
    id, hidden:true, open:false, addEventListener() {},
    click() { calls.push(id); this.onclick?.(); },
    close() { this.open = false; }, showModal() { this.open = true; },
    dispatchEvent() { return id !== "commandStatus"; }
  };
  globalThis.document = {getElementById:get, querySelector: () => null, addEventListener() {}};
  globalThis.window = {addEventListener() {}};
  globalThis.Android = {shareLog: () => calls.push("share"), clearLog: () => calls.push("clear")};
  setupPhone();
  get("commandStatus").showModal();
  assert.equal(window.remoteBack(), true);
  assert.equal(get("commandStatus").open, true);
  get("commandStatus").close();
  get("sorting").showModal();
  get("settingsBack").hidden = false;
  assert.equal(window.remoteBack(), true);
  assert.equal(calls.at(-1), "settingsBack");
  get("sorting").close();
  get("shareLog").click();
  assert.equal(calls.at(-1), "share");
  get("clearLog").click();
  assert.equal(calls.at(-1), "clear");
  assert.equal(window.remoteBack(), false);
  get("screen").hidden = get("catalogTools").hidden = get("catalogSearchBar").inert = false;
  get("catalogUp").disabled = true;
  assert.equal(window.remoteBack(), true);
  assert.equal(calls.at(-1), "catalogSearchClose");
  get("collection").hidden = get("queueSearchBar").inert = false;
  assert.equal(window.remoteBack(), true);
  assert.equal(calls.at(-1), "queueSearchClose");
  get("queueSearchBar").inert = true;
  assert.equal(window.remoteBack(), false); // Only a real player sheet can leave the queue.
});
