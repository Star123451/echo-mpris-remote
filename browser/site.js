const status = document.querySelector("#status");
const button = document.querySelector("#site");

async function setup() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (!tab?.url) {
    status.textContent = "Open your Navidrome tab to set up artwork and seeking.";
    return;
  }
  const url = new URL(tab.url);
  if (url.protocol !== "https:" && url.protocol !== "http:") {
    status.textContent = "Open your Navidrome tab to set up artwork and seeking.";
    return;
  }
  // Chrome match patterns use protocol and hostname. The Navidrome script also
  // detects the site's player before it touches the Media Session.
  const origin = `${url.protocol}//${url.hostname}/*`;
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(origin));
  const id = "navidrome-" + Array.from(new Uint8Array(digest).slice(0, 12),
    byte => byte.toString(16).padStart(2, "0")).join("");
  const enabled = (await chrome.scripting.getRegisteredContentScripts({ ids: [id] })).length > 0;
  status.textContent = enabled ? `Enabled on ${url.hostname}` : `Enable artwork and seeking on ${url.hostname}.`;
  button.textContent = enabled ? "Disable on this site" : "Enable on this site";
  button.disabled = false;
  button.addEventListener("click", async () => {
    button.disabled = true;
    try {
      if (enabled) {
        await chrome.scripting.unregisterContentScripts({ ids: [id] });
        await chrome.permissions.remove({ origins: [origin] });
        status.textContent = "Disabled. Reload open Navidrome tabs to finish.";
        return;
      }
      if (!await chrome.permissions.request({ origins: [origin] })) {
        status.textContent = "Site access was declined.";
        button.disabled = false;
        return;
      }
      await chrome.scripting.registerContentScripts([{
        id,
        matches: [origin],
        js: ["navidrome.js"],
        runAt: "document_idle",
        world: "MAIN",
        persistAcrossSessions: true
      }]);
      await chrome.scripting.executeScript({ target: { tabId: tab.id }, files: ["navidrome.js"], world: "MAIN" });
      status.textContent = `Enabled on ${url.hostname}`;
    } catch (error) {
      status.textContent = error.message || "Could not update site access.";
      button.disabled = false;
    }
  });
}

setup().catch(() => { status.textContent = "Could not read this tab."; });
