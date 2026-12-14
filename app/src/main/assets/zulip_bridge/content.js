"use strict";

(function () {
  if (window.__zulipAndroidGeckoBridgeInstalled) return;
  window.__zulipAndroidGeckoBridgeInstalled = true;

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

  let targetFontSizePx = 16;
  let applyingFont = false;
  const mainViewStack = [];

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
    targetFontSizePx = px;
    if (px < 12 || px > 24) return;
    const root = document.documentElement;
    if (!root) return;

    const currentPx = root.style.getPropertyValue("--base-font-size-px").trim();
    const expectedPx = `${px}px`;
    applyingFont = true;
    try {
      const rawLineHeight = window.getComputedStyle(root).getPropertyValue("--base-line-height-unitless").trim();
      const lineHeightUnitless = parseFloat(rawLineHeight) || 1.4;
      const spacePx = lineHeightUnitless * px * 0.3;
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
      const csrfEl = document.querySelector('input[name="csrfmiddlewaretoken"]');
      const csrf = csrfEl ? (csrfEl.value || "") : "";
      browser.runtime
        .sendMessage({
          type: "pageMeta",
          url: window.location.href,
          csrf,
          isChatUi: isChatUi(),
        })
        .then((res) => {
          if (res && typeof res.fontSizePx === "number") {
            applyFontSize(res.fontSizePx);
          }
        })
        .catch(() => {});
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
          browser.runtime.sendMessage({ type: "openSettings" });
        });
        li.appendChild(a);
        list.appendChild(li);
      });
    } catch (e) {}
  }

  function handleSpaBack() {
    if (!isChatUi()) {
      return { action: "fallback_browser_back" };
    }

    // 1. Close transient modals, popovers, lightboxes, or native dialogs (exclude hover tooltips).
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
      return { action: "handled" };
    }

    // 2. Close active full-screen overlay (or step back from its mobile right sub-panel first).
    const openOverlay = document.querySelector(".overlay.show");
    if (isVisible(openOverlay) || isOverlayHash(window.location.hash)) {
      const settingsChevron = document.querySelector(
        "#settings_overlay_container .settings-header.mobile.slide-left .fa-chevron-left",
      );
      if (isVisible(settingsChevron)) {
        settingsChevron.click();
        return { action: "handled" };
      }
      if (openOverlay && openOverlay.querySelector(".right.show")) {
        const subChevron = openOverlay.querySelector(".fa-chevron-left");
        if (isVisible(subChevron)) {
          subChevron.click();
          return { action: "handled" };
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
      return { action: "handled" };
    }

    // 3. Close mobile drawers / open compose box / focused search.
    const rightSidebar = document.querySelector(".app-main .column-right.expanded");
    if (isVisible(rightSidebar)) {
      const toggle = document.querySelector("#userlist-toggle-button");
      if (toggle) {
        toggle.click();
        return { action: "handled" };
      }
    }

    const leftSidebar = document.querySelector(".app-main .column-left.expanded");
    if (isVisible(leftSidebar)) {
      const toggle =
        document.querySelector("#streamlist-toggle .left-sidebar-toggle-button") ||
        document.querySelector(".left-sidebar-toggle-button");
      if (toggle) {
        toggle.click();
        return { action: "handled" };
      }
    }

    const composeClose = document.querySelector("#compose_close");
    const composeBox = document.querySelector("#compose-textarea");
    if (isVisible(composeClose) && isVisible(composeBox)) {
      composeClose.click();
      return { action: "handled" };
    }

    const searchExit = document.querySelector("#search_exit");
    if (document.activeElement && document.activeElement.id === "search_query" && isVisible(searchExit)) {
      searchExit.click();
      return { action: "handled" };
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
      return { action: "handled" };
    }

    if (getHashCategory(window.location.hash) === "narrow") {
      const brand = document.querySelector("a.brand");
      if (brand) {
        brand.click();
      } else {
        window.location.hash = "";
      }
      return { action: "handled" };
    }

    return { action: "exit_app" };
  }

  recordCurrentHash();
  window.addEventListener("hashchange", recordCurrentHash);
  window.addEventListener("popstate", recordCurrentHash);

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
    const observer = new MutationObserver(() => {
      injectMenuEntry();
    });
    observer.observe(document.body, { childList: true, subtree: true });
  }

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || typeof msg.type !== "string") return undefined;
    if (msg.type === "navigateHash") {
      try {
        if (msg.hash) {
          window.location.hash = msg.hash;
        }
        return Promise.resolve({ ok: true });
      } catch (e) {
        return Promise.resolve({ ok: false });
      }
    }
    if (msg.type === "applyFontSize") {
      applyFontSize(Number(msg.fontSizePx || 0));
      return Promise.resolve({ ok: true });
    }
    if (msg.type === "handleSpaBack") {
      return Promise.resolve(handleSpaBack());
    }
    return undefined;
  });
})();
