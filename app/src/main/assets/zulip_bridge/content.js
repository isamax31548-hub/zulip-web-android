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

  // Scroll performance & zero-leak coalescing state (active only in Zulip chat UI).
  let chatUiActive = false;
  let lastChatUiCheckMs = 0;
  let isTouching = false;
  let lastScrollEventMs = 0;
  let lastEdgeCheckMs = 0;
  let cachedAtBottomEdge = false;
  let pendingScrollSync = false;
  let scrollSettleTimer = null;
  let dispatchingSyntheticScroll = false;

  // WebRender PictureCache sticky header windowing state.
  let stickyObserver = null;
  const observedMessageLists = new WeakSet();
  const observedRecipientRows = new WeakSet();
  let messageListsContainerObserved = false;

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

  function ensurePerfStyle() {
    if (document.getElementById("zulip-android-perf-style")) return;
    const parent = document.head || document.documentElement;
    if (!parent) return;
    const style = document.createElement("style");
    style.id = "zulip-android-perf-style";
    style.textContent = `
      .message_header,
      .recipient_row_date,
      #floating_recipient_bar,
      #scroll-to-bottom-button-container,
      .message-feed-loading-banner {
        overflow-anchor: none !important;
      }
      /* Keep WebRender PictureCache within its 16-slice GPU tile budget in Combined Feed:
         only .recipient_row blocks within +-1100px of the viewport use position: sticky.
         Offscreen headers use position: relative (identical flow box height, 0px layout shift). */
      #message-lists-container .recipient_row:not(.zv-sticky-near) > .message_header {
        position: relative !important;
        box-shadow: none !important;
      }
      @media (hover: none) and (pointer: coarse) {
        .message_header .recipient_bar_controls,
        .messagebox .message_control_button,
        .reveal-hidden-message {
          transition: none !important;
        }
        #scroll-to-bottom-button,
        .copy_message {
          backdrop-filter: none !important;
        }
      }
    `;
    parent.appendChild(style);
  }

  function ensureStickyObserver() {
    if (stickyObserver || typeof IntersectionObserver === "undefined") return;
    stickyObserver = new IntersectionObserver(
      (entries) => {
        for (let i = 0; i < entries.length; i += 1) {
          const entry = entries[i];
          if (entry.isIntersecting) {
            entry.target.classList.add("zv-sticky-near");
          } else {
            entry.target.classList.remove("zv-sticky-near");
          }
        }
      },
      {
        root: null,
        rootMargin: "1100px 0px 1100px 0px",
      },
    );
  }

  function observeRecipientRow(row) {
    if (!row || row.nodeType !== 1) return;
    if (!row.classList || !row.classList.contains("recipient_row")) return;
    if (observedRecipientRows.has(row)) return;
    observedRecipientRows.add(row);
    ensureStickyObserver();
    try {
      const rect = row.getBoundingClientRect();
      if (rect.bottom >= -1100 && rect.top <= window.innerHeight + 1100) {
        row.classList.add("zv-sticky-near");
      }
    } catch (e) {}
    if (stickyObserver) {
      stickyObserver.observe(row);
    }
  }

  function attachMessageListObserver(listEl) {
    if (!listEl || listEl.nodeType !== 1 || observedMessageLists.has(listEl)) return;
    observedMessageLists.add(listEl);

    const children = listEl.children;
    for (let i = 0; i < children.length; i += 1) {
      observeRecipientRow(children[i]);
    }

    // Non-subtree observer: only fires when whole .recipient_row groups are added.
    const listObserver = new MutationObserver((mutations) => {
      for (let i = 0; i < mutations.length; i += 1) {
        const added = mutations[i].addedNodes;
        for (let j = 0; j < added.length; j += 1) {
          observeRecipientRow(added[j]);
        }
      }
    });
    listObserver.observe(listEl, { childList: true, subtree: false });
  }

  function initStickyVirtualization() {
    const container = document.getElementById("message-lists-container");
    if (!container) return;
    ensureStickyObserver();

    const lists = container.children;
    for (let i = 0; i < lists.length; i += 1) {
      attachMessageListObserver(lists[i]);
    }

    if (!messageListsContainerObserved) {
      messageListsContainerObserved = true;
      const containerObserver = new MutationObserver((mutations) => {
        for (let i = 0; i < mutations.length; i += 1) {
          const added = mutations[i].addedNodes;
          for (let j = 0; j < added.length; j += 1) {
            attachMessageListObserver(added[j]);
          }
        }
      });
      containerObserver.observe(container, { childList: true, subtree: false });
    }
  }

  function activateChatUiOptimizations() {
    if (!chatUiActive) {
      chatUiActive = true;
      ensurePerfStyle();
    }
    initStickyVirtualization();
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
      const chatUi = isChatUi();
      if (chatUi) {
        activateChatUiOptimizations();
      }
      const csrfEl = document.querySelector('input[name="csrfmiddlewaretoken"]');
      const csrf = csrfEl ? (csrfEl.value || "") : "";
      browser.runtime
        .sendMessage({
          type: "pageMeta",
          url: window.location.href,
          csrf,
          isChatUi: chatUi,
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

  function flushSyntheticScroll() {
    if (!pendingScrollSync || !chatUiActive || isTouching) return;
    pendingScrollSync = false;
    requestAnimationFrame(() => {
      if (isTouching) {
        pendingScrollSync = true;
        return;
      }
      dispatchingSyntheticScroll = true;
      try {
        document.dispatchEvent(new Event("scroll", { bubbles: false, cancelable: false }));
      } finally {
        dispatchingSyntheticScroll = false;
      }
    });
  }

  function scheduleScrollSettle(delayMs) {
    if (scrollSettleTimer !== null) {
      clearTimeout(scrollSettleTimer);
    }
    scrollSettleTimer = setTimeout(() => {
      scrollSettleTimer = null;
      if (isTouching) {
        return;
      }
      const elapsed = performance.now() - lastScrollEventMs;
      if (elapsed < 170) {
        scheduleScrollSettle(180 - elapsed);
        return;
      }
      flushSyntheticScroll();
    }, delayMs);
  }

  function onWindowScrollCapture(ev) {
    if (dispatchingSyntheticScroll) return;
    if (ev.target !== document) return;

    const now = performance.now();
    if (!chatUiActive) {
      if (now - lastChatUiCheckMs > 400) {
        lastChatUiCheckMs = now;
        if (isChatUi()) {
          activateChatUiOptimizations();
        }
      }
      if (!chatUiActive) return;
    }

    lastScrollEventMs = now;
    const y = window.scrollY;

    // Pass immediately only at hard top/bottom document boundaries (velocity == 0)
    // so infinite-scroll history fetches trigger without delay.
    if (y <= 2) {
      pendingScrollSync = false;
      if (scrollSettleTimer !== null) {
        clearTimeout(scrollSettleTimer);
        scrollSettleTimer = null;
      }
      return;
    }

    if (cachedAtBottomEdge || (now - lastEdgeCheckMs) > 250) {
      lastEdgeCheckMs = now;
      const root = document.documentElement;
      cachedAtBottomEdge = root ? (window.innerHeight + y >= root.scrollHeight - 4) : false;
    }

    if (cachedAtBottomEdge) {
      pendingScrollSync = false;
      if (scrollSettleTimer !== null) {
        clearTimeout(scrollSettleTimer);
        scrollSettleTimer = null;
      }
      return;
    }

    // Suppress ALL intermediate scroll events while touching or coasting at any speed.
    // Zulip receives ONE clean synthetic scroll event 180ms after motion completely stops.
    ev.stopImmediatePropagation();
    pendingScrollSync = true;
    if (!isTouching) {
      scheduleScrollSettle(180);
    }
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

  function isPopoverCandidate(node) {
    if (!node || node.nodeType !== 1) return false;
    if (node.hasAttribute && node.hasAttribute("data-tippy-root")) return true;
    const id = node.id || "";
    if (id === "gear-menu-dropdown" || id === "personal-menu-dropdown") return true;
    if (node.classList && node.classList.contains("popover")) return true;
    return false;
  }

  function setupDomHooks() {
    applyFontSize(targetFontSizePx);
    reportMeta();
    injectMenuEntry();
    setTimeout(reportMeta, 1500);
    setTimeout(initStickyVirtualization, 2500);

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

    // Lightweight direct-child observer on document.body (subtree: false -> zero scroll overhead).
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

    document.addEventListener(
      "click",
      (ev) => {
        const target = ev.target;
        if (target && target.closest && target.closest("#gear-menu, #personal-menu")) {
          requestAnimationFrame(injectMenuEntry);
          setTimeout(injectMenuEntry, 60);
        }
      },
      true,
    );
  }

  recordCurrentHash();
  window.addEventListener("hashchange", recordCurrentHash);
  window.addEventListener("popstate", recordCurrentHash);

  window.addEventListener(
    "touchstart",
    () => {
      isTouching = true;
      if (scrollSettleTimer !== null) {
        clearTimeout(scrollSettleTimer);
        scrollSettleTimer = null;
      }
    },
    { passive: true, capture: true },
  );

  const onTouchRelease = (ev) => {
    if (ev.touches && ev.touches.length > 0) return;
    isTouching = false;
    if (pendingScrollSync) {
      scheduleScrollSettle(180);
    }
  };
  window.addEventListener("touchend", onTouchRelease, { passive: true, capture: true });
  window.addEventListener("touchcancel", onTouchRelease, { passive: true, capture: true });
  window.addEventListener("scroll", onWindowScrollCapture, true);

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", setupDomHooks, { once: true });
  } else {
    setupDomHooks();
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
