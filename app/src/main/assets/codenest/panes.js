// CodeNest: the files and the agents areas on a phone screen.
//
// 1. At most two panes side by side. A phone screen holds the files and the
//    agents side by side ("Both"), but not a third pane: a tap on a left bar
//    icon (Explorer, Search, Source Control...) that is about to open the side
//    bar first hides the agents area, so the side bar and the files share the
//    screen and the agents keep their width for the next "Both". Should the
//    three show anyway (a folder opened, the editor started, a button of the
//    top bar), the one just opened stays: a side bar just opened hides the
//    agents, otherwise the side bar closes.
// 2. The dots between the files and the agents, and only those: a tap (not a
//    drag) on the line between them splits the screen half and half. With the
//    files alone the dots sit at the right edge of the files area, with the
//    agents alone at the left edge of the agents area (where the other area
//    comes from): a tap brings the other area back, half and half, a drag
//    inwards brings it back where the finger stops. The workbench's own dots
//    next to the left bar (the hidden side bar's line) are hidden.
// 3. A maximize button at the top right of the files area, like the agents
//    area's own: the files alone, and a second tap brings the agents back.
// 4. The top bar's split button (VS Code's Split Editor, whose icon reads as
//    "Both") shows the files and the agents side by side instead.
// 5. The names of all agents stay visible in the agents area's top row.
// Only on narrow screens (phones); tablets and desktop browsers are left alone.
// The area commands run through the CodeNest extension's keyboard shortcuts
// (Ctrl+Alt+Shift+F7/F8/F9), the page's only way to call the extension.
// Injected by MainActivity after each page load; running it twice is harmless.
(() => {
  if (window.__codenestPanes) return "already installed";
  window.__codenestPanes = true;
  const NARROW = 600; // CSS pixels; a phone in portrait is about 380-430
  const TAP_MOVE_PX = 12;
  const TAP_MS = 600;

  const workbench = () => document.querySelector(".monaco-workbench");
  const part = (name) => document.querySelector(`.part.${name}`);
  const hidden = (wb, cls) => wb.classList.contains(cls);
  const narrow = () => innerWidth < NARROW;

  /** side (a side bar is open), both, files or agents. */
  const mode = () => {
    const wb = workbench();
    if (!wb) return "none";
    const editor = part("editor")?.offsetWidth ?? 0;
    const agents = !hidden(wb, "noauxiliarybar") && (part("auxiliarybar")?.offsetWidth ?? 0) > 0;
    if (!hidden(wb, "nosidebar")) return "side";
    if (editor > 0 && agents) return "both";
    return agents ? "agents" : "files";
  };

  const KEYS = { files: ["F7", 118], both: ["F8", 119], agents: ["F9", 120] };
  const runArea = (name) => {
    console.log(`👆 [CodeNest panes]: area -> ${name}`);
    const [code, keyCode] = KEYS[name];
    for (const type of ["keydown", "keyup"]) {
      const ev = new KeyboardEvent(type, { key: code, code, ctrlKey: true, altKey: true, shiftKey: true, bubbles: true, cancelable: true });
      Object.defineProperty(ev, "keyCode", { get: () => keyCode });
      Object.defineProperty(ev, "which", { get: () => keyCode });
      document.body.dispatchEvent(ev);
    }
  };

  /** Drags the line between the files and the agents to x (default: the middle). */
  const splitAt = (x) => {
    const editor = part("editor"), agents = part("auxiliarybar");
    if (mode() !== "both") return console.log("⚠️ [CodeNest panes]: not side by side, no split");
    const left = agents.getBoundingClientRect().left;
    const sash = [...document.querySelectorAll(".monaco-sash.vertical")].find((s) => {
      const r = s.getBoundingClientRect();
      return !s.closest(".part") && Math.abs(r.left + r.width / 2 - left) < 8;
    });
    if (!sash) return console.error("🛑 [CodeNest panes]: the line between the areas was not found");
    const r = sash.getBoundingClientRect();
    const from = r.left + r.width / 2, y = r.top + r.height / 2;
    const lo = editor.getBoundingClientRect().left, hi = agents.getBoundingClientRect().right;
    const wanted = x === undefined ? (lo + hi) / 2 : x;
    const to = Math.round(Math.min(hi - 120, Math.max(lo + 140, wanted))); // the areas' minimum widths
    const at = (x) => ({ bubbles: true, cancelable: true, clientX: x, clientY: y, button: 0, buttons: 1 });
    sash.dispatchEvent(new MouseEvent("mousedown", at(from)));
    window.dispatchEvent(new MouseEvent("mousemove", at(to)));
    window.dispatchEvent(new MouseEvent("mouseup", at(to)));
    console.log(`📦 [CodeNest panes]: split${x === undefined ? " evenly" : " at the finger"}, files ${editor.offsetWidth} / agents ${agents.offsetWidth}`);
  };

  /** Waits (up to 2 s) for the areas to be side by side, then splits at x. */
  const splitWhenBoth = (x, tries = 20) => {
    if (mode() === "both") return setTimeout(() => splitAt(x), 120);
    if (tries > 0) setTimeout(() => splitWhenBoth(x, tries - 1), 100);
    else console.error("🛑 [CodeNest panes]: the areas did not come side by side");
  };

  const closeSideBar = (why) => {
    const toggle = [...document.querySelectorAll(".part.titlebar .action-item .action-label")]
      .find((a) => /^Toggle Primary Side Bar/.test(a.getAttribute("aria-label") || ""));
    console.log(`📦 [CodeNest panes]: closing the side bar (${why})`);
    if (toggle) toggle.click();
    else runArea("both"); // closes it too
  };

  /** Three panes on a narrow screen: keep the one just opened. */
  const keepTwo = (sideOpened, agentsOpened) => {
    const wb = workbench();
    if (!wb || !narrow() || hidden(wb, "nosidebar") || hidden(wb, "noauxiliarybar")) return;
    if (sideOpened && !agentsOpened) hideAgents("side bar opened next to the agents on a narrow screen");
    else {
      closeSideBar("three panes on a narrow screen");
      splitWhenBoth(); // the agents were squeezed next to the side bar
    }
  };

  const hideAgents = (why) => {
    const hide = document.querySelector(".part.auxiliarybar .codicon-auxiliarybar-close");
    if (!hide) return console.error("🛑 [CodeNest panes]: the agents area's hide button was not found");
    console.log(`📦 [CodeNest panes]: hiding the agents area (${why})`);
    hide.click();
  };

  // A left bar icon (not Antigravity's, which shows the agents itself).
  const barItem = (target) => {
    const item = target instanceof Element && target.closest(".part.activitybar .action-item");
    return item && !item.querySelector('[class*="codenest-antigravity"]') ? item : null;
  };
  // The line between the files and the agents (not the side bar's, nor one
  // inside the side bar or the editor).
  const areaSash = (target) => {
    const sash = target instanceof Element && target.closest(".monaco-sash.vertical");
    if (!sash || sash.closest(".part") || !sash.closest(".monaco-workbench")) return null;
    const agents = part("auxiliarybar");
    if (!agents || agents.offsetWidth === 0) return null;
    const r = sash.getBoundingClientRect();
    return Math.abs(r.left + r.width / 2 - agents.getBoundingClientRect().left) < 8 ? sash : null;
  };

  let down = null;
  document.addEventListener("pointerdown", (e) => {
    const kind = barItem(e.target) ? "bar" : areaSash(e.target) ? "sash" : null;
    down = kind ? { kind, x: e.clientX, y: e.clientY, at: Date.now() } : null;
  }, true);
  // Pointer events come before the touch and mouse events the workbench acts
  // on, so the agents area is gone before the side bar takes its place.
  document.addEventListener("pointerup", (e) => {
    const start = down;
    down = null;
    if (!start || !narrow()) return;
    if (Math.abs(e.clientX - start.x) > TAP_MOVE_PX || Math.abs(e.clientY - start.y) > TAP_MOVE_PX) return; // a drag
    if (Date.now() - start.at > TAP_MS) return; // a long press
    const now = mode();
    if (start.kind === "bar") {
      console.log("👆 [CodeNest panes]: left bar icon tapped");
      const wb = workbench();
      if (wb && hidden(wb, "nosidebar") && !hidden(wb, "noauxiliarybar")) hideAgents("a side bar is opening on a narrow screen");
      return;
    }
    console.log(`👆 [CodeNest panes]: dots between the areas tapped (${now})`);
    // After the workbench is done with its own handling of the tap.
    if (now === "both") setTimeout(() => splitAt(), 300);
  }, true);

  // ---- The top bar's split button: files and agents side by side ----
  const isSplitButton = (target) => {
    const item = target instanceof Element && target.closest(".part.titlebar .action-item");
    const label = item && item.querySelector(".action-label");
    return !!label && /^Split Editor/.test(label.getAttribute("aria-label") || "");
  };
  let lastSplit = 0;
  for (const type of ["-monaco-gesturetap", "click"]) {
    window.addEventListener(type, (e) => {
      if (!narrow() || !isSplitButton(e.target)) return;
      e.stopImmediatePropagation();
      e.preventDefault();
      if (Date.now() - lastSplit < 700) return; // a touch gives a tap and a click
      lastSplit = Date.now();
      console.log(`👆 [CodeNest panes]: split button tapped (${type}), files and agents side by side`);
      runArea("both");
    }, true);
  }

  // ---- The dots when one area is alone: where the other area comes from ----
  // data-side: "files" (right edge of the files area) or "agents" (left edge
  // of the agents area).
  const grip = () => {
    let g = document.querySelector(".codenest-grip");
    if (!g) {
      g = document.createElement("div");
      g.className = "codenest-grip";
      g.addEventListener("pointerdown", (e) => {
        e.stopPropagation();
        g.dataset.down = `${e.clientX},${e.clientY},${Date.now()}`;
      });
      g.addEventListener("pointerup", (e) => {
        e.stopPropagation();
        const [x, y, at] = (g.dataset.down || "").split(",").map(Number);
        delete g.dataset.down;
        const side = g.dataset.side;
        const tap = Math.abs(e.clientX - x) <= TAP_MOVE_PX && Math.abs(e.clientY - y) <= TAP_MOVE_PX && Date.now() - at < TAP_MS;
        const inwards = side === "files" ? x - e.clientX : e.clientX - x; // pulling the other area in
        if (!tap && !(inwards > TAP_MOVE_PX)) return;
        console.log(`👆 [CodeNest panes]: dots at the ${side === "files" ? "right of the files" : "left of the agents"} ${tap ? "tapped" : `dragged to ${Math.round(e.clientX)}`}`);
        runArea("both");
        setTimeout(() => splitWhenBoth(tap ? undefined : e.clientX), 300);
      });
      document.body.appendChild(g);
    }
    return g;
  };

  let gripColor = null;
  let lastGrip = null;
  const refreshGrip = () => {
    const wb = workbench();
    if (!wb) return;
    const g = grip();
    const m = mode();
    const editor = part("editor")?.getBoundingClientRect();
    const agents = part("auxiliarybar")?.getBoundingClientRect();
    let side = null, x = 0, box = null;
    if (narrow() && hidden(wb, "noauxiliarybar") && editor && editor.width > 0) {
      side = "files";
      x = Math.min(editor.right + 2, innerWidth - 3);
      box = editor;
    } else if (narrow() && m === "agents" && agents && agents.width > 0) {
      side = "agents";
      x = Math.max(agents.left - 2, 3);
      box = agents;
    }
    g.style.display = side ? "" : "none";
    if (side) {
      g.dataset.side = side;
      g.title = side === "files" ? "Show the agents next to the files" : "Show the files next to the agents";
      g.style.left = `${Math.round(x - 12)}px`; // x is the centre of the dots
      g.style.top = `${Math.round(box.top + box.height / 2 - 32)}px`;
      if (gripColor) g.style.setProperty("--codenest-grip", gripColor);
    }
    if (side !== lastGrip) {
      lastGrip = side;
      console.log(`📦 [CodeNest panes]: dots ${side ? `at the ${side === "files" ? "right of the files" : "left of the agents"}` : "between the areas only"}`);
    }
  };

  /** Hides the workbench's dots next to the left bar (the hidden side bar's line). */
  const hideBarSashes = () => {
    const bar = part("activitybar");
    const edge = bar ? bar.getBoundingClientRect().right : 0;
    for (const sash of document.querySelectorAll(".monaco-workbench .sash-container > .monaco-sash.vertical")) {
      if (sash.closest(".part")) continue;
      const r = sash.getBoundingClientRect();
      if (!gripColor && !sash.classList.contains("codenest-bar-sash")) {
        const c = getComputedStyle(sash, "::after").backgroundColor;
        if (c && c !== "rgba(0, 0, 0, 0)") gripColor = c;
      }
      const atBar = narrow() && edge > 0 && Math.abs(r.left + r.width / 2 - edge) < 8;
      sash.classList.toggle("codenest-bar-sash", atBar);
    }
  };

  const refreshLayout = () => {
    hideBarSashes();
    refreshButton();
    refreshGrip();
  };

  // ---- The files area's maximize button ----
  const STYLE = `
    .codenest-files-max.monaco-toolbar { position: absolute; top: 5px; right: 4px; z-index: 35; height: 22px; }
    .codenest-files-max .action-label { cursor: pointer; }
    .monaco-sash.codenest-bar-sash { visibility: hidden !important; pointer-events: none !important; }
    .codenest-grip { position: fixed; z-index: 40; width: 24px; height: 64px; touch-action: none; }
    .codenest-grip::after {
      content: ""; position: absolute; left: 11px; top: 31px; width: 2px; height: 2px; border-radius: 50%;
      background: var(--codenest-grip, rgba(32, 32, 32, 0.4));
      box-shadow: 0 -5px 0 0 var(--codenest-grip, rgba(32, 32, 32, 0.4)), 0 5px 0 0 var(--codenest-grip, rgba(32, 32, 32, 0.4));
    }
    .monaco-workbench.codenest-files-max-on .part.editor .title .tabs-and-actions-container {
      padding-right: 30px; box-sizing: border-box;
    }
    /* 5. The names take the room they need, an agent's own buttons what is left (the editor moves
          those that do not fit into their "..." menu). With the files beside the agents, the names
          get smaller and the lesser buttons go; the maximize button brings them back. */
    @media (max-width: 599px) {
      .part.auxiliarybar > .title { container-type: inline-size; }
      .part.auxiliarybar > .title > .composite-bar-container { flex: 0 1 auto !important; min-width: 0; overflow-x: auto; scrollbar-width: none; }
      .part.auxiliarybar > .title .composite-bar .action-item { padding: 0 7px !important; }
      @container (max-width: 300px) {
        .part.auxiliarybar > .title .composite-bar .action-label { font-size: 12px !important; }
      }
      @container (max-width: 250px) {
        .part.auxiliarybar > .title > .title-actions { display: none !important; }
        .part.auxiliarybar > .title > .global-actions { margin-left: auto; }
      }
      @container (max-width: 215px) {
        .part.auxiliarybar > .title .composite-bar .action-item { padding: 0 3px !important; }
        .part.auxiliarybar > .title .composite-bar .action-label { font-size: 11px !important; }
        .part.auxiliarybar > .title > .global-actions .action-item:last-child:not(:first-child) { display: none !important; }
      }
      /* At the smallest width: one name above the other. */
      @container (max-width: 145px) {
        .part.auxiliarybar > .title .composite-bar .actions-container { flex-direction: column; align-items: flex-start !important; }
        .part.auxiliarybar > .title .composite-bar .action-item { flex: 0 0 16px !important; height: 16px !important; min-height: 0 !important; border-width: 0 !important; }
        .part.auxiliarybar > .title .composite-bar .action-label { height: 16px !important; line-height: 16px !important; }
        .part.auxiliarybar > .title .composite-bar .active-item-indicator { top: 0 !important; height: 16px !important; transform: none !important; }
      }
    }`;
  let lastShown = null;
  const refreshButton = () => {
    const wb = workbench(), editor = part("editor");
    if (!wb || !editor) return;
    if (!document.getElementById("codenest-panes-style")) {
      const style = document.createElement("style");
      style.id = "codenest-panes-style";
      style.textContent = STYLE;
      document.head.appendChild(style);
    }
    let box = editor.querySelector(":scope > .codenest-files-max");
    if (!box) {
      box = document.createElement("div");
      box.className = "codenest-files-max monaco-toolbar";
      box.innerHTML = '<div class="monaco-action-bar"><ul class="actions-container" role="toolbar"><li class="action-item menu-entry" role="presentation"><a class="action-label codicon codicon-auxiliarybar-maximize" role="button" tabindex="0"></a></li></ul></div>';
      box.addEventListener("pointerdown", (e) => e.stopPropagation());
      box.addEventListener("click", (e) => {
        e.preventDefault();
        e.stopPropagation();
        const filesAlone = hidden(workbench(), "noauxiliarybar");
        console.log(`👆 [CodeNest panes]: files area maximize button tapped (${filesAlone ? "back to both" : "files only"})`);
        runArea(filesAlone ? "both" : "files");
      });
      editor.appendChild(box);
    }
    const filesAlone = hidden(wb, "noauxiliarybar");
    const show = narrow() && editor.offsetWidth > 0;
    box.style.display = show ? "" : "none";
    wb.classList.toggle("codenest-files-max-on", show);
    const a = box.querySelector("a");
    a.classList.toggle("checked", filesAlone);
    const label = filesAlone ? "Show the agents next to the files" : "Files only (hide the agents)";
    a.title = label;
    a.setAttribute("aria-label", label);
    const state = `${show}/${filesAlone}`;
    if (state !== lastShown) {
      lastShown = state;
      console.log(`📦 [CodeNest panes]: files area button ${show ? (filesAlone ? "shown (files alone)" : "shown") : "hidden"}`);
    }
  };

  // Fallback for the side bar, should it open first anyway; the button and the dots.
  const start = () => {
    const wb = workbench(), editor = part("editor");
    if (!wb || !editor) return setTimeout(start, 500);
    console.log("⚙️ [CodeNest panes]: watching the areas");
    let sideWas = !hidden(wb, "nosidebar");
    let agentsWas = !hidden(wb, "noauxiliarybar");
    new MutationObserver(() => {
      const side = !hidden(wb, "nosidebar");
      const agents = !hidden(wb, "noauxiliarybar");
      const sideOpened = side && !sideWas, agentsOpened = agents && !agentsWas;
      sideWas = side;
      agentsWas = agents;
      if (side && agents) setTimeout(() => keepTwo(sideOpened, agentsOpened), 0);
      refreshLayout();
    }).observe(wb, { attributes: true, attributeFilter: ["class"] });
    // The areas move: the button, the dots and the line next to the left bar follow.
    const ro = new ResizeObserver(() => requestAnimationFrame(refreshLayout));
    for (const name of ["editor", "auxiliarybar", "sidebar"]) if (part(name)) ro.observe(part(name));
    addEventListener("resize", () => requestAnimationFrame(refreshLayout));
    refreshLayout();
    // The editor may start (or a folder open) with all three shown.
    for (const ms of [0, 1500, 4000]) setTimeout(() => keepTwo(false, false), ms);
  };
  start();
  return "installed";
})();
