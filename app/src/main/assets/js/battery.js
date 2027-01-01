import { $ } from "./ui.js";
import { setupBatteryHistory } from "./battery-history.js";

// Charging permission and live charging activity are separate player states.
export function setupCharging(session, api) {
  const group = $("allowCharging"), input = $("chargingSwitch");
  const error = $("chargingError");
  let writing = false;

  function sync() {
    const enabled = session.connected ? session.playback?.charging_enabled : null;
    input.checked = enabled === true;
    input.disabled = writing || enabled == null;
    $("chargingStatus").textContent = enabled == null ? "—" : enabled ? "On" : "Off";
  }
  input.onchange = async () => {
    const enabled = input.checked;
    if (input.disabled || enabled === session.playback?.charging_enabled) return sync();
    const version = session.version;
    writing = true;
    group.setAttribute("aria-busy", "true");
    error.textContent = "";
    sync();
    try {
      const result = await api.act("charging", {enabled});
      if (session.version === version && (result?.error || session.playback?.charging_enabled !== enabled)) {
        error.textContent = result?.error || "The player did not confirm the change.";
      }
    } finally {
      writing = false;
      group.removeAttribute("aria-busy");
      sync();
    }
  };
  return sync;
}

export function createBattery(session, api, pages) {
  setupBatteryHistory(session, api, pages);
  const sources = {rep: "Standard", vf: "Voltage-based"};
  const source = localStorage.getItem("hm901rBattery") === "vf" ? "vf" : "rep";
  const syncCharging = setupCharging(session, api);
  const advanced = $("advancedStats");
  pages.register("batteryOptions", {
    open() {
      $("chargingError").textContent = "";
      syncCharging();
    }
  });
  $("batterySettings").onclick = () => {
    $("meter").close();
    pages.open("batteryOptions");
    $("openBatteryStyle").focus({preventScroll:true});
  };
  const defaults = {style: "inside", red: 20, green: 50};
  const stored = localStorage.getItem("hm901rIndicator")?.match(/^(inside|beside|circle|text|icon),(\d{1,2}),(\d{1,3})$/);
  const settings = stored && +stored[2] + 1 < +stored[3] && +stored[3] <= 100
    ? {source, style: stored[1], red: +stored[2], green: +stored[3]} : {source, ...defaults};
  function copy(node) {
    const clone = node.cloneNode(true);
    clone.removeAttribute("id");
    return clone;
  }
  const power = $("playerPower");
  const indicator = $("indicator"), styleIndicator = copy(indicator);
  $("openBatteryStyle").lastElementChild.before(styleIndicator);
  const choices = Array.from($("indicatorChoices").querySelectorAll("input"), input => {
    const example = copy(indicator);
    input.after(example);
    input.onchange = () => applyIndicator({style: input.value});
    return {input, example};
  });
  const red = $("redLimit"), green = $("greenLimit");

  function draw(node, level, style) {
    node.dataset.style = style;
    node.dataset.tone = level == null ? "" : level <= settings.red ? "red" : level >= settings.green ? "green" : "yellow";
    node.querySelector(".percent").textContent = level == null ? "—" : level + "%";
    node.querySelector(".level").setAttribute("width", (level ?? 0) * 46 / 100);
    node.querySelector(".arc").setAttribute("stroke-dasharray", (level ?? 0) + " 100");
  }

  function displayLevel() {
    if (session.playback?.battery === 255) return null;
    const value = session.gauge?.[settings.source] ?? session.playback?.battery;
    return value == null ? null : Math.min(100, Math.round(value));
  }

  function drawIndicators(level) {
    draw(indicator, level, settings.style);
    draw(styleIndicator, level, settings.style);
    for (const {input, example} of choices) draw(example, level ?? 65, input.value);
  }

  function syncSettings() {
    $("levelSource").querySelector('[value="' + settings.source + '"]').checked = true;
    red.value = settings.red;
    green.value = settings.green;
    for (const {input} of choices) input.checked = input.value === settings.style;
    showThresholds();
  }

  function showThresholds() {
    const low = settings.red + 1, high = settings.green - 1;
    $("thresholdHint").textContent = "Yellow at " + (low === high ? low : low + "–" + high) + "%";
  }

  function applyIndicator(changes) {
    Object.assign(settings, changes);
    localStorage.setItem("hm901rIndicator", [settings.style, settings.red, settings.green].join(","));
    showBattery();
  }

  // Keep the last valid pair while either threshold is still being typed.
  red.oninput = green.oninput = () => {
    const low = red.valueAsNumber, high = green.valueAsNumber;
    if (!red.validity.valid || !green.validity.valid || low + 1 >= high) {
      $("thresholdHint").textContent = "Use whole percentages with room for yellow in between.";
      return;
    }
    applyIndicator({red: low, green: high});
    showThresholds();
  };
  $("levelSource").onchange = event => {
    settings.source = event.target.value;
    localStorage.setItem("hm901rBattery", settings.source);
    showBattery();
  };
  $("resetIndicator").onclick = () => {
    applyIndicator(defaults);
    syncSettings();
  };
  pages.register("indicatorSettings", {open: syncSettings});
  pages.register("advancedStats", {
    open() {
      $("rawBattery").open = false;
      if (!pending) refresh();
      showBattery();
    }
  });

  let pending = null, previous;
  async function refresh(foreground = false) {
    const request = pending = api.request("battery");
    if (!session.gauge) $("meter").setAttribute("aria-busy", "true");
    $("meterRefresh").hidden = !foreground || !session.gauge;
    try {
      await request;
    } finally {
      if (pending === request) {
        pending = null;
        $("meterRefresh").hidden = true;
        $("meter").removeAttribute("aria-busy");
        showBattery();
      }
    }
  }
  power.onclick = () => {
    $("meter").showModal();
    $("meter").scrollTop = 0;
    const request = refresh(true);
    showBattery();
    return request;
  };
  function unit(value, suffix, digits = 0) {
    return value == null ? "—" : value.toFixed(digits) + suffix;
  }

  function showStats(g) {
    $("gaugeReadings").hidden = !g;
    $("statsStatus").textContent = g ? "" : pending ? "Reading battery…" : "Battery readings unavailable.";
    if (!g) return;
    for (const key of Object.keys(sources)) {
      $(key).textContent = unit(g[key], "%", 2);
      $(key).classList.toggle("preferred", key === settings.source);
    }
    $("capacity").textContent = g.remaining == null && g.full == null ? "—" :
      (g.remaining ?? "—") + " / " + (g.full ?? "—") + " mAh";
    $("design").textContent = g.design == null ? "—" : g.design + " mAh";
    $("fullCapNom").textContent = g.fullCapNom == null ? "—" : g.fullCapNom + " mAh";
    $("capacityDelta").textContent = unit(g.design && g.fullCapNom ? (g.fullCapNom / g.design - 1) * 100 : null, "%", 1);
    $("energy").textContent = unit(g.remaining != null && g.mV != null ? g.remaining * g.mV / 1e6 : null, " Wh", 2);
    $("avgAmps").textContent = unit(g.avgMA, " mA", 1);
    $("avgVolts").textContent = unit(g.avgMV, " mV");
    $("avgPower").textContent = unit(g.avgMV && g.avgMA != null ? Math.abs(g.avgMA) * g.avgMV / 1e6 : null, " W", 2);
    $("temperature").textContent = unit(g.temperature, " °C", 1);
    const registers = Object.entries(g.registers || {});
    $("rawBattery").hidden = !registers.length;
    const width = Math.max(0, ...registers.map(([name]) => name.length));
    $("registers").textContent = registers.map(([name, value]) => name.padEnd(width) + "  " + value).join("\n");
  }

  function showBattery() {
    syncCharging();
    const preferred = settings.source;
    const g = session.gauge;
    power.hidden = !session.connected;
    if (!session.connected) {
      $("meter").close();
      return;
    }
    const level = displayLevel();
    drawIndicators(level);
    const liveCharging = level != null && session.playback?.charging;
    const label = [liveCharging ? "Charging" : "Battery", g ? sources[preferred] : "Player",
      level == null ? "Unavailable" : level + "%"].join(" · ");
    power.classList.toggle("charging", liveCharging);
    power.title = label;
    power.setAttribute("aria-label", label);
    if (!$("meter").open && advanced.hidden) return;
    const battery = session.playback?.battery;
    if (!pending && level != null && previous && previous.sample === g?.sampleMs &&
        (previous.battery !== battery || previous.charging !== liveCharging)) refresh();
    previous = {battery, charging: liveCharging, sample: g?.sampleMs};
    if (!advanced.hidden) return showStats(g);
    // Keep the labels and time estimate paired with the displayed current.
    const charging = g ? g.mA > 0 : liveCharging;
    $("fallback").hidden = !!pending || !!g;
    $("batteryLevel").textContent = level == null ? "—" : level + "%";
    $("batteryBar").style.setProperty("--level", (level ?? 0) + "%");
    $("direction").textContent = charging ? "Charging" : g?.mA < -5 ? "Discharging" : "";
    $("amps").textContent = g ? (g.mA > 0 ? "+" : "") + g.mA.toFixed(1) + " mA" : "—";
    $("volts").textContent = g ? Math.round(g.mV) + " mV" : "—";
    $("health").textContent = unit(g?.health, "%", 1);
    $("cycles").textContent = unit(g?.cycles, "", 2);
    $("watts").textContent = unit(g?.watts, " W", 2);
    $("timeLabel").textContent = charging ? "Time to full" : "Time left";
    const seconds = charging ? g?.toFull : g?.toEmpty;
    const minutes = Math.round(seconds / 60);
    $("batteryTime").textContent = seconds == null ? "—" :
      minutes < 1 ? "< 1 min" : Math.floor(minutes / 60) + " h " + minutes % 60 + " min";
  }

  return showBattery;
}
