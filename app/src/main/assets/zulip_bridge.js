"use strict";

(function () {
  const cfg = window.__zulipBridgeInitConfig || {};
  if (window.__zulipChromiumBridgeInstalled) {
    if (typeof cfg.fontSizePx === "number" && window.__zulipApplyFontSize) {
      window.__zulipApplyFontSize(cfg.fontSizePx);
    }
    if (typeof cfg.appInBackground === "boolean" && window.__zulipSetAppBackground) {
      window.__zulipSetAppBackground(cfg.appInBackground);
    }
    if (window.__zulipReportMeta) {
      window.__zulipReportMeta();
    }
    return;
  }
  window.__zulipChromiumBridgeInstalled = true;

  const OVERLAY_CATEGORIES = new Set([
    "streams",
    "channels",
    "drafts",
    "groups",
    "settings",
    "organization",
    "invite",
    "keyboard-shortcuts",
    "message-formatting",
    "search-operators",
    "about-zulip",
    "scheduled",
    "reminders",
    "user",
  ]);

  let configuredServerUrl = String(cfg.serverUrl || "").replace(/\/+$/, "");
  let targetFontSizePx = typeof cfg.fontSizePx === "number" ? cfg.fontSizePx : 16;
  let appInBackground = Boolean(cfg.appInBackground);
  let applyingFont = false;
  const mainViewStack = [];

  function isBackgroundHidden() {
    return Boolean(appInBackground || document.hidden || document.visibilityState === "hidden");
  }

  function isZulipNotificationAudio(el) {
    if (!el) return false;
    try {
      if (el.id === "user-notification-sound-audio") return true;
      if (typeof el.className === "string" && el.className.indexOf("notification-sound") !== -1) {
        return true;
      }
      const src = String(el.currentSrc || el.src || "");
      if (src.indexOf("notification_sounds") !== -1) return true;
      if (typeof el.querySelector === "function" && el.querySelector('source[src*="notification_sounds"]')) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function pauseAllMediaElements() {
    try {
      const media = document.querySelectorAll("audio, video");
      for (let i = 0; i < media.length; i += 1) {
        try {
          media[i].pause();
        } catch (e) {}
      }
    } catch (e) {}
  }

  function installNotificationAndAudioGuards() {
    try {
      if (
        typeof HTMLMediaElement !== "undefined" &&
        HTMLMediaElement.prototype &&
        typeof HTMLMediaElement.prototype.play === "function" &&
        !HTMLMediaElement.prototype.play.__zulipHooked
      ) {
        const origPlay = HTMLMediaElement.prototype.play;
        const wrappedPlay = function () {
          if (isZulipNotificationAudio(this) || isBackgroundHidden()) {
            try {
              this.pause();
            } catch (e) {}
            return Promise.resolve();
          }
          return origPlay.apply(this, arguments);
        };
        wrappedPlay.__zulipHooked = true;
        HTMLMediaElement.prototype.play = wrappedPlay;
      }
    } catch (e) {}

    try {
      if (
        typeof navigator !== "undefined" &&
        typeof navigator.vibrate === "function" &&
        !navigator.vibrate.__zulipHooked
      ) {
        const origVibrate = navigator.vibrate.bind(navigator);
        const wrappedVibrate = function () {
          if (isBackgroundHidden()) {
            return false;
          }
          return origVibrate.apply(navigator, arguments);
        };
        wrappedVibrate.__zulipHooked = true;
        navigator.vibrate = wrappedVibrate;
      }
    } catch (e) {}

    try {
      function ZulipDisabledNotification() {}
      ZulipDisabledNotification.permission = "denied";
      ZulipDisabledNotification.requestPermission = function (callback) {
        if (typeof callback === "function") {
          try {
            callback("denied");
          } catch (e) {}
        }
        return Promise.resolve("denied");
      };
      ZulipDisabledNotification.prototype.close = function () {};
      Object.defineProperty(window, "Notification", {
        configurable: true,
        writable: true,
        value: ZulipDisabledNotification,
      });
    } catch (e) {}

    try {
      document.addEventListener("visibilitychange", () => {
        if (isBackgroundHidden()) {
          pauseAllMediaElements();
        }
      });
    } catch (e) {}
  }

  function nativeBridge() {
    return window.ZulipNative || null;
  }

  function getHashCategory(hash) {
    return String(hash || "")
      .replace(/^#/, "")
      .split("/")[0]
      .toLowerCase();
  }

  function isOverlayHash(hash) {
    return OVERLAY_CATEGORIES.has(getHashCategory(hash));
  }

  function normalizeMainHash(hash) {
    const h = String(hash || "");
    return h === "#" ? "" : h;
  }

  function recordCurrentHash() {
    const hash = window.location.hash;
    if (isOverlayHash(hash)) return;
    const norm = normalizeMainHash(hash);
    if (mainViewStack.length === 0 || mainViewStack[mainViewStack.length - 1] !== norm) {
      mainViewStack.push(norm);
      if (mainViewStack.length > 50) {
        mainViewStack.shift();
      }
    }
  }

  function isChatUi() {
    return Boolean(
      document.querySelector(
        "#gear-menu, #personal-menu, #navbar-middle, #message_feed_container, .app-main, .header-main",
      ),
    );
  }

  function isVisible(el) {
    if (!el) return false;
    const style = window.getComputedStyle(el);
    if (style.display === "none" || style.visibility === "hidden") return false;
    return el.offsetWidth > 0 || el.offsetHeight > 0 || el.getClientRects().length > 0;
  }

  function applyFontSize(px) {
    targetFontSizePx = Number(px || 0);
    const root = document.documentElement;
    if (!root) return;

    applyingFont = true;
    try {
      if (targetFontSizePx === 0) {
        root.style.removeProperty("--base-font-size-px");
        root.style.removeProperty("--markdown-interelement-space-px");
        root.style.removeProperty("--markdown-interelement-doubled-space-px");
        return;
      }
      if (targetFontSizePx < 12 || targetFontSizePx > 24) return;
      const currentPx = root.style.getPropertyValue("--base-font-size-px").trim();
      const expectedPx = `${targetFontSizePx}px`;
      const rawLineHeight = window.getComputedStyle(root).getPropertyValue("--base-line-height-unitless").trim();
      const lineHeightUnitless = parseFloat(rawLineHeight) || 1.4;
      const spacePx = lineHeightUnitless * targetFontSizePx * 0.3;
      root.style.setProperty("--base-font-size-px", expectedPx);
      root.style.setProperty("--markdown-interelement-space-px", `${spacePx}px`);
      root.style.setProperty("--markdown-interelement-doubled-space-px", `${spacePx * 2}px`);
      if (currentPx !== expectedPx) {
        window.dispatchEvent(new Event("resize"));
      }
    } finally {
      applyingFont = false;
    }
  }

  function reportMeta() {
    try {
      const chatUi = isChatUi();
      const csrfEl = document.querySelector('input[name="csrfmiddlewaretoken"]');
      const csrf = csrfEl ? (csrfEl.value || "") : "";
      const bridge = nativeBridge();
      if (bridge && typeof bridge.onPageMeta === "function") {
        bridge.onPageMeta(String(window.location.href || ""), String(csrf), Boolean(chatUi));
      }
    } catch (e) {}
  }

  function injectMenuEntry() {
    try {
      const menus = document.querySelectorAll(
        "#gear-menu-dropdown .popover-menu-list, #personal-menu-dropdown .popover-menu-list",
      );
      menus.forEach((list) => {
        if (list.querySelector(".zulip-android-notif-item")) return;
        const li = document.createElement("li");
        li.className = "link-item popover-menu-list-item zulip-android-notif-item";
        li.setAttribute("role", "menuitem");
        const a = document.createElement("a");
        a.className = "popover-menu-link";
        a.href = "#";
        a.textContent = "Фоновые уведомления (Android)";
        a.addEventListener("click", (ev) => {
          ev.preventDefault();
          ev.stopPropagation();
          const bridge = nativeBridge();
          if (bridge && typeof bridge.openSettings === "function") {
            bridge.openSettings();
          }
        });
        li.appendChild(a);
        list.appendChild(li);
      });
    } catch (e) {}
  }

  function inspectEventsResponseText(responseText) {
    try {
      if (!responseText || responseText.indexOf("events") === -1) return;
      const data = JSON.parse(responseText);
      const events = data && Array.isArray(data.events) ? data.events : null;
      if (!events || events.length === 0) return;

      const dismissIds = [];
      let readAll = false;
      for (let i = 0; i < events.length; i += 1) {
        const ev = events[i];
        if (!ev || typeof ev !== "object") continue;
        if (ev.type === "update_message_flags" && ev.op === "add" && ev.flag === "read") {
          if (ev.all === true) {
            readAll = true;
          } else if (Array.isArray(ev.messages)) {
            for (let j = 0; j < ev.messages.length; j += 1) {
              const id = Number(ev.messages[j]);
              if (id > 0) dismissIds.push(id);
            }
          }
        } else if (ev.type === "delete_message") {
          if (Array.isArray(ev.message_ids)) {
            for (let j = 0; j < ev.message_ids.length; j += 1) {
              const id = Number(ev.message_ids[j]);
              if (id > 0) dismissIds.push(id);
            }
          }
          const singleId = Number(ev.message_id);
          if (singleId > 0) dismissIds.push(singleId);
        }
      }

      const bridge = nativeBridge();
      if (!bridge) return;
      if (readAll && typeof bridge.onAllMessagesRead === "function") {
        bridge.onAllMessagesRead();
      } else if (dismissIds.length > 0 && typeof bridge.onMessagesRead === "function") {
        bridge.onMessagesRead(JSON.stringify(dismissIds));
      }
    } catch (e) {}
  }

  function inspectApiPayload(method, url, body) {
    try {
      const m = String(method || "GET").toUpperCase();
      const u = String(url || "");
      if (u.indexOf("/json/messages/flags") === -1 && u.indexOf("/json/settings") === -1) {
        return;
      }

      let params = null;
      if (typeof body === "string") {
        params = new URLSearchParams(body);
      } else if (body instanceof URLSearchParams) {
        params = body;
      } else if (typeof FormData !== "undefined" && body instanceof FormData) {
        params = body;
      }
      if (!params) return;

      if (m === "POST" && u.indexOf("/json/messages/flags") !== -1) {
        const op = params.get("op");
        const flag = params.get("flag");
        if (op === "add" && flag === "read") {
          const bridge = nativeBridge();
          const messages = params.get("messages");
          if (messages) {
            if (bridge && typeof bridge.onMessagesRead === "function") {
              bridge.onMessagesRead(String(messages));
            }
          }
        }
      } else if ((m === "PATCH" || m === "POST") && u.indexOf("/json/settings") !== -1) {
        const rawPx = params.get("web_font_size_px");
        if (rawPx != null) {
          const px = parseInt(String(rawPx), 10);
          if (px >= 12 && px <= 24) {
            applyFontSize(px);
            const bridge = nativeBridge();
            if (bridge && typeof bridge.onWebFontSizeChanged === "function") {
              bridge.onWebFontSizeChanged(px);
            }
          }
        }
      }
    } catch (e) {}
  }

  function installNetworkHooks() {
    try {
      if (typeof window.fetch === "function" && !window.fetch.__zulipHooked) {
        const origFetch = window.fetch.bind(window);
        const wrappedFetch = function (input, init) {
          let url = "";
          let method = "GET";
          try {
            url = typeof input === "string" ? input : (input && input.url) || "";
            method = (init && init.method) || (input && input.method) || "GET";
            if (init && init.body) {
              inspectApiPayload(method, url, init.body);
            }
          } catch (e) {}
          const promise = origFetch(input, init);
          if (url && promise && typeof promise.then === "function") {
            if (url.indexOf("/json/events") !== -1) {
              promise.then((resp) => {
                try {
                  if (resp && resp.ok && typeof resp.clone === "function") {
                    resp.clone().text().then(inspectEventsResponseText).catch(() => {});
                  }
                } catch (e) {}
              }).catch(() => {});
            } else if (
              String(method).toUpperCase() === "POST" &&
              url.indexOf("/json/messages/flags/narrow") !== -1
            ) {
              promise.then((resp) => {
                try {
                  if (resp && resp.ok) {
                    const bridge = nativeBridge();
                    if (bridge && typeof bridge.onNarrowMessagesRead === "function") {
                      bridge.onNarrowMessagesRead();
                    }
                  }
                } catch (e) {}
              }).catch(() => {});
            }
          }
          return promise;
        };
        wrappedFetch.__zulipHooked = true;
        window.fetch = wrappedFetch;
      }

      if (typeof XMLHttpRequest !== "undefined" && !XMLHttpRequest.prototype.__zulipHooked) {
        const origOpen = XMLHttpRequest.prototype.open;
        const origSend = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function (method, url) {
          this.__zulipMethod = method;
          this.__zulipUrl = url;
          return origOpen.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function (body) {
          const reqUrl = String(this.__zulipUrl || "");
          if (body != null && reqUrl) {
            inspectApiPayload(this.__zulipMethod, reqUrl, body);
          }
          if (reqUrl.indexOf("/json/events") !== -1 && !this.__zulipEventsListenerAttached) {
            this.__zulipEventsListenerAttached = true;
            this.addEventListener("load", () => {
              try {
                if (this.status >= 200 && this.status < 300 && typeof this.responseText === "string") {
                  inspectEventsResponseText(this.responseText);
                }
              } catch (e) {}
            });
          } else if (
            reqUrl.indexOf("/json/messages/flags/narrow") !== -1 &&
            !this.__zulipNarrowFlagsListenerAttached
          ) {
            this.__zulipNarrowFlagsListenerAttached = true;
            this.addEventListener("load", () => {
              try {
                if (this.status >= 200 && this.status < 300) {
                  const bridge = nativeBridge();
                  if (bridge && typeof bridge.onNarrowMessagesRead === "function") {
                    bridge.onNarrowMessagesRead();
                  }
                }
              } catch (e) {}
            });
          }
          return origSend.apply(this, arguments);
        };
        XMLHttpRequest.prototype.__zulipHooked = true;
      }
    } catch (e) {}
  }

  function handleSpaBack() {
    if (!isChatUi()) {
      return "fallback_browser_back";
    }

    // 1. Close transient modals, popovers, lightboxes, or native dialogs.
    const transient = document.querySelector(
      ".micromodal.modal--open, .modal.in, .modal.show, #lightbox_overlay.show, .popover.show, dialog[open]",
    );
    if (isVisible(transient)) {
      document.dispatchEvent(
        new KeyboardEvent("keydown", {
          key: "Escape",
          keyCode: 27,
          which: 27,
          bubbles: true,
        }),
      );
      return "handled";
    }

    // 2. Close active full-screen overlay (or step back from its mobile right sub-panel first).
    const openOverlay = document.querySelector(".overlay.show");
    if (isVisible(openOverlay) || isOverlayHash(window.location.hash)) {
      const settingsChevron = document.querySelector(
        "#settings_overlay_container .settings-header.mobile.slide-left .fa-chevron-left",
      );
      if (isVisible(settingsChevron)) {
        settingsChevron.click();
        return "handled";
      }
      if (openOverlay && openOverlay.querySelector(".right.show")) {
        const subChevron = openOverlay.querySelector(".fa-chevron-left");
        if (isVisible(subChevron)) {
          subChevron.click();
          return "handled";
        }
      }
      const exitBtn =
        document.querySelector(".overlay.show .exit") ||
        document.querySelector(".overlay.show .exit-sign");
      if (isVisible(exitBtn)) {
        exitBtn.click();
      } else {
        document.dispatchEvent(
          new KeyboardEvent("keydown", {
            key: "Escape",
            keyCode: 27,
            which: 27,
            bubbles: true,
          }),
        );
      }
      return "handled";
    }

    // 3. Close mobile drawers / open compose box / focused search.
    const rightSidebar = document.querySelector(".app-main .column-right.expanded");
    if (isVisible(rightSidebar)) {
      const toggle = document.querySelector("#userlist-toggle-button");
      if (toggle) {
        toggle.click();
        return "handled";
      }
    }

    const leftSidebar = document.querySelector(".app-main .column-left.expanded");
    if (isVisible(leftSidebar)) {
      const toggle =
        document.querySelector("#streamlist-toggle .left-sidebar-toggle-button") ||
        document.querySelector(".left-sidebar-toggle-button");
      if (toggle) {
        toggle.click();
        return "handled";
      }
    }

    const composeClose = document.querySelector("#compose_close");
    const composeBox = document.querySelector("#compose-textarea");
    if (isVisible(composeClose) && isVisible(composeBox)) {
      composeClose.click();
      return "handled";
    }

    const searchExit = document.querySelector("#search_exit");
    if (document.activeElement && document.activeElement.id === "search_query" && isVisible(searchExit)) {
      searchExit.click();
      return "handled";
    }

    // 4. Navigate back exclusively across non-overlay main views (never back into closed #settings).
    const currentNorm = normalizeMainHash(window.location.hash);
    while (mainViewStack.length > 0 && mainViewStack[mainViewStack.length - 1] === currentNorm) {
      mainViewStack.pop();
    }

    if (mainViewStack.length > 0) {
      const targetHash = mainViewStack[mainViewStack.length - 1];
      if (!targetHash) {
        const brand = document.querySelector("a.brand");
        if (brand) {
          brand.click();
        } else {
          window.location.hash = "";
        }
      } else {
        window.location.hash = targetHash;
      }
      return "handled";
    }

    if (getHashCategory(window.location.hash) === "narrow") {
      const brand = document.querySelector("a.brand");
      if (brand) {
        brand.click();
      } else {
        window.location.hash = "";
      }
      return "handled";
    }

    return "exit_app";
  }

  function isPopoverCandidate(node) {
    if (!node || node.nodeType !== 1) return false;
    if (node.hasAttribute && node.hasAttribute("data-tippy-root")) return true;
    const id = node.id || "";
    if (id === "gear-menu-dropdown" || id === "personal-menu-dropdown") return true;
    if (node.classList && node.classList.contains("popover")) return true;
    return false;
  }

  function setupLinkAndPopupHandlers() {
    document.addEventListener(
      "click",
      (ev) => {
        const target = ev.target;
        if (!target || !target.closest) return;

        if (target.closest("#gear-menu, #personal-menu")) {
          requestAnimationFrame(injectMenuEntry);
          setTimeout(injectMenuEntry, 60);
          return;
        }

        if (!isChatUi()) return;

        const a = target.closest("a[href]");
        if (!a) return;
        const rawHref = a.getAttribute("href") || "";
        if (!rawHref || rawHref.startsWith("#") || rawHref.startsWith("javascript:")) return;

        let resolved;
        try {
          resolved = new URL(rawHref, window.location.href);
        } catch (e) {
          return;
        }

        const isDownload = a.hasAttribute("download");
        const isDifferentHost = resolved.host.toLowerCase() !== window.location.host.toLowerCase();
        const isNonHttp = resolved.protocol !== "http:" && resolved.protocol !== "https:";

        if (isDownload || isDifferentHost || isNonHttp) {
          const bridge = nativeBridge();
          if (bridge && typeof bridge.onLinkClicked === "function") {
            ev.preventDefault();
            ev.stopPropagation();
            bridge.onLinkClicked(resolved.href, Boolean(isDownload));
          }
        }
      },
      true,
    );

    const origOpen = window.open;
    window.open = function (url) {
      if (isChatUi() && url) {
        try {
          const resolved = new URL(String(url), window.location.href).href;
          const bridge = nativeBridge();
          if (bridge && typeof bridge.onWindowOpen === "function") {
            bridge.onWindowOpen(resolved);
            return null;
          }
        } catch (e) {}
      }
      return origOpen ? origOpen.apply(window, arguments) : null;
    };
  }

  function setupDomHooks() {
    applyFontSize(targetFontSizePx);
    reportMeta();
    injectMenuEntry();
    setTimeout(reportMeta, 1500);

    if (document.documentElement) {
      const rootStyleObserver = new MutationObserver(() => {
        if (applyingFont || targetFontSizePx < 12 || targetFontSizePx > 24) return;
        const current = document.documentElement.style.getPropertyValue("--base-font-size-px").trim();
        if (current !== `${targetFontSizePx}px`) {
          applyFontSize(targetFontSizePx);
        }
      });
      rootStyleObserver.observe(document.documentElement, {
        attributes: true,
        attributeFilter: ["style"],
      });
    }

    if (document.body) {
      const bodyObserver = new MutationObserver((mutations) => {
        for (let i = 0; i < mutations.length; i += 1) {
          const added = mutations[i].addedNodes;
          for (let j = 0; j < added.length; j += 1) {
            if (isPopoverCandidate(added[j])) {
              injectMenuEntry();
              return;
            }
          }
        }
      });
      bodyObserver.observe(document.body, { childList: true, subtree: false });
    }
  }

  window.__zulipSetServerUrl = function (url) {
    configuredServerUrl = String(url || "").replace(/\/+$/, "");
  };
  window.__zulipApplyFontSize = applyFontSize;
  window.__zulipSetAppBackground = function (inBg) {
    appInBackground = Boolean(inBg);
    if (appInBackground) {
      pauseAllMediaElements();
    }
  };
  window.__zulipNavigateHash = function (hash) {
    try {
      if (hash) {
        window.location.hash = String(hash);
      }
    } catch (e) {}
  };
  window.__zulipHandleSpaBack = handleSpaBack;
  window.__zulipReportMeta = reportMeta;

  installNotificationAndAudioGuards();
  installNetworkHooks();
  setupLinkAndPopupHandlers();
  recordCurrentHash();
  window.addEventListener("hashchange", recordCurrentHash);
  window.addEventListener("popstate", recordCurrentHash);

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", setupDomHooks, { once: true });
  } else {
    setupDomHooks();
  }
})();
