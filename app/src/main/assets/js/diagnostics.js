import { $, clock, fileSize } from "./ui.js";

const hex = n => n.toString(16).toUpperCase().padStart(8, "0");

function firmwareVersion(number) {
  if (number === 1 || number === 2) return number + ".0";
  if (number >= 201 && number <= 9999) return Math.floor(number / 100) + "." + (number % 100);
  return String(number).padStart(4, "0");
}

export function firmwareLabel(version, crc) {
  return `Native ${firmwareVersion(version)} (${hex(crc)})`;
}

export function setupDiagnostics(session, api) {
  const panel = $("device");
  let stackTotal, timer, generation = 0;

  function update(data, changed) {
    if (changed) panel.close();
    $("deviceCrc").textContent = data.device ? "(" + hex(data.device.firmware_crc) + ")" : "";
    if (!data.device) return;
    const {device_id, api_version, firmware_version, firmware_crc, requests, retried, frames, latency} = data.device;
    $("deviceId").textContent = "0x" + hex(device_id);
    $("firmware").textContent = firmwareLabel(firmware_version, firmware_crc);
    $("apiVersion").textContent = api_version;
    $("libraryVersion").textContent = data.info?.library_version ? "0x" + hex(data.info.library_version) : "—";
    $("latency").textContent = latency + " ms";
    $("reconnects").textContent = data.reconnects;
    $("retries").textContent = retried + " / " + requests;
    $("frames").textContent = [frames.tx, frames.rx, frames.crc_errors || 0].join(" / ");
  }

  function storage(media) {
    $("storage").hidden = !media;
    $("filesystem").textContent = !media ? (session.playback?.card === 2 ? "Unreadable" : "Absent")
      : media.filesystem === 1 ? "FAT32" : "exFAT";
    if (!media) return;
    const {capacity, free_space: free} = media;
    const percent = capacity && free != null ? (capacity - free) * 100 / capacity : null;
    $("spaceTotal").textContent = fileSize(capacity) + " total";
    $("spacePercent").textContent = percent == null ? "SD card" : percent.toFixed(1) + "% used";
    if (percent == null) $("spaceBar").removeAttribute("value");
    else $("spaceBar").value = percent;
    $("spaceUsed").textContent = free == null ? "" : fileSize(capacity - free) + " used";
    $("spaceFree").textContent = free == null ? "Free space unknown" : fileSize(free) + " free";
  }

  async function stats(id) {
    if (!panel.open || id !== generation) return;
    const reply = !api.waiting && !document.hidden && await api.request("stats");
    if (!panel.open || id !== generation) return;
    const s = reply?.stats;
    if (reply !== false) $("deviceError").textContent = s ? "" : reply?.error || "Live statistics unavailable. Retrying…";
    if (s) {
      $("cpuClock").textContent = s.cpu_mhz + " MHz · " + s.cpu_load + "%";
      const source = s.bb_source ? 480 : s.apll_mhz;
      const mhz = source && s.bb_divider ? source / s.bb_divider + " MHz" : "—";
      $("bbClock").textContent = mhz + " · " + (s.bb_load === 255 ? "—" : s.bb_load + "%");
      $("uptime").textContent = clock(Math.floor(s.uptime_ms / 1000));
      $("stack").textContent = [s.stack_used, s.stack_peak, stackTotal].map(fileSize).join(" / ");
      $("apll").textContent = (s.apll_mhz ? s.apll_mhz + " MHz" : "Off") + " / " + (s.bb_source ? "480 MHz" : "APLL");
      $("bb").textContent = s.bb_divider + " / " + s.bb_bus_divider;
      $("dividers").textContent = s.system_divider + " / " + s.peripheral_divider;
      $("profile").textContent = (s.clock_profile === 254 ? "Custom" : s.clock_profile) + " / " + s.pll_result;
    }
    timer = setTimeout(() => stats(id), 1000);
  }
  panel.onclose = () => {
    if (panel.open) return;
    clearTimeout(timer);
    panel.removeAttribute("aria-busy");
  };
  $("source").onclick = async () => {
    const id = ++generation;
    clearTimeout(timer);
    $("sorting").close();
    panel.setAttribute("aria-busy", "true");
    $("deviceError").textContent = "";
    $("journalStatus").textContent = "";
    $("storage").hidden = true;
    for (const item of panel.querySelectorAll("dd")) {
      if (["cpuClock", "bbClock", "uptime", "appRam", "stack", "internal", "filesystem", "initialCpu", "apll", "bb", "dividers", "profile"].includes(item.id))
        item.textContent = "—";
    }
    panel.showModal();
    panel.scrollTop = 0;
    try {
      await loadDevice(id);
    } finally {
      if (id === generation) panel.removeAttribute("aria-busy");
    }
  };

  async function loadDevice(id) {
    const result = await api.request("system");
    if (!panel.open || id !== generation) return;
    if (!result?.system) {
      $("deviceError").textContent = result?.error || "Device info unavailable. Reopen this window to retry.";
      return;
    }
    const s = result.system;
    stackTotal = s.stack_total;
    $("initialCpu").textContent = s.initial_cpu_mhz + " MHz";
    $("appRam").textContent = fileSize(s.app_ram_used) + " / " + fileSize(s.app_ram_total);
    $("internal").textContent = fileSize(s.storage_free) + " / " + fileSize(s.storage_capacity);
    storage(result.media);
    await stats(id);
  }

  $("journalExport").onclick = async () => {
    const source = Number($("journalSource").value);
    $("journalSource").disabled = $("journalExport").disabled = true;
    const status = $("journalStatus");
    status.textContent = "";
    try {
      const result = await api.act("diagnostics", {source});
      if (!result?.report) {
        status.textContent = result?.error || (result ? "No records." : "Report unavailable.");
        return;
      }
      const name = "HM901R-" + ["current", "previous", "crash"][source] + ".bin";
      Android.save(name, result.report);
      status.textContent = atob(result.report).length + " bytes · " + name;
    } finally {
      $("journalSource").disabled = $("journalExport").disabled = false;
    }
  };
  return {update};
}
