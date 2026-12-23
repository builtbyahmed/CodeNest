// CodeNest: the phone keyboard opens only when you tap into a file to write.
//
// The editor focuses a file as soon as it opens, and Android then shows the
// keyboard over half the screen, even when you only want to read or scroll.
// Here every code editor is marked virtualkeyboardpolicy="manual" (focus alone
// no longer opens the keyboard), and a real tap inside the text opens it with
// the VirtualKeyboard API. Scrolling, long presses and taps outside the text
// (line numbers, minimap, scroll bars, find box) leave it closed. The menus
// that drop from the top (Root / Phone, the command palette, quick open) work
// the same way: a choice is a tap, and a tap in their search box opens the
// keyboard. Terminals, other search boxes and the agents' chats are not
// touched.
// Injected by MainActivity after each page load; running it twice is harmless.
(() => {
  if (window.__codenestKeyboard) return "already installed";
  window.__codenestKeyboard = true;
  const vk = navigator.virtualKeyboard;
  if (!vk) {
    console.log("⚠️ [CodeNest keyboard]: VirtualKeyboard API missing, keyboard left as it is");
    return "no VirtualKeyboard API";
  }
  const QUICK_INPUT = ".quick-input-widget .quick-input-box input";
  const EDITABLE = `.monaco-editor .native-edit-context, .monaco-editor textarea.inputarea, ${QUICK_INPUT}`;
  const NOT_TEXT = ".margin, .minimap, .scrollbar, .decorationsOverviewRuler, .find-widget, .monaco-hover, .suggest-widget, .zone-widget, .overlayWidgets, .monaco-inputbox";

  // An editor can take focus (and Android open the keyboard) in the same
  // moment it is created, before it is marked: then the keyboard is closed.
  const mark = () => {
    const fresh = [];
    document.querySelectorAll(EDITABLE).forEach((el) => {
      if (el.getAttribute("virtualkeyboardpolicy") !== "manual") {
        el.setAttribute("virtualkeyboardpolicy", "manual");
        fresh.push(el);
      }
    });
    if (!fresh.length) return;
    console.log(`📦 [CodeNest keyboard]: ${fresh.length} editor(s) set to open the keyboard on tap only`);
    if (fresh.includes(document.activeElement)) {
      console.log("📦 [CodeNest keyboard]: a new editor already had focus, closing the keyboard");
      vk.hide();
    }
  };

  // New editors appear all the time (opening files, diffs, a reload of the
  // page): mark them as soon as they are added.
  new MutationObserver(mark).observe(document.body, { childList: true, subtree: true });
  mark();

  let touch = null;
  document.addEventListener("touchstart", (e) => {
    const t = e.touches[0];
    touch = e.touches.length === 1 ? { x: t.clientX, y: t.clientY, at: Date.now(), target: e.target } : null;
  }, { capture: true, passive: true });
  document.addEventListener("touchmove", (e) => {
    if (!touch) return;
    const t = e.touches[0];
    if (Math.abs(t.clientX - touch.x) > 12 || Math.abs(t.clientY - touch.y) > 12) touch = null; // scrolling
  }, { capture: true, passive: true });
  document.addEventListener("touchend", () => {
    const t = touch;
    touch = null;
    if (!t || Date.now() - t.at > 600) return; // a long press selects text
    const target = t.target instanceof Element ? t.target : t.target.parentElement;
    if (target && target.closest(QUICK_INPUT)) {
      console.log("👆 [CodeNest keyboard]: tap in a menu's search box, opening the keyboard");
      setTimeout(() => vk.show(), 60);
      return;
    }
    if (!target || !target.closest(".monaco-editor") || target.closest(NOT_TEXT)) return;
    console.log("👆 [CodeNest keyboard]: tap in the text, opening the keyboard");
    // After the editor has moved the cursor and taken focus.
    setTimeout(() => {
      mark();
      vk.show();
    }, 60);
  }, { capture: true, passive: true });

  console.log("✅ [CodeNest keyboard]: installed");
  return "installed";
})();
