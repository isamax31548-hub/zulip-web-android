"use strict";

const NATIVE_APP = "zulipBridge";
const port = browser.runtime.connectNative(NATIVE_APP);

let configuredServerUrl = "";
let configuredFontSizePx = 16;

function normalizeBase(url) {
  return String(url || "").replace(/\/+$/, "");
}

function isServerUrl(url) {
  if (!configuredServerUrl || !url) return false;
  return String(url).startsWith(configuredServerUrl);
}

async function syncCookies(urlOverride) {
  const target = normalizeBase(urlOverride || configuredServerUrl);
  if (!target) return;
  try {
    const cookies = await browser.cookies.getAll({ url: target + "/" });
    const cookieHeader = cookies.map((c) => `${c.name}=${c.value}`).join("; ");
    let csrfCookie = "";
    for (const c of cookies) {
      if (c.name === "__Host-csrftoken" || c.name === "csrftoken") {
        csrfCookie = c.value || "";
        if (c.name === "__Host-csrftoken") break;
      }
    }
    port.postMessage({
      type: "cookies",
      serverUrl: target,
      cookieHeader,
      csrfCookie,
    });
  } catch (e) {
    // Ignore cookie read errors before runtime settles.
  }
}

async function broadcastFontSize(px) {
  try {
    const tabs = await browser.tabs.query({});
    for (const tab of tabs) {
      if (isServerUrl(tab.url) && tab.id != null) {
        await browser.tabs.sendMessage(tab.id, {
          type: "applyFontSize",
          fontSizePx: px,
        });
      }
    }
  } catch (e) {}
}

browser.cookies.onChanged.addListener((changeInfo) => {
  if (!configuredServerUrl) return;
  const domain = changeInfo && changeInfo.cookie && changeInfo.cookie.domain;
  if (!domain) {
    syncCookies(configuredServerUrl);
    return;
  }
  try {
    const serverHost = new URL(configuredServerUrl).hostname.toLowerCase();
    const cookieDomain = domain.replace(/^\./, "").toLowerCase();
    if (serverHost === cookieDomain || serverHost.endsWith("." + cookieDomain)) {
      syncCookies(configuredServerUrl);
    }
  } catch (e) {
    syncCookies(configuredServerUrl);
  }
});

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    try {
      if (!configuredServerUrl || !details.url || !details.url.startsWith(configuredServerUrl)) {
        return;
      }
      const fd = details.requestBody && details.requestBody.formData;
      if (!fd) return;

      if (details.method === "POST" && details.url.indexOf("/json/messages/flags") !== -1) {
        const op = fd.op && fd.op[0];
        const flag = fd.flag && fd.flag[0];
        const messages = fd.messages && fd.messages[0];
        if (op === "add" && flag === "read" && messages) {
          port.postMessage({
            type: "messagesRead",
            messages: String(messages),
          });
        }
      } else if (
        (details.method === "PATCH" || details.method === "POST") &&
        details.url.indexOf("/json/settings") !== -1
      ) {
        const rawPx = fd.web_font_size_px && fd.web_font_size_px[0];
        if (rawPx != null) {
          const px = parseInt(rawPx, 10);
          if (px >= 12 && px <= 24) {
            configuredFontSizePx = px;
            broadcastFontSize(px);
            port.postMessage({
              type: "webFontSizeChanged",
              fontSizePx: px,
            });
          }
        }
      }
    } catch (e) {
      // Ignore malformed request bodies.
    }
  },
  { urls: ["*://*/json/messages/flags*", "*://*/json/settings*"] },
  ["requestBody"],
);

browser.runtime.onMessage.addListener((msg, sender) => {
  const senderUrl = sender && sender.url;
  if (!isServerUrl(senderUrl) || !msg || typeof msg.type !== "string") {
    return undefined;
  }
  if (msg.type === "pageMeta") {
    port.postMessage({
      type: "pageMeta",
      url: String(msg.url || senderUrl),
      csrf: String(msg.csrf || ""),
      isChatUi: Boolean(msg.isChatUi),
    });
    syncCookies(configuredServerUrl);
    return Promise.resolve({ fontSizePx: configuredFontSizePx });
  }
  if (msg.type === "openSettings") {
    port.postMessage({ type: "openSettings" });
  }
  return undefined;
});

async function findServerTab() {
  const tabs = await browser.tabs.query({});
  for (const tab of tabs) {
    if (tab.active && isServerUrl(tab.url)) {
      return tab;
    }
  }
  for (const tab of tabs) {
    if (isServerUrl(tab.url)) {
      return tab;
    }
  }
  return tabs[0] || null;
}

port.onMessage.addListener(async (msg) => {
  if (!msg || typeof msg.type !== "string") return;
  if (msg.type === "setServerUrl" || msg.type === "init") {
    configuredServerUrl = normalizeBase(msg.serverUrl);
    if (typeof msg.fontSizePx === "number") {
      configuredFontSizePx = msg.fontSizePx;
    }
    await syncCookies(configuredServerUrl);
    await broadcastFontSize(configuredFontSizePx);
  } else if (msg.type === "setFontSize") {
    configuredFontSizePx = Number(msg.fontSizePx || 0);
    await broadcastFontSize(configuredFontSizePx);
  } else if (msg.type === "syncCookies") {
    await syncCookies(configuredServerUrl);
  } else if (msg.type === "navigateHash") {
    try {
      const tabs = await browser.tabs.query({});
      for (const tab of tabs) {
        if (isServerUrl(tab.url) && tab.id != null) {
          await browser.tabs.sendMessage(tab.id, {
            type: "navigateHash",
            hash: String(msg.hash || ""),
          });
        }
      }
    } catch (e) {}
  } else if (msg.type === "handleSpaBack") {
    let action = "fallback_browser_back";
    try {
      const tab = await findServerTab();
      if (tab && tab.id != null && isServerUrl(tab.url)) {
        const res = await browser.tabs.sendMessage(tab.id, {
          type: "handleSpaBack",
        });
        if (res && typeof res.action === "string") {
          action = res.action;
        }
      }
    } catch (e) {
      action = "fallback_browser_back";
    }
    port.postMessage({
      type: "spaBackResult",
      requestId: msg.requestId || "",
      action,
    });
  }
});
