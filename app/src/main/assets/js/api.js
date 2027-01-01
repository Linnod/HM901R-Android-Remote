import { $, notify } from "./ui.js";

export function createApi(session, {accept, onBusy}) {
  let waiting = false;
  let chain = Promise.resolve();
  // Only one request is dispatched at a time. A reply to a destroyed page
  // must never settle a command from a replacement WebView.
  const page = crypto.randomUUID();
  let serial = 0, pending;
  const status = $("commandStatus");
  status.oncancel = event => event.preventDefault();

  function render(data) {
    try {
      accept(data);
    } catch {
      // An acknowledged command must stay acknowledged even if rendering fails.
      notify("Remote could not update the screen. Reopen Remote to check the player.");
    }
  }

  window.remoteReply = (id, data) => {
    if (!pending || pending.id !== id) return;
    pending.resolve(data);
    pending = null;
  };
  window.remoteEvent = data => {
    if (data.version < session.version) return;
    // Rejected volume-key commands can carry an error with no new state.
    if (data.version === session.version && data.sample <= session.sample && !data.error && !data.warning) return;
    render(data);
  };

  // Page reads yield to user actions between requests. Never resend an uncertain action.
  function request(action, args = {}, active) {
    const body = JSON.stringify({action, version: session.version, ...args});
    const run = async () => {
      if (active && !active()) return null;
      // Drop a queued background poll if a user command is waiting behind it.
      if (["poll", "stats"].includes(action) && waiting && !args.foreground) return null;
      if (action === "current" && args.revision !== session.playback?.revision) return null;
      const data = await new Promise(resolve => {
        const id = page + "-" + ++serial;
        pending = {id, resolve};
        Android.post(id, body);
      });
      // A page is consumed by its list. Only redraw the rest of the UI if
      // events arrived or GET_QUEUE discovered a different order or cursor.
      const listRead = action === "catalogRows" || action === "queueView" || action === "batteryHistoryPage";
      if (!listRead || data.error || data.warning || data.version !== session.version ||
          data.sample !== session.sample || data.order?.id !== session.order?.id ||
          data.order?.index !== session.order?.index) render(data);
      return data;
    };
    chain = chain.then(run).catch(() => {
      pending = null;
      notify("The command could not be completed. Check the player before trying again.");
      return null;
    });
    return chain;
  }

  async function act(action, args) {
    if (waiting) {
      notify("Waiting for the previous command.");
      return;
    }
    waiting = true;
    notify("");
    let timer;
    // These actions already show progress in their own controls.
    if (!["connect", "readSleep", "diagnostics"].includes(action)) {
      timer = setTimeout(() => {
        const count = args?.ids?.length;
        $("commandText").textContent = action === "catalogPlay" && count
          ? "Sending queue · " + count.toLocaleString("en-US") + (count === 1 ? " track" : " tracks")
          : "Waiting for player…";
        onBusy();
        status.showModal();
      }, 1000);
    }
    try {
      return await request(action, args);
    } finally {
      waiting = false;
      clearTimeout(timer);
      if (status.open) status.close();
    }
  }

  return { request, act, get waiting() { return waiting; } };
}
