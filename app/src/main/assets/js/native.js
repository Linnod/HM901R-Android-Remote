import { askAction, $ } from "./ui.js";

// The physical HOLD switch is independent of the buttons listed in Hold settings.
export function showHold(state) {
  // A late timer reply can carry sleepSeconds alone. Only a disconnect sends null.
  if (state === undefined) return;
  const locked = Boolean(state?.hold);
  $("holdState").textContent = state ? (locked ? "On" : "Off") : "";
  $("holdBadge").hidden = !locked;
}

function setupStartupOutput(fields) {
  const dialog = $("startupOutputDialog"), trigger = $("startupOutput"), options = $("startupOptions");
  const output = fields.elements.output;
  // Reuse the player's labels and LED indicators without its live switching handlers.
  for (const route of [1, 0, 2, 3]) {
    const option = $("output" + route).cloneNode(true);
    option.removeAttribute("id");
    option.value = route;
    options.append(option);
  }
  for (const option of options.children) {
    option.onclick = () => {
      output.value = option.value;
      fields.oninput();
      dialog.close();
    };
  }
  trigger.onclick = () => {
    dialog.showModal();
    options.querySelector('[aria-pressed="true"]').focus();
  };
  $("cancelStartupOutput").onclick = () => dialog.close();
  return () => {
    if (trigger.value === output.value) return;
    trigger.value = output.value;
    for (const option of options.children) {
      const selected = option.value === output.value;
      option.setAttribute("aria-pressed", String(selected));
      if (!selected) continue;
      const label = option.querySelector("strong").textContent;
      trigger.replaceChildren(option.querySelector("svg").cloneNode(true), label);
      trigger.setAttribute("aria-label", "Output at startup: " + label);
    }
  };
}

