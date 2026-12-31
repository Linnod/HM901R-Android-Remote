import { $ } from "./ui.js";

export function setupDacMode(session, api, settings) {
  const buttons = [...$("dacSettings").querySelectorAll("button")];
  const status = $("dacStatus");
  let confirmed, pending;

  function render() {
    $("dacSummary").textContent = ["OS", "1× SRC", "NOS"][confirmed] ?? "—";
    buttons.forEach((button, mode) => {
      button.disabled = !!pending || confirmed == null;
      button.setAttribute("aria-pressed", String(mode === confirmed));
    });
  }

  async function change(mode) {
    const version = session.version;
    const token = pending = {};
    status.textContent = mode == null ? "Reading…" : "Saving…";
    render();
    const reply = mode == null ? await api.request("readDacMode") : await api.act("setDacMode", {mode});
    if (pending !== token || version !== session.version) return;
    pending = null;
    status.textContent = reply?.error || (!reply || confirmed == null || (mode != null && confirmed !== mode)
      ? "Could not confirm DAC mode. Reopen this setting to check." : "");
    render();
  }

  buttons.forEach((button, mode) => {
    button.onclick = () => {
      if (!button.disabled && mode !== confirmed && !api.waiting) return change(mode);
    };
  });
  settings.register("dacSettings", {
    open: () => change(),
    close() { pending = null; status.textContent = ""; }
  });
  return data => {
    confirmed = session.connected && [0, 1, 2].includes(data.dacMode) ? data.dacMode : null;
    render();
  };
}
