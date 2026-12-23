// CodeNest: the editor's messages and pop-up pages fit a phone screen.
//
// VS Code gives its messages a fixed minimum width (440 px and more), wider than
// a phone in portrait (about 380 px): the text and the buttons were cut off on
// both sides. Here they take the width of the screen, the text wraps, a long one
// scrolls, and the buttons stand under each other, big enough for a finger.
// The width of the pop-up pages (Workspace Trust, Settings...) is set by
// workbench.js itself: see WIDTH_PATCHES in LinuxEnvironment.kt.
// Only on narrow screens, or low ones (a phone held sideways).
// Injected by MainActivity after each page load; running it twice is harmless.
(() => {
  const STYLE = `
  /* The handles between the panes (panes.js) stay behind messages and pop-up pages. */
  body:has(.monaco-dialog-modal-block, .monaco-modal-editor-block) .codenest-grip { visibility: hidden !important; }

  @media (max-width: 599px), (max-height: 499px) {
    /* ---- Messages: "Do you trust...", confirmations, errors ---- */
    .monaco-dialog-modal-block .monaco-dialog-box {
      box-sizing: border-box; min-width: 0 !important; width: min(calc(100vw - 24px), 460px) !important;
      max-width: none !important; max-height: calc(100vh - 24px) !important; padding: 4px 14px 14px !important;
    }
    .monaco-dialog-box .dialog-message-row { padding: 14px 0 0 !important; align-items: stretch !important; } /* so a long text scrolls */
    .monaco-dialog-box .dialog-message-row > .dialog-icon { align-self: flex-start; }
    .monaco-dialog-box .dialog-message-row .dialog-message-container { flex: 1; min-width: 0; padding-right: 0 !important; overflow-wrap: anywhere; }
    .monaco-dialog-box .dialog-message-row:has(+ .dialog-toolbar-row .action-item) .dialog-message { padding-right: 28px; }
    .monaco-dialog-box .dialog-message-row .dialog-message-container .dialog-message { font-size: 16px !important; line-height: 22px; }
    .monaco-dialog-box .dialog-message-detail, .monaco-dialog-box .dialog-message-body { font-size: 14px; line-height: 20px !important; }
    .monaco-dialog-box .dialog-message-body p { margin: 0 0 10px; }
    .monaco-dialog-box .dialog-checkbox-row { align-items: center; padding: 6px 0 2px !important; font-size: 14px; line-height: 19px; }
    .monaco-dialog-box > .dialog-buttons-row { flex-shrink: 0; overflow: visible !important; white-space: normal !important; padding: 14px 0 0 !important; }
    .monaco-dialog-box > .dialog-buttons-row > .dialog-buttons {
      flex-direction: column-reverse !important; gap: 10px; width: 100%; margin: 0 !important; overflow: visible !important;
    }
    .monaco-dialog-box .dialog-buttons > * { width: 100% !important; margin: 0 !important; box-sizing: border-box; }
    .monaco-dialog-box .dialog-buttons .monaco-text-button {
      display: flex; align-items: center; justify-content: center; box-sizing: border-box; width: 100%; min-height: 42px;
      margin: 0 !important; padding: 8px 12px !important; font-size: 15px; line-height: 20px; white-space: normal; text-align: center;
    }
    .monaco-dialog-box .monaco-button-dropdown .monaco-dropdown-button { min-width: 42px; justify-content: center; }
    .monaco-dialog-box .monaco-description-button { display: flex; flex-direction: column; }
    .monaco-dialog-box .monaco-button-description { margin: 4px 0 0 !important; font-size: 12.5px; line-height: 17px; white-space: normal; text-align: center; }

    /* ---- The Workspace Trust page ---- */
    .workspace-trust-editor > .workspace-trust-header { padding: 8px 14px !important; }
    .workspace-trust-editor .workspace-trust-header .workspace-trust-title { font-size: 20px !important; line-height: 26px !important; align-items: center; }
    .workspace-trust-editor .workspace-trust-header .workspace-trust-description { max-width: 100% !important; font-size: 14px; }
    .workspace-trust-editor .workspace-trust-features { padding: 12px !important; }
    .workspace-trust-editor .workspace-trust-features .workspace-trust-limitations {
      box-sizing: border-box; flex: 1 1 100% !important; width: 100% !important; min-width: 0 !important; max-width: 100% !important; padding: 8px 16px !important;
    }
    .workspace-trust-editor .workspace-trust-features .workspace-trust-buttons-row { white-space: normal !important; overflow: visible !important; }
    .workspace-trust-editor .workspace-trust-buttons-row .monaco-button { min-height: 40px; padding: 8px 22px !important; font-size: 15px; box-sizing: border-box; }
    .workspace-trust-editor .workspace-trust-settings { padding: 16px 14px !important; }
    .workspace-trust-editor .workspace-trust-editor-body { overflow-y: auto !important; } /* it only scrolled with a mouse wheel */

    /* ---- The Settings page: boxes up to 420 px wide ---- */
    .settings-editor .setting-item-control, .settings-editor .setting-item-control > select, .settings-editor .setting-item-validation-message { max-width: 100% !important; }

    /* ---- Notifications, hints ---- */
    .monaco-workbench > .notifications-toasts { max-width: calc(100vw - 6px); }
    .monaco-hover.workbench-hover, .monaco-hover .markdown-hover > .hover-contents:not(.code-hover-contents) { max-width: calc(100vw - 24px) !important; }
  }
  /* Lists that drop from the top (commands, files): 62% of the width cut most names off. */
  @media (max-width: 599px) {
    .monaco-workbench .quick-input-widget { width: calc(100vw - 16px) !important; left: 8px !important; }
  }
  /* A phone held sideways: little height, so the buttons stand side by side. */
  @media (max-height: 499px) {
    .monaco-dialog-modal-block .monaco-dialog-box { width: min(calc(100vw - 24px), 640px) !important; }
    .monaco-dialog-box > .dialog-buttons-row > .dialog-buttons { flex-direction: row !important; flex-wrap: wrap; }
    .monaco-dialog-box .dialog-buttons > * { flex: 1 1 140px; width: auto !important; }
  }`;
  let style = document.getElementById("codenest-messages-style");
  if (style) return "already installed";
  style = document.createElement("style");
  style.id = "codenest-messages-style";
  style.textContent = STYLE;
  document.head.appendChild(style);
  console.log("📦 [CodeNest messages]: messages fitted to the phone screen");
  return "installed";
})();