export function setupNative(session, api, settings) {
  let deadline = null, tick, deferred = false;
  const duration = [$("sleepMinutes"), $("sleepSecs")];
  const sleepFields = $("sleepFields");
  const sleepPage = $("sleepSettings");

  function sleepBusy(busy) {
    sleepFields.disabled = $("sleepActions").disabled = busy;
    if (!busy) sleepPage.removeAttribute("aria-busy");
  }

  function countdown() {
    clearTimeout(tick);
    const left = deadline == null ? null : Math.max(0, Math.ceil((deadline - Date.now()) / 1000));
    const clock = [Math.floor(left / 3600), Math.floor(left / 60) % 60, left % 60];
    $("sleepLeft").textContent = deferred ? "Shutdown pending" : left == null ? "—" : left === 0 ? "Off" :
      clock.map(n => String(n).padStart(2, "0")).join(":");
    $("sleepSet").textContent = left ? "Replace timer" : "Start timer";
    $("sleepBadge").hidden = (!left && !deferred) || $("sleepEntry").hidden;
    $("sleepBadge").textContent = left || deferred ? "Sleep · " + $("sleepLeft").textContent : "";
    $("sleepCancel").disabled = !deferred && left === 0;
    if (left) tick = setTimeout(() => {
      if (deadline != null && deadline <= Date.now()) {
        // Expiry can mean deferred shutdown. Keep Cancel available until confirmed.
        deferred = true;
        deadline = null;
        api.request("readSleep");
      }
      countdown();
    }, 1000);
  }

  async function sleep(seconds) {
    const version = session.version;
    sleepBusy(true);
    $("sleepStatus").textContent = "";
    if (seconds == null) sleepPage.setAttribute("aria-busy", "true");
    let reply = await (seconds == null ? api.act("readSleep") : api.act("setSleep", {seconds}));
    if (version !== session.version) return;
    if (seconds != null && !reply && session.connected) {
      // Delivery is uncertain. Only a read may follow a missing acknowledgement.
      sleepPage.setAttribute("aria-busy", "true");
      reply = await api.request("readSleep");
    }
    if (version !== session.version) return;
    sleepBusy(false);
    if (seconds && reply?.sleepSeconds === seconds) {
      for (const input of duration) input.defaultValue = input.value;
    }
    $("sleepStatus").textContent = reply?.error || (reply?.sleepSeconds == null ? "Timer not confirmed. Pull down to refresh."
      : seconds != null && reply.sleepSeconds !== seconds ? "Showing the timer reported by the player." : "");
  }
  $("sleepSet").onclick = () => {
    const m = $("sleepMinutes").valueAsNumber, s = $("sleepSecs").valueAsNumber;
    if (!Number.isInteger(m) || !Number.isInteger(s) || m < 0 || s < 0 || s > 59 ||
        m * 60 + s < 1 || m * 60 + s > 86400) {
      $("sleepStatus").textContent = "Choose 1 second to 24 hours.";
      return;
    }
    return sleep(m * 60 + s);
  };
  $("sleepCancel").onclick = () => sleep(0);
  settings.register("sleepSettings", {
    open() {
      $("sleepActions").hidden = false;
      if (sleepFields.disabled) return;
      for (const input of duration) input.value = input.defaultValue;
      $("sleepStatus").textContent = "";
      if (deadline == null) return sleep();
    },
    read: () => sleep(),
    busy: () => sleepFields.disabled,
    close() { $("sleepActions").hidden = true; }
  });
  $("sleepBadge").onclick = () => settings.open("sleepSettings");

  const actions = ["None", "Play / pause", "Stop", "Next", "Previous", "Volume up", "Volume down",
    "Toggle shuffle", "Cycle repeat", "Toggle gain", "Toggle charging", "Toggle input",
    "Cycle output", "Seek forward", "Seek backward"];
  for (const control of ["input", "output", "gain", "charge", "power", "volume"]) {
    const label = control === "volume" ? "Volume wheel" : control[0].toUpperCase() + control.slice(1);
    const hold = document.createElement("label");
    const box = document.createElement("input");
    box.name = control;
    box.type = "checkbox";
    hold.append(label, box);
    $("holdMapping").append(hold);
    if (control === "volume") continue;

    const heading = document.createElement("h3");
    heading.id = "mapping-" + control;
    heading.textContent = label;
    const group = document.createElement("div");
    group.className = "settingGroup";
    group.setAttribute("role", "group");
    group.setAttribute("aria-labelledby", heading.id);
    $("mapping").append(heading, group);
    for (const press of control === "power" ? ["short"] : ["short", "long"]) {
      const row = document.createElement("label");
      const select = document.createElement("select");
      select.name = control + "_" + press;
      actions.forEach((action, i) => select.add(new Option(action, i)));
      row.append(press === "short" ? "Short press" : "Long press", select);
      group.append(row);
    }
  }

  const save = $("settingsSave"), status = $("settingsStatus");
  const saveLabel = save.textContent;
  let progressTimer;
  function clearProgress() {
    clearTimeout(progressTimer);
    save.textContent = saveLabel;
  }

  function showPowerSaving(delay) {
    $("powerSavingSummary").textContent = delay == null ? "" :
      delay === 65535 ? "Off" : delay === 0 ? "Immediately" : delay + " s";
  }
  $("sort").addEventListener("click", async () => {
    if (!session.connected) return;
    const version = session.version;
    const result = await api.request("settings", {name:"PLAYBACK_SETTINGS"});
    if (session.version === version) showPowerSaving(result?.settings?.idle_delay_seconds);
  });

  for (const section of document.querySelectorAll("[data-settings]")) {
    const name = section.dataset.settings;
    const fields = section.querySelector("fieldset");
    const startup = name === "STARTUP_SETTINGS";
    const showOutput = startup && setupStartupOutput(fields);
    const idle = section.id === "powerSavingSettings" && $("idleEnabled");
    const inputs = Array.from(fields.querySelectorAll("input[name],select[name]"));
    let saved, generation = 0;
    function values() {
      const current = Object.fromEntries(inputs.map(input =>
        [input.name, input.type === "checkbox" ? input.checked : Number(input.value)]));
      if (startup && current.volume_mode === 0) current.volume = saved.volume;
      if (idle && !idle.checked) current.idle_delay_seconds = 65535;
      // Playback and Power saving edit different fields of the same device record.
      return name === "PLAYBACK_SETTINGS" ? {...saved, ...current} : current;
    }
    function restore() {
      if (idle) idle.checked = saved.idle_delay_seconds !== 65535;
      for (const input of inputs) {
        if (input.type === "checkbox") input.checked = saved[input.name];
        else if (input.name === "idle_delay_seconds" && !idle.checked) input.value = 10;
        else input.value = saved[input.name];
      }
      preview();
    }
    function preview() {
      const current = values();
      if (idle) fields.elements.idle_delay_seconds.disabled = !idle.checked;
      if (name === "LED_SETTINGS") {
        fields.elements.duration_s.disabled = ![current.gain_mode, current.output_mode, current.usb_mode].includes(1);
      }
      if (startup) {
        $("fixedLevel").hidden = fields.elements.volume.disabled = current.volume_mode === 0;
        fields.elements.auto_resume.disabled = current.restore_mode === 0;
        showOutput();
      }
      save.disabled = !saved || !inputs.every(input => input.disabled || input.validity.valid) ||
        inputs.every(input => current[input.name] === saved[input.name]);
    }
    async function load(write = false) {
      if (write && save.disabled) return;
      const version = session.version, request = ++generation;
      const params = write ? {name, values: values()} : {name};
      fields.disabled = save.disabled = true;
      status.textContent = "";
      if (write) {
        settings.lock(true);
        progressTimer = setTimeout(() => { save.textContent = "Saving…"; }, 350);
      } else section.setAttribute("aria-busy", "true");
      const result = await api.request(write ? "saveSettings" : "settings", params);
      if (session.version !== version || generation !== request) return;
      if (write) {
        clearProgress();
        settings.lock(false);
      } else section.removeAttribute("aria-busy");
      saved = result?.settings;
      if (name === "PLAYBACK_SETTINGS") showPowerSaving(saved?.idle_delay_seconds);
      if (!saved) {
        status.textContent = result?.error || "No confirmation. Pull down to refresh.";
        return;
      }
      if (write && !result.error) {
        settings.done();
        return;
      }
      fields.disabled = false;
      restore();
      status.textContent = result.error || "";
    }
    fields.oninput = () => { status.textContent = ""; preview(); };
    settings.register(section.id, {
      open: load,
      read: load,
      dirty: () => !!saved && (!save.disabled || inputs.some(input => !input.disabled && !input.validity.valid)),
      save: () => startup
        ? askAction("Save startup settings?", "Check volume, gain, output and automatic playback first.",
            "Save to player", () => load(true))
        : load(true),
      close() {
        generation++;
        section.removeAttribute("aria-busy");
        clearProgress();
        if (startup) $("startupOutputDialog").close();
        if (saved) restore();
        status.textContent = "";
      }
    });
  }

  return (data, changed) => {
    showHold(data.state);
    $("sleepEntry").hidden = !session.connected;
    if (changed) {
      sleepBusy(false);
      $("sleepStatus").textContent = "";
      if (!session.connected) {
        deadline = null;
        deferred = false;
      }
    }
    if (data.sleepSeconds != null) {
      deferred = data.sleepSeconds === 0xffffffff;
      deadline = deferred ? null : Date.now() + data.sleepSeconds * 1000;
    }
    if (changed || data.sleepSeconds != null) countdown();
  };
}
