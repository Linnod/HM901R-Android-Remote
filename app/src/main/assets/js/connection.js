import { $ } from "./ui.js";

export function createConnection(session, api, prompt) {
  const button = $("connect"), status = $("connectStatus");
  button.disabled = true;
  // Try once on launch. Only a confirmed connection enables repeated retries.
  let auto = "once", initialized = false, polling = false;

  function update(data) {
    if (data.manualDisconnect) auto = "off";
    else if (data.mode) auto = "retry";
  }

  function ready() {
    status.textContent = prompt;
    button.disabled = false;
  }

  async function connect() {
    // The WebView can go into the background while the first poll is in flight.
    if (document.hidden || session.connected || api.waiting || button.disabled) return;
    button.disabled = true;
    status.textContent = auto === "retry" ? "Reconnecting…" : "Connecting…";
    if (auto === "once") auto = "off";
    try {
      await api.act("connect", {mode:"bluetooth"});
    } finally {
      ready();
    }
  }
  button.onclick = connect;

  async function disconnect() {
    const reply = await api.act("disconnect");
    if (reply && !reply.mode) auto = "off";
  }

  async function check(foreground = false) {
    if (document.hidden || polling || api.waiting) return;
    const first = !initialized;
    if (first || session.connected) {
      polling = true;
      try {
        const reply = await api.request("poll", first || foreground ? {foreground:true} : {});
        if (first && (!reply || reply.error) && auto === "once") auto = "off";
      } finally {
        polling = false;
        if (first) {
          initialized = true;
          ready();
        }
      }
      if (!first && !foreground) return;
    }
    if (!session.connected && auto !== "off") await connect();
  }

  return {update, disconnect, check};
}
