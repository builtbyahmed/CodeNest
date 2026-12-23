// CodeNest: the "CodeNest" panel (where the open project is kept, open a folder
// from the phone, new project, backups) and its status bar button.
// Installed by the CodeNest app; runs inside its Linux. Plain JS without a
// build step, so it logs with console.log directly.
"use strict";

const vscode = require("vscode");
const fs = require("fs");
const path = require("path");
const cp = require("child_process");
const crypto = require("crypto");

const SDCARD = "/sdcard";
const ROOT = "/sdcard/CodeNest";
const PRIVATE_ROOT = "/root/.codenest/root";
const SHARED = "projects"; // CodeNest/projects/<name>, shared by both agents
const GROUPS = [SHARED, "claude", "antigravity"]; // the agent groups hold older projects
// CodeNest/projects/<name> or (older) CodeNest/<agent>/projects/<name>
const PROJECT_RE = /^\/sdcard\/CodeNest\/(?:(projects)|(claude|antigravity)\/projects)\/([^/]+)/;
const SEEN_KEY = "codenest.seenProjects";
const RESTORE_KEY = "codenest.restoreLayout"; // side bars to give back after the panel
const ANTIGRAVITY_VIEW = "workbench.view.extension.antigravity-sidebar";
const PHONE_STATE = "/root/.codenest/phone/state.json"; // written by the app (phone control)
const AGENTS_STATE = "/root/.codenest/agents.json"; // written by the app: how far the agents' downloads are
const UPDATE_STATE = "/root/.codenest/update.json"; // written by the app (its own and the agents' updates)

let item;
let place; // the Root / Phone button
let panel;
let output;
let extContext;
let busy = null; // text of the running operation, shown in the panel

// ---- Where things are -------------------------------------------------------

const groupFolder = (g) => (g === SHARED ? `${ROOT}/projects` : `${ROOT}/${g}/projects`);

/** Same rules as `codenest new`: anything a folder name can hold on the phone. */
function nameProblem(name) {
  if (!name) return "Type a name for the project.";
  if (name.startsWith(".")) return "A project name cannot start with '.' (that would hide it).";
  if (/[\/\\:*?"<>|]/.test(name)) return 'A project name cannot contain / \\ : * ? " < > |';
  if (/[\x00-\x1f\x7f]/.test(name)) return "A project name cannot contain control characters.";
  if (name !== name.trim()) return "A project name cannot start or end with a space.";
  if (new TextEncoder().encode(name).length > 200) return "The project name is too long."; // also runs in the panel
  return null;
}

/** The folder the editor has open (first workspace folder), or null. */
function openFolder() {
  const f = (vscode.workspace.workspaceFolders || [])[0];
  return f && f.uri.scheme === "file" ? f.uri.fsPath : null;
}

function projectOf(p) {
  const m = p && PROJECT_RE.exec(p);
  if (!m || m[3].startsWith(".")) return null;
  const group = m[1] || m[2];
  const name = m[3];
  const inRoot = fs.existsSync(path.join(PRIVATE_ROOT, group, name));
  return { group, name, id: `${group}/${name}`, inRoot, dir: `${groupFolder(group)}/${name}` };
}

/** The CodeNest project of the active file, else of the opened folder. */
function currentProject() {
  const ed = vscode.window.activeTextEditor;
  const fromFile = ed && ed.document.uri.scheme === "file" ? projectOf(ed.document.uri.fsPath) : null;
  return fromFile || projectOf(openFolder());
}

/** What kind of folder is open: project | codenest | phone | linux | none. */
function folderKind(folder) {
  if (!folder) return "none";
  if (projectOf(folder)) return "project";
  if (folder === ROOT || folder.startsWith(ROOT + "/")) return "codenest";
  if (folder === SDCARD || folder.startsWith(SDCARD + "/")) return "phone";
  return "linux";
}

function listProjects() {
  const out = [];
  for (const group of GROUPS) {
    const names = new Set();
    for (const dir of [groupFolder(group), `${PRIVATE_ROOT}/${group}`]) {
      try {
        for (const n of fs.readdirSync(dir)) {
          if (!n.startsWith(".") && fs.statSync(path.join(dir, n)).isDirectory()) names.add(n);
        }
      } catch (e) { /* folder missing: no projects */ }
    }
    for (const name of [...names].sort((a, b) => a.localeCompare(b))) {
      out.push({ group, name, id: `${group}/${name}`, inRoot: fs.existsSync(path.join(PRIVATE_ROOT, group, name)), dir: `${groupFolder(group)}/${name}` });
    }
  }
  return out;
}

// ---- Status bar: CodeNest (the panel) and where the project is ------------
//
// Two buttons: "CodeNest" opens the panel; the second shows where the open
// project is kept (Root or Phone) and, tapped, offers to open a project from
// root or from the phone's storage (Android's folder picker).

function refresh() {
  const p = currentProject();
  const kind = folderKind(openFolder());
  let text = "$(folder-opened) Open";
  let tip = "Open a project: from root (inside the app) or from the phone's storage (My Files).";
  if (p && p.inRoot) {
    text = "$(zap) Root";
    tip = `"${p.name}" is kept in root (inside the app).\nTap to open a project from root or from the phone.`;
  } else if (p || kind === "phone" || kind === "codenest") {
    text = "$(device-mobile) Phone";
    tip = `${p ? `"${p.name}" is kept` : "This folder is"} in the phone's storage (visible in My Files).\nTap to open a project from root or from the phone.`;
  } else if (kind === "linux") {
    text = "$(zap) Root";
    tip = "A folder inside the app's Linux (root).\nTap to open a project from root or from the phone.";
  }
  if (place.text !== text) {
    place.text = text;
    console.log(`📦 [State Update]: status bar place -> ${text}`);
  }
  place.tooltip = tip;
  place.show();
  const up = updateState();
  const news = !!up.latest && !up.skipped;
  item.text = news ? "$(home) CodeNest $(arrow-circle-up)" : "$(home) CodeNest";
  item.tooltip = news ? `CodeNest ${up.latest} is available` : "CodeNest: new project, move between root and the phone, backups";
  item.show();
  if (panel) postState();
}

/** The Root / Phone button: open a project from root or from the phone. */
async function chooseLocation() {
  console.log("👆 [Trigger]: Root / Phone button");
  const p = currentProject();
  const kind = folderKind(openFolder());
  const here = p ? (p.inRoot ? "root" : "phone") : kind === "linux" ? "root" : kind === "phone" || kind === "codenest" ? "phone" : null;
  const pick = await vscode.window.showQuickPick(
    [
      { label: "$(zap) Root", description: here === "root" ? "here now" : "", detail: "A project kept inside the app (full Linux, fastest)", where: "root" },
      { label: "$(device-mobile) Phone", description: here === "phone" ? "here now" : "", detail: "Choose the project's folder in My Files", where: "phone" },
    ],
    { title: "Open a project from", placeHolder: "Root or the phone's storage" }
  );
  console.log(`📦 [State Update]: place chosen -> ${pick ? pick.where : "nothing"}`);
  if (!pick) return;
  if (pick.where === "phone") return pickFolder();
  return pickRootProject();
}

/** The projects kept in root, and any other folder of the app's Linux. */
async function pickRootProject() {
  const projects = listProjects().filter((x) => x.inRoot);
  const browse = { label: "$(folder-opened) Another folder in root…", browse: true };
  const items = projects.map((x) => ({ label: `$(zap) ${x.name}`, description: x.group, dir: x.dir }));
  const pick = projects.length
    ? await vscode.window.showQuickPick(items.concat(browse), { title: "Projects kept in root", placeHolder: "Choose a project" })
    : browse;
  if (!pick) return;
  if (!pick.browse) return openProject(pick.dir);
  const uris = await vscode.window.showOpenDialog({
    canSelectFolders: true, canSelectFiles: false, canSelectMany: false,
    defaultUri: vscode.Uri.file("/root"), openLabel: "Open", title: "A folder in root",
  });
  console.log(`📦 [State Update]: root folder chosen -> ${uris && uris[0] ? uris[0].fsPath : "nothing"}`);
  if (uris && uris[0]) openProject(uris[0].fsPath);
}

// ---- Running the codenest command -------------------------------------------

/** Runs `codenest <args>` with a progress notification; resolves to {ok, text}. */
function codenest(args, title) {
  console.log(`🚀 [codenest]: ${JSON.stringify(args)}`);
  busy = title;
  refresh();
  output.appendLine(`$ codenest ${args.map((a) => JSON.stringify(a)).join(" ")}`);
  return vscode.window.withProgress(
    { location: vscode.ProgressLocation.Notification, title: `CodeNest: ${title}…` },
    () =>
      new Promise((resolve) => {
        cp.execFile("codenest", args, { cwd: ROOT, maxBuffer: 8 * 1024 * 1024, timeout: 30 * 60 * 1000 }, (err, stdout, stderr) => {
          const text = `${stdout || ""}${stderr || ""}`.trim();
          output.appendLine(text);
          busy = null;
          if (err) {
            console.error(`🛑 [codenest]: ${args.join(" ")} failed`, err);
            const last = text.split("\n").filter(Boolean).pop() || String(err.message || err);
            vscode.window.showErrorMessage(`CodeNest: ${title} failed. ${last}`, "Show details")
              .then((c) => { if (c) output.show(true); });
            resolve({ ok: false, text });
          } else {
            console.log(`✅ [codenest]: ${args.join(" ")} done`);
            resolve({ ok: true, text });
          }
          refresh();
        });
      })
  );
}

// ---- Actions ----------------------------------------------------------------

const MOVE_TEXT = {
  root:
    "The whole project moves inside the app: faster, and every Linux command works. Its path and the agents' conversations stay the same. " +
    "The code is no longer in My Files (only under \"CodeNest\" in the Files app's side menu), and it is deleted with the app unless you back it up.",
  phone:
    "The code goes back to the phone's storage and shows in My Files; the heavy folders (node_modules, .venv…) stay in root. " +
    "Not possible if the project has symlinks or two names that differ only in upper/lower case.",
};

async function moveTo(where, confirmed) {
  console.log(`👆 [Trigger]: move to ${where}`);
  const p = currentProject();
  if (!p) return;
  if ((where === "root") === p.inRoot) return;
  const ok = confirmed || await vscode.window.showWarningMessage(
    where === "root" ? `Keep the whole project "${p.name}" in root?` : `Bring "${p.name}" back to the phone's storage?`,
    { modal: true, detail: where === "root" ? MOVE_TEXT.root : MOVE_TEXT.phone },
    where === "root" ? "Move to root" : "Move to the phone"
  );
  if (!ok) return;
  const r = await codenest(["move", where, p.id], where === "root" ? `moving "${p.name}" to root` : `moving "${p.name}" to the phone`);
  if (r.ok) {
    vscode.window.showInformationMessage(
      where === "root" ? `✅ "${p.name}" is now kept in root ⚡` : `✅ "${p.name}" is now in the phone's storage 📱`
    );
  }
}

async function pickFolder() {
  console.log("👆 [Trigger]: pick a folder from the phone");
  // The CodeNest app catches codenest:// links and opens Android's folder picker.
  const ok = await vscode.env.openExternal(vscode.Uri.parse("codenest://pick-folder"));
  console.log(`📦 [pickFolder]: link handed to the app: ${ok}`);
}

function openProject(dir) {
  console.log(`🚀 [openProject]: ${dir}`);
  vscode.commands.executeCommand("vscode.openFolder", vscode.Uri.file(dir));
}

/** Marks a project as already asked about (made in the panel, with its place chosen). */
function markSeen(id) {
  const seen = extContext.globalState.get(SEEN_KEY) || [];
  if (!seen.includes(id)) extContext.globalState.update(SEEN_KEY, seen.concat(id));
}

async function createProject(name, where) {
  console.log(`👆 [Trigger]: new project "${name}" in ${where}`);
  const problem = nameProblem(name);
  if (problem) return vscode.window.showErrorMessage(problem);
  markSeen(`${SHARED}/${name}`);
  const args = ["new", name];
  if (where === "root") args.push("--root");
  const r = await codenest(args, `creating "${name}"`);
  if (r.ok) openProject(`${groupFolder(SHARED)}/${name}`);
}

async function simple(cmd, confirmed) {
  const p = currentProject();
  if (!p) return;
  const titles = { backup: `backing up "${p.name}"`, restore: `restoring "${p.name}"`, export: `exporting "${p.name}"` };
  if (cmd === "restore" && !confirmed) {
    const ok = await vscode.window.showWarningMessage(`Restore the backup of "${p.name}"?`, {
      modal: true, detail: "The backup is unpacked over the project's current files.",
    }, "Restore");
    if (!ok) return;
  }
  const r = await codenest([cmd, p.id], titles[cmd]);
  if (!r.ok) return;
  const where = cmd === "export" ? "CodeNest/exports" : p.inRoot ? "CodeNest/backups" : "the project folder (CodeNest-backup.tar.gz)";
  const msg = { backup: `✅ Backup saved in ${where}`, restore: "✅ Restored", export: `✅ Exported to ${where}` };
  vscode.window.showInformationMessage(msg[cmd]);
}

// ---- Room for the panel on a phone, and giving it back ----------------------

/**
 * On a phone the explorer and the agent panel (Antigravity, on the right)
 * would leave the CodeNest panel a thin strip, so they are closed while it is
 * open. The app's normal layout (Antigravity full screen) is put back when the
 * panel closes, and also after a reload (opening a folder reloads the editor),
 * because the request is kept in globalState.
 */
async function makeRoom(width) {
  console.log(`📦 [State Update]: narrow panel (${width}px), closing the side bars`);
  await extContext.globalState.update(RESTORE_KEY, true);
  await vscode.commands.executeCommand("workbench.action.closeSidebar");
  await vscode.commands.executeCommand("workbench.action.closeAuxiliaryBar");
}

async function restoreLayout(reason) {
  if (!extContext.globalState.get(RESTORE_KEY)) return;
  console.log(`⚙️ [Function Started]: restoreLayout (${reason})`);
  for (const c of ["workbench.action.maximizeAuxiliaryBar", antigravityView()]) {
    try {
      await vscode.commands.executeCommand(c);
      console.log(`✅ [restoreLayout]: ${c}`);
    } catch (e) {
      console.error(`🛑 [restoreLayout]: ${c}`, e);
    }
  }
  // Cleared only now: if the editor reloads in between, the next start does it.
  await extContext.globalState.update(RESTORE_KEY, false);
}

// ---- Two areas: the files and the agents ----------------------------------
//
// The agents area is the right side bar: Antigravity, and Claude Code's side
// bar view (one conversation at a time there, more as tabs in the files area).
// The files area is the editor: files, Claude Code tabs and the CodeNest
// panel, kept in one row of tabs (one editor group) so that each tab uses the
// whole width. Three ways to show them:
//   Files  - the files area alone: the files button of the top bar, or the
//            maximize button at the top right of the files area (panes.js)
//   Both   - files on the left, agents on the right: the top bar's split
//            button, a tap on the dots between the areas (half and half), or
//            the files area's maximize button again (panes.js); drag the line
//            between them to resize
//   Agents - the agents area alone: the Agents button of the status bar, or
//            the agents area's own maximize button
// panes.js runs these commands through their keyboard shortcuts.
// Opening a file while the agents fill the screen gives "Both", so the agent
// stays in sight. Only two panes fit a phone: Both and Agents close the side
// bar, and a side bar opened from the left bar hides the agents (panes.js).
// Antigravity's own buttons (left bar, top bar) show it alone.

const CLAUDE_OPEN = ["claude-vscode.editor.openLast", "claude-vscode.editor.open"];
const PHONE_SETTINGS_KEY = "codenest.phoneSettings.v6";

async function run(cmd) {
  try {
    await vscode.commands.executeCommand(cmd);
    console.log(`✅ [run]: ${cmd}`);
    return true;
  } catch (e) {
    console.error(`🛑 [run]: ${cmd} failed`, e);
    return false;
  }
}

async function showAntigravity(from) {
  console.log(`👆 [Trigger]: show Antigravity (from ${from})`);
  // The left bar icon opened the side bar: close it first, so the agents open
  // at their own width (not squeezed next to it) and it does not come back
  // with the files later.
  await run("workbench.action.closeSidebar");
  await run(antigravityView());
  await run("workbench.action.maximizeAuxiliaryBar");
}

/** Files area alone. */
async function areaFiles() {
  console.log("👆 [Trigger]: area -> Files");
  await run("workbench.action.closeAuxiliaryBar");
  await run("workbench.action.focusActiveEditorGroup");
}

/** Files on the left, agents (the last one used) on the right. */
async function areaBoth() {
  console.log("👆 [Trigger]: area -> Both");
  // A third pane does not fit a phone. Closed first, so the agents come back
  // at their own width instead of squeezed next to it.
  await run("workbench.action.closeSidebar");
  await run("workbench.action.focusAuxiliaryBar"); // opens it if hidden
  await run("workbench.action.restoreAuxiliaryBar"); // not maximized: next to the files
  await run("workbench.action.closeSidebar"); // in case un-maximizing brought it back
}

/** Agents area alone (the last agent used: Antigravity or Claude Code). */
async function areaAgents() {
  console.log("👆 [Trigger]: area -> Agents");
  await run("workbench.action.closeSidebar"); // so "Both" later gives files + agents only
  await run("workbench.action.focusAuxiliaryBar");
  await run("workbench.action.maximizeAuxiliaryBar");
}

async function showClaude(from) {
  console.log(`👆 [Trigger]: show Claude Code (from ${from})`);
  const waiting = waits.find((w) => w.id === CLAUDE_ID && w.shown);
  if (waiting) {
    await run("workbench.action.closeSidebar");
    await run(waiting.open);
    await run("workbench.action.maximizeAuxiliaryBar");
    return;
  }
  for (const c of CLAUDE_OPEN) if (await run(c)) return;
  vscode.window.showErrorMessage("Claude Code is not available. Is its extension installed?");
}

// ---- An agent that is still on its way ---------------------------------------
//
// On a new install the agents are downloaded while the editor is already in use
// (AgentDownloads.kt). Until an agent is there, the agents area has a tab in its
// place with its logo and how far the download is; the agent then takes over.

const CLAUDE_ID = "anthropic.claude-code";
const WAITING_KEY = "codenest.waitingFor"; // the tab in view, for an editor that reloads in between

/** One agent's tab. real: the agent's own view; open: this tab. */
class AgentWait {
  constructor(id, name, key, container, real) {
    Object.assign(this, { id, name, key, real, open: `workbench.view.extension.${container}`, shown: false, view: undefined, installedAt: 0 });
  }

  /** What to tell, or null when the agent works (or is not expected). */
  status() {
    if (vscode.extensions.getExtension(this.id)) return this.program ? this.program() : null;
    const dirs = fs.readdirSync(path.dirname(extContext.extensionPath)).map((d) => d.toLowerCase());
    let s = {};
    try { s = JSON.parse(fs.readFileSync(AGENTS_STATE, "utf8"))[this.id] || {}; } catch { /* not written yet */ }
    if (s.step !== "installing" && dirs.some((d) => d.startsWith(this.id + "-"))) {
      if (!vscode.workspace.isTrusted) return { step: "untrusted" };
      this.installedAt = this.installedAt || Date.now();
      // Turned off by the user, if it does not start.
      return Date.now() - this.installedAt < 60000 ? { step: "installing" } : null;
    }
    return { step: "waiting", ...s };
  }

  async update() {
    const s = this.status();
    if (s) {
      if (!this.shown) {
        this.shown = true;
        if (this.program) await vscode.commands.executeCommand("setContext", "codenest.antigravityOnItsWay", true);
        console.log(`📦 [State Update]: ${this.name} is on its way (${s.step}), its tab is shown`);
        await vscode.commands.executeCommand("setContext", this.key, true);
      }
      if (this.view) this.view.webview.postMessage(this.logoSent ? s : { ...s, logo: this.logo() });
      return;
    }
    // One step after the other, with a moment for the editor to follow: were this tab gone before
    // the agent's own view has opened, the area would close and come back beside the files.
    const moment = () => new Promise((done) => setTimeout(done, 500));
    if (this.shown && this.program) {
      await vscode.commands.executeCommand("setContext", "codenest.antigravityOnItsWay", false);
      await moment();
    }
    // Only the tab in view hands over to its agent; the other agent just takes its place.
    const wasOpen = this.shown ? lastWait === this && !!this.view && this.view.visible : extContext.globalState.get(WAITING_KEY) === this.id;
    if (wasOpen) {
      console.log(`✅ [AgentWait]: ${this.name} is here, opening it`);
      if (!(await run(this.real))) return; // its views are not registered yet: next time
      await extContext.globalState.update(WAITING_KEY, undefined);
      await moment();
    }
    if (this.shown) {
      this.shown = false;
      await vscode.commands.executeCommand("setContext", this.key, false);
    }
    this.done = true;
  }

  resolveWebviewView(view) {
    console.log(`⚙️ [Function Started]: AgentWait.resolveWebviewView (${this.name})`);
    this.view = view;
    this.logoSent = false;
    view.webview.options = { enableScripts: true };
    view.webview.onDidReceiveMessage((m) => {
      console.log(`👆 [Trigger]: ${this.name} tab: ${m}`);
      if (m === "trust") run("workbench.trust.manage");
      else if (m === "logo") this.logoSent = true;
      else { // the page is new: opened, or opened again after another tab
        this.logoSent = false;
        lastWait = this;
        extContext.globalState.update(WAITING_KEY, this.id);
        this.update();
      }
    });
    const forget = () => {
      if (!view.visible && extContext.globalState.get(WAITING_KEY) === this.id) extContext.globalState.update(WAITING_KEY, undefined);
    };
    view.onDidChangeVisibility(forget);
    view.onDidDispose(() => { this.view = undefined; });
    view.webview.html = this.html();
  }

  /** The agent's own logo, once the app has fetched it. */
  logo() {
    try {
      return `data:image/png;base64,${fs.readFileSync(path.join(path.dirname(AGENTS_STATE), "agents", `${this.id}.png`)).toString("base64")}`;
    } catch { return ""; }
  }

  html() {
    const nonce = crypto.randomBytes(16).toString("hex");
    return `<!DOCTYPE html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'nonce-${nonce}'; script-src 'nonce-${nonce}'">
<style nonce="${nonce}">
html,body{height:100%;margin:0}
body{padding:0 10px;display:flex;align-items:center;justify-content:center;font-family:var(--vscode-font-family);color:var(--vscode-foreground);text-align:center}
main{width:min(300px,calc(100% - 12px));display:flex;flex-direction:column;align-items:center;padding-bottom:8vh}
.logo{width:104px;height:104px;position:relative;display:flex;align-items:center;justify-content:center;margin-bottom:22px}
.logo img{width:100%;height:100%;object-fit:contain;border-radius:24px;opacity:0;transition:opacity .4s}
.logo img.on{opacity:1}
.busy .logo{animation:breathe 2.6s ease-in-out infinite}
h1{font-size:21px;font-weight:600;margin:0 0 6px}
#what{font-size:14px;margin:0 0 18px;opacity:.85}
#bar{width:100%;height:6px;border-radius:3px;background:color-mix(in srgb,var(--vscode-foreground) 14%,transparent);overflow:hidden}
#fill{height:100%;width:0;border-radius:3px;background:var(--vscode-progressBar-background,#0e70c0);transition:width .6s linear}
.endless #fill{width:35%;animation:slide 1.5s ease-in-out infinite}
#size{font-size:12.5px;margin:10px 0 0;min-height:1.4em;opacity:.7;font-variant-numeric:tabular-nums}
#hint{font-size:12.5px;line-height:1.5;margin:22px 0 0;opacity:.6}
@media (max-width:220px){.logo{width:72px;height:72px}h1{font-size:18px}}
button{margin-top:4px;padding:9px 20px;font:inherit;font-size:14px;border:0;border-radius:4px;color:var(--vscode-button-foreground);background:var(--vscode-button-background)}
[hidden]{display:none!important}
@keyframes breathe{50%{transform:scale(1.05)}}
@keyframes slide{0%{transform:translateX(-110%)}100%{transform:translateX(300%)}}
@media (max-height:360px){main{padding:0}.logo{width:64px;height:64px;margin-bottom:10px}#hint{margin-top:10px}#what{margin-bottom:10px}}
@media (prefers-reduced-motion:reduce){.busy .logo{animation:none}}
</style></head><body class="busy endless"><main>
<div class="logo"><img id="logo" alt=""></div>
<h1>${this.name}</h1><p id="what" role="status">Getting ready to download…</p>
<div id="bar"><div id="fill"></div></div><p id="size"></p>
<button id="trust" hidden>Trust this folder</button>
<p id="hint"></p></main>
<script nonce="${nonce}">
const vscode = acquireVsCodeApi(), $ = (id) => document.getElementById(id), name = ${JSON.stringify(this.name)};
$("trust").onclick = () => vscode.postMessage("trust");
$("logo").onload = () => { $("logo").classList.add("on"); vscode.postMessage("logo"); };
const mb = (b) => Math.round(b / 1e6);
function left(s) {
  if (!(s.speed > 0)) return "";
  const t = (s.total - s.done) / s.speed;
  return t < 60 ? "less than a minute left" : "about " + Math.round(t / 60) + " min left";
}
addEventListener("message", ({ data: s }) => {
  if (s.logo && !$("logo").src) $("logo").src = s.logo;
  if (!s.step) return;
  const loading = s.step === "downloading", known = s.total > 0;
  $("what").textContent = {
    waiting: known ? "Connecting again…" : "Getting ready to download…",
    downloading: known ? "Downloading… " + s.percent + "%" : "Downloading…",
    offline: "No internet connection",
    installing: "Downloaded. Installing…",
    ready: "Starting…",
    failed: "The download did not work",
    untrusted: "Installed",
  }[s.step];
  $("size").textContent = known && s.step !== "installing" ? [mb(s.done) + " of " + mb(s.total) + " MB", loading ? left(s) : ""].filter(Boolean).join(" · ") : "";
  $("hint").textContent = {
    offline: "The download goes on by itself when the connection is back.",
    failed: "CodeNest tries again the next time it starts.",
    untrusted: name + " works only in folders you trust.",
  }[s.step] || "This happens once. You can use the files and the terminal meanwhile.";
  const stopped = s.step === "failed" || s.step === "untrusted";
  $("bar").hidden = stopped;
  $("trust").hidden = s.step !== "untrusted";
  document.body.className = stopped ? "" : "busy" + (known && s.step !== "installing" ? "" : " endless");
  $("fill").style.width = known && s.step !== "installing" ? s.percent + "%" : "";
});
vscode.postMessage("ready");
</script></body></html>`;
  }
}

/**
 * Antigravity's extension downloads its own program (121 MB) once it is in the editor; its view
 * stays empty until then. How far it is stands in the extension's log. Null when the program is
 * there, or when nothing happens any more: Antigravity then says itself what is wrong.
 */
function antigravityProgram() {
  if (fs.existsSync("/root/.gemini/bin/agy")) return null;
  let size = 0;
  try {
    for (const f of fs.readdirSync("/root/.gemini/bin")) if (f.startsWith("agy.tmp")) size = Math.max(size, fs.statSync(`/root/.gemini/bin/${f}`).size);
  } catch { /* not started yet */ }
  const p = antigravityProgram, now = Date.now();
  if (size !== p.size) {
    if (p.at) p.speed = Math.max(0, Math.round((p.speed || 0) * 0.7 + ((size - p.size) * 1000 / (now - p.at)) * 0.3));
    p.size = size;
    p.at = now;
  }
  p.at = p.at || now;
  if (now - p.at > 45000) {
    console.log("⚠️ [antigravityProgram]: nothing for 45 s, Antigravity takes over");
    return null;
  }
  if (!p.total) {
    try {
      const logs = path.dirname(extContext.logUri.fsPath); // .../exthost1, with the extensions' logs in output_logging_*
      for (const d of fs.readdirSync(logs).filter((n) => n.startsWith("output_logging")).sort().reverse()) {
        const f = fs.readdirSync(path.join(logs, d)).find((n) => /^\d+-Antigravity\.log$/.test(n));
        const m = f && /Download progress: \d+% \(\d+\/(\d+) bytes\)/.exec(fs.readFileSync(path.join(logs, d, f), "utf8"));
        if (m) { p.total = Number(m[1]); break; }
      }
    } catch (e) { console.error("🛑 [antigravityProgram]: log not readable", e); }
  }
  if (!size) return { step: "waiting" };
  if (!p.total) return { step: "downloading" };
  if (size >= p.total) return { step: "installing" };
  return { step: "downloading", done: size, total: p.total, percent: Math.floor(size * 100 / p.total), speed: p.speed };
}

let lastWait; // the tab opened last

const waits = [
  new AgentWait("google.google-antigravity", "Antigravity", "codenest.waitAntigravity", "codenest-wait-antigravity", ANTIGRAVITY_VIEW),
  new AgentWait(CLAUDE_ID, "Claude Code", "codenest.waitClaude", "codenest-wait-claude", "workbench.view.extension.claude-sidebar-secondary"),
];

waits[0].program = antigravityProgram;

function antigravityView() {
  return waits[0].shown ? waits[0].open : ANTIGRAVITY_VIEW;
}

function setUpAgentWaits(context) {
  console.log("⚙️ [Function Started]: setUpAgentWaits");
  for (const w of waits) context.subscriptions.push(vscode.window.registerWebviewViewProvider(w.key, w));
  let busy = false;
  const look = async () => {
    if (busy) return;
    busy = true;
    try {
      for (const w of waits) if (!w.done) await w.update();
    } catch (e) {
      console.error("🛑 [setUpAgentWaits]: failed", e);
    } finally { busy = false; }
    if (waits.every((w) => w.done)) clearInterval(t);
  };
  const t = setInterval(look, 1000);
  context.subscriptions.push({ dispose: () => clearInterval(t) }, vscode.extensions.onDidChange(look));
  return look();
}

/** The Antigravity icon in the left bar: opening it shows Antigravity. */
class AntigravityLauncher {
  resolveWebviewView(view) {
    console.log("⚙️ [Function Started]: AntigravityLauncher.resolveWebviewView");
    view.webview.html = `<!DOCTYPE html><html><body style="font-family:var(--vscode-font-family);color:var(--vscode-foreground);padding:12px">Opening Antigravity…</body></html>`;
    const go = () => {
      if (view.visible) showAntigravity("left bar");
    };
    view.onDidChangeVisibility(go);
    go();
  }
}

/** The address of what a tab shows (file, diff, notebook), if it has one. */
function tabKey(tab) {
  const i = tab.input;
  const uri = i && (i.uri || i.modified);
  return uri ? uri.toString() : null;
}

/**
 * VS Code's Split Editor button (top bar, same icon as "Both") copies the
 * current file into a new group: the same file then shows in two groups.
 * Windows opened beside (Claude Code, a Markdown preview) are not copies.
 */
function isSplitCopy() {
  const seen = new Map();
  for (const group of vscode.window.tabGroups.all) {
    for (const tab of group.tabs) {
      const key = tabKey(tab);
      if (!key) continue;
      if (seen.has(key) && seen.get(key) !== group) return true;
      seen.set(key, group);
    }
  }
  return false;
}

let joining = false;
async function keepOneEditorGroup(reason) {
  if (joining || vscode.window.tabGroups.all.length < 2) return;
  if (!vscode.workspace.getConfiguration("codenest").get("singleEditorGroup", true)) return;
  joining = true;
  let split = false;
  try {
    // The copied file reaches its new group just after the group itself.
    await new Promise((r) => setTimeout(r, 80));
    split = isSplitCopy();
    console.log(`📦 [State Update]: ${vscode.window.tabGroups.all.length} editor groups (${reason}${split ? ", split button" : ""}), joining them into one row of tabs`);
    await run("workbench.action.joinAllGroups");
  } finally {
    joining = false;
  }
  // On a phone the split button means files and agents side by side.
  if (split) await areaBoth();
  // A window opened "beside" (Claude Code does) may land in its new group only
  // after the group was created: check again once it has.
  setTimeout(() => keepOneEditorGroup("check after joining"), 400);
}

/**
 * Once, and only for settings the user never set, a layout for a phone screen
 * (tried on a 384-pixel-wide phone):
 *  - the editor's buttons (Antigravity, Claude Code, preview, split...) move
 *    from the tab row up to the top bar, so the tabs get the whole width;
 *  - tabs wrap onto more rows instead of running off the screen, so every
 *    open window stays one tap away (with very many, the rows scroll, with a
 *    thick scroll bar to drag; swiping the tabs works too);
 *  - the back/forward arrows of the top bar make room for the layout buttons
 *    (side bars, terminal panel);
 *  - no minimap: on half a phone screen the text needs that width (v3);
 *  - no scroll bars (v4): a finger scrolls. The code editor's bar and its
 *    overview ruler give their width back to the text (a hidden bar still
 *    keeps its width in the editor, hence the size 0), and every other bar
 *    (chats, lists, terminal) is drawn transparent;
 *  - wider lines between the areas (v4), easier to catch with a finger;
 *  - no Welcome page at start, nor walkthroughs when an extension is
 *    installed (v5);
 *  - no "Do you want to install the recommended ... extension?" (v6): it offered
 *    Antigravity while CodeNest was still downloading it.
 */
async function applyPhoneSettings() {
  if (extContext.globalState.get(PHONE_SETTINGS_KEY)) return;
  console.log("⚙️ [Function Started]: applyPhoneSettings");
  const cfg = vscode.workspace.getConfiguration();
  const wanted = {
    "workbench.editor.editorActionsLocation": "titleBar",
    "workbench.editor.wrapTabs": true,
    "workbench.editor.titleScrollbarSizing": "large",
    "workbench.navigationControl.enabled": false,
    "editor.minimap.enabled": false,
    "editor.scrollbar.vertical": "hidden",
    "editor.scrollbar.verticalScrollbarSize": 0,
    "workbench.colorCustomizations": {
      "scrollbarSlider.background": "#00000000",
      "scrollbarSlider.hoverBackground": "#00000000",
      "scrollbarSlider.activeBackground": "#00000000",
    },
    "workbench.sash.size": 12,
    "workbench.startupEditor": "none",
    "workbench.welcomePage.walkthroughs.openOnInstall": false,
    "extensions.ignoreRecommendations": true,
  };
  for (const [key, value] of Object.entries(wanted)) {
    const set = cfg.inspect(key);
    if (set && set.globalValue === undefined) {
      try {
        await cfg.update(key, value, vscode.ConfigurationTarget.Global);
        console.log(`📦 [State Update]: ${key} = ${JSON.stringify(value)}`);
      } catch (e) {
        console.error(`🛑 [applyPhoneSettings]: ${key}`, e);
      }
    }
  }
  // A test build (3.1.0 before release) forced an always visible scroll bar
  // that covered the tab names: give that setting back to its default.
  if (extContext.globalState.get("codenest.phoneSettings.v1") && cfg.inspect("workbench.editor.titleScrollbarVisibility")?.globalValue === "visible") {
    await cfg.update("workbench.editor.titleScrollbarVisibility", undefined, vscode.ConfigurationTarget.Global);
    console.log("📦 [State Update]: workbench.editor.titleScrollbarVisibility back to its default");
  }
  await extContext.globalState.update(PHONE_SETTINGS_KEY, true);
}

/**
 * The Welcome page may already be open (shown at a start before the setting
 * above, and kept by the editor since): closed once at start, as long as the
 * Welcome page is off at start ("workbench.startupEditor": "none").
 */
async function closeWelcome() {
  if (vscode.workspace.getConfiguration("workbench").get("startupEditor") !== "none") return;
  const welcome = vscode.window.tabGroups.all
    .flatMap((g) => g.tabs)
    .filter((t) => !t.input && /^(Welcome|Walkthrough)/.test(t.label));
  if (!welcome.length) return;
  console.log(`📦 [State Update]: closing ${welcome.length} Welcome tab(s)`);
  try {
    await vscode.window.tabGroups.close(welcome);
  } catch (e) {
    console.error("🛑 [closeWelcome]: could not close the Welcome page", e);
  }
}

function setUpAgents(context) {
  console.log("⚙️ [Function Started]: setUpAgents");
  // Files: the top bar button and the maximize button of the files area;
  // Both: the top bar's split button, the dots between the areas, and the
  // files area's restore button; Agents: the status bar.
  for (const [id, fn] of [["files", areaFiles], ["both", areaBoth], ["agents", areaAgents]]) {
    context.subscriptions.push(vscode.commands.registerCommand(`codenest.area.${id}`, fn));
  }
  const agents = vscode.window.createStatusBarItem("codenest.area.agents", vscode.StatusBarAlignment.Left, 9999);
  agents.name = "CodeNest: Agents only (Antigravity, Claude Code)";
  agents.text = "$(sparkle) Agents";
  agents.tooltip = "Agents only (Antigravity, Claude Code)";
  agents.command = "codenest.area.agents";
  agents.show();
  context.subscriptions.push(agents);
  console.log("📦 [State Update]: Agents button in the status bar, Files and Both in the top bar");
  context.subscriptions.push(
    vscode.commands.registerCommand("codenest.antigravity", () => showAntigravity("button")),
    vscode.commands.registerCommand("codenest.claude", () => showClaude("button")),
    vscode.window.registerWebviewViewProvider("codenest.antigravityLauncher", new AntigravityLauncher()),
    vscode.window.tabGroups.onDidChangeTabGroups(() => keepOneEditorGroup("a window was opened beside")),
    vscode.window.tabGroups.onDidChangeTabs(() => keepOneEditorGroup("tabs changed")),
  );
  keepOneEditorGroup("startup");
  applyPhoneSettings().then(closeWelcome);
}

// ---- The CodeNest panel -----------------------------------------------------

/** Phone control (ADB) as the app last reported it. */
function phoneState() {
  try { return JSON.parse(fs.readFileSync(PHONE_STATE, "utf8")); } catch { return { enabled: false, state: "OFF", message: "Off." }; }
}

function updateState() {
  try { return JSON.parse(fs.readFileSync(UPDATE_STATE, "utf8")); } catch { return {}; }
}

/** The app switches phone control (pairing, dialogs) through a codenest:// link. */
async function phoneSwitch(action) {
  console.log(`👆 [Trigger]: phone control ${action}`);
  await vscode.env.openExternal(vscode.Uri.parse(`codenest://adb/${action}`));
}

function state() {
  const folder = openFolder();
  return { folder, kind: folderKind(folder), project: currentProject(), projects: listProjects(), busy, phone: phoneState(), update: updateState() };
}

function postState() {
  if (panel) panel.webview.postMessage({ type: "state", state: state() });
}

function showHome() {
  console.log("👆 [Trigger]: CodeNest panel");
  if (panel) {
    panel.reveal(vscode.ViewColumn.Active);
    postState();
    panel.webview.postMessage({ type: "measure" });
    return;
  }
  panel = vscode.window.createWebviewPanel("codenest.home", "CodeNest", vscode.ViewColumn.Active, {
    enableScripts: true,
    retainContextWhenHidden: true,
  });
  panel.webview.html = homeHtml();
  panel.onDidDispose(() => {
    panel = null;
    restoreLayout("panel closed");
  });
  panel.webview.onDidReceiveMessage(async (m) => {
    console.log(`👆 [panel]: ${m.cmd}`);
    try {
      switch (m.cmd) {
        case "ready": postState(); break;
        case "narrow": await makeRoom(m.width); break;
        case "move": await moveTo(m.where, true); break;
        case "pick": await pickFolder(); break;
        case "open": openProject(m.dir); break;
        case "new": await createProject(m.name, m.where); break;
        case "backup": case "restore": case "export": await simple(m.cmd, true); break;
        case "phone": await phoneSwitch(m.action); break;
        case "update": await vscode.env.openExternal(vscode.Uri.parse(`codenest://update/${m.action}`)); break;
      }
    } catch (e) {
      console.error(`🛑 [panel]: ${m.cmd} failed`, e);
    }
    postState();
  });
}

function homeHtml() {
  const nonce = Math.random().toString(36).slice(2) + Date.now().toString(36);
  return `<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-${nonce}';">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  body { font-family: var(--vscode-font-family), sans-serif; color: var(--vscode-foreground); padding: 12px 14px 40px; line-height: 1.55; max-width: 760px; margin: auto; }
  h1 { font-size: 1.5em; margin: 4px 0 0; } h2 { font-size: 1.15em; margin: 26px 0 8px; }
  .sub { opacity: .75; margin: 0 0 6px; }
  .box { border: 1px solid var(--vscode-panel-border, #444); border-radius: 10px; padding: 12px; margin: 8px 0; background: var(--vscode-editorWidget-background, transparent); }
  .path { font-family: var(--vscode-editor-font-family, monospace); font-size: .9em; opacity: .85; word-break: break-all; }
  .choices { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
  @media (max-width: 520px) { .choices { grid-template-columns: 1fr; } }
  .choice { border: 2px solid var(--vscode-panel-border, #555); border-radius: 12px; padding: 12px; display: flex; flex-direction: column; gap: 6px; }
  .choice.on { border-color: var(--vscode-focusBorder, #3794ff); background: color-mix(in srgb, var(--vscode-focusBorder, #3794ff) 12%, transparent); }
  .choice .t { font-size: 1.15em; font-weight: bold; }
  .choice ul { margin: 0; padding-inline-start: 18px; font-size: .92em; }
  .badge { align-self: flex-start; background: var(--vscode-focusBorder, #3794ff); color: #fff; border-radius: 99px; padding: 1px 10px; font-size: .85em; }
  button { font: inherit; border: 0; border-radius: 8px; padding: 9px 14px; cursor: pointer; background: var(--vscode-button-background); color: var(--vscode-button-foreground); }
  button.secondary { background: var(--vscode-button-secondaryBackground, #444); color: var(--vscode-button-secondaryForeground, #fff); }
  button:disabled { opacity: .5; cursor: default; }
  .big { display: flex; align-items: center; gap: 12px; width: 100%; text-align: start; padding: 12px 14px; margin: 6px 0; font-size: 1.05em; }
  .big .i { font-size: 1.6em; } .big small { display: block; opacity: .8; font-size: .85em; }
  input[type=text] { font: inherit; width: 100%; box-sizing: border-box; padding: 8px; border-radius: 6px; border: 1px solid var(--vscode-input-border, #555); background: var(--vscode-input-background); color: var(--vscode-input-foreground); }
  label.opt { display: block; border: 1px solid var(--vscode-panel-border, #555); border-radius: 8px; padding: 8px 10px; margin: 6px 0; cursor: pointer; }
  label.opt small { display: block; opacity: .8; }
  table { width: 100%; border-collapse: collapse; } td { padding: 6px 4px; border-bottom: 1px solid var(--vscode-panel-border, #333); }
  .hidden { display: none; } .note { font-size: .9em; opacity: .85; } .err { color: var(--vscode-errorForeground, #f48771); font-size: .9em; }
  .busy { background: var(--vscode-inputValidation-infoBackground, #063b49); border-radius: 8px; padding: 8px 12px; }
  details { margin: 6px 0; } summary { cursor: pointer; font-weight: bold; padding: 4px 0; }
  .confirm { border: 2px solid var(--vscode-editorWarning-foreground, #cca700); border-radius: 10px; padding: 10px 12px; margin: 8px 0; }
  .confirm .row { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 8px; }
  code { font-family: var(--vscode-editor-font-family, monospace); }
</style></head>
<body>
  <h1>🏠 CodeNest</h1>
  <p class="sub">Where your project is kept, opening folders, new projects and backups.</p>
  <div id="busy" class="busy hidden"></div>

  <h2>📍 Open now</h2>
  <div id="current"></div>

  <h2>📂 Open or create a project</h2>
  <button class="big" data-cmd="pick"><span class="i">📂</span><span>Open a folder from the phone<small>Opens the phone's file picker: choose any folder and it opens here</small></span></button>
  <button class="big secondary" id="newBtn"><span class="i">➕</span><span>New project<small>Choose its name and where it is kept</small></span></button>
  <div id="newForm" class="box hidden">
    <p><b>1. Project name</b><br><span class="note">Any name, in any language, with spaces and symbols, like a folder name.</span></p>
    <input type="text" id="name" placeholder="My website" autocomplete="off" spellcheck="false" dir="auto">
    <div id="nameErr" class="err"></div>
    <p><b>2. Where should it be kept?</b></p>
    <label class="opt"><input type="radio" name="where" value="phone" checked> 📱 Phone storage (recommended) <small>Visible in My Files, and it stays if you uninstall the app</small></label>
    <label class="opt"><input type="radio" name="where" value="root"> ⚡ Root <small>Faster and every Linux command works, but it lives inside the app</small></label>
    <p class="note">Claude and Antigravity can both work on any project. You can change where it is kept at any time.</p>
    <button id="create">Create and open the project</button>
  </div>
  <button class="big secondary" id="listBtn"><span class="i">📋</span><span>My projects<small>All CodeNest projects and where each one is kept</small></span></button>
  <div id="list" class="box hidden"></div>

  <div id="protect" class="hidden">
    <h2>🛟 Protect your project</h2>
    <button class="big secondary" data-cmd="backup"><span class="i">💾</span><span>Back up<small id="backupNote"></small></span></button>
    <button class="big secondary" id="restoreBtn"><span class="i">♻️</span><span>Restore the backup<small>For example after reinstalling the app</small></span></button>
    <div id="restoreConfirm" class="confirm hidden">The backup is unpacked over the project's current files. Continue?
      <div class="row"><button data-cmd="restore">Yes, restore</button><button class="secondary" data-cancel="restoreConfirm">Cancel</button></div></div>
    <button class="big secondary" data-cmd="export"><span class="i">📦</span><span>Export<small>The code and its setup recipe in one file in CodeNest/exports, to take to a computer</small></span></button>
  </div>

  <h2>📲 Phone control (ADB)</h2>
  <div class="box">
    <div id="phoneStatus"></div>
    <div class="row" style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px"><button id="phoneOn">Turn on</button><button id="phoneOff" class="secondary">Turn off</button><button id="phoneForget" class="secondary">Forget pairing</button></div>
    <div id="phoneForgetConfirm" class="confirm hidden">Forget the pairing? Phone control turns off, CodeNest gives back the permission it took, and the next time it is set up again with a pairing code.
      <div class="row"><button id="phoneForgetYes">Yes, forget it</button><button class="secondary" data-cancel="phoneForgetConfirm">Cancel</button></div></div>
    <p class="note">Does it not work on this phone? <button class="secondary" id="phoneManual">Manual connection</button></p>
    <p class="note">Lets Claude and Antigravity control this phone from the terminal with <code>adb</code>: tap and type, screenshots, open, install and remove apps, change settings. No computer is needed, and nothing outside the phone can connect.</p>
  </div>
  <details><summary>How does phone control work? Is it safe?</summary>
    <p>Setup is once: CodeNest pairs with Android's Wireless debugging (you type a 6-digit code into a notification). Then CodeNest starts its own small helper with ADB rights and switches Wireless debugging off again.</p>
    <p>The helper listens only inside the phone and answers only CodeNest, which holds its secret key. Other devices, even on the same Wi-Fi, see nothing and cannot ask you for access.</p>
    <p>USB debugging stays on while phone control is set up, because Android stops the helper without it. It opens no network port, and a computer on the cable still needs your approval. "Forget pairing" switches it off again if CodeNest turned it on.</p>
    <p>It keeps working on mobile data or with no internet. After the phone restarts it needs Wi-Fi for a moment to start again, by itself.</p>
    <p>The agents get the same rights as ADB from a computer: not other apps' private data, not system files. Turn it off here at any time.</p>
  </details>

  <h2>👀 The agent's screen</h2>
  <button class="big" id="phoneWatch"><span class="i">👀</span><span>Watch the agent<small id="phoneWatchNote"></small></span></button>
  <p class="note">When Claude or Antigravity works on this phone, it uses a hidden screen of its own, so you can go on using yours. To have something on your own screen, name it: "open it on my screen".</p>
  <button class="big secondary" id="agentSettingsBtn"><span class="i">⚙️</span><span>Settings<small id="agentSettingsNote"></small></span></button>
  <div id="agentSettings" class="box hidden">
    <p><b>Where do the agents work?</b></p>
    <label class="opt"><input type="radio" name="mode" value="auto"> Auto (recommended) <small>On the hidden screen, and on yours only when your message clearly says so</small></label>
    <label class="opt"><input type="radio" name="mode" value="hidden"> Always the hidden screen <small>Never on your screen, even if you ask in a message</small></label>
    <label class="opt"><input type="radio" name="mode" value="owner"> Always my screen <small>You see everything in front of you, but you cannot use the phone meanwhile</small></label>
    <p><b>Close the hidden screen when the agent has not used it for</b></p>
    <label class="opt"><input type="radio" name="idle" value="1"> 1 minute</label>
    <label class="opt"><input type="radio" name="idle" value="5"> 5 minutes (recommended)</label>
    <label class="opt"><input type="radio" name="idle" value="10"> 10 minutes</label>
    <label class="opt"><input type="radio" name="idle" value="30"> 30 minutes</label>
    <div id="bubbleOff"><p><b>The 👀 button over your apps</b><br><span class="note">It appears while an agent works on the hidden screen. Android needs your permission for it.</span></p>
      <button id="bubbleAllow">Allow it</button></div>
  </div>

  <h2>⬆️ Updates</h2>
  <div class="box">
    <div id="updateStatus"></div>
    <div class="row" style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px"><button id="updateGet"></button><button id="updateSkip" class="secondary">Skip this version</button><button id="updateCheck" class="secondary">Check now</button></div>
    <p class="note" id="updateAgents"></p>
  </div>

  <h2>❓ How it works</h2>
  <details><summary>Phone storage or root?</summary>
    <p>"Root" here is the app's own Linux storage, not rooting your phone. Your phone does not need root.</p>
    <p>📱 <b>Phone storage:</b> you see the project in My Files, copy it to a computer, and it stays if you uninstall the app. Phone storage cannot hold some Linux things, so the heavy generated folders (<code>node_modules</code>, <code>.venv</code>, <code>target</code>…) are kept in root automatically and appear inside the project as usual.</p>
    <p>⚡ <b>Root:</b> the whole project lives inside the app: faster, and symlinks, <code>./script.sh</code> and names that differ only in case all work. It shows in My Files only under "CodeNest" in the side menu, and it is deleted with the app unless you back it up.</p>
  </details>
  <details><summary>My project is on the phone and a command needs Linux features. What happens?</summary>
    <p>Installing packages (<code>npm install</code>, <code>pip</code>, <code>cargo</code>…) just works: their folders go to root by themselves.</p>
    <p>If a command makes a symlink in the code folder itself, or you run a script as <code>./x.sh</code>, you get a clear error and nothing is lost. Run it as <code>bash x.sh</code>, or move the project to root with one tap.</p>
  </details>
  <details><summary>My project is in root. Can it use the phone's files?</summary>
    <p>Yes. The whole phone storage is always at <code>/sdcard</code>, so you and the agents can read and write any file there (for example <code>/sdcard/Download</code>) from any project.</p>
  </details>
  <details><summary>Can I only work inside the CodeNest folder?</summary>
    <p>No. "Open a folder from the phone" opens any folder of the phone's storage, and you can work and install packages there as usual; heavy folders go to root there too.</p>
    <p>CodeNest projects add two things: moving between the phone and root, and backup/export.</p>
  </details>
  <details><summary>What happens on a computer or on GitHub?</summary>
    <p>The project folder holds all your code and the recipe files (<code>package.json</code>, <code>package-lock.json</code>, <code>requirements.txt</code>…). Only the generated folders are missing, exactly as on GitHub, where they are never uploaded. On the computer, run the install command once (<code>npm install</code>, <code>pip install -r requirements.txt</code>…); <code>CodeNest-links.md</code> in the project lists the right command.</p>
  </details>

<script nonce="${nonce}">
  const vscode = acquireVsCodeApi();
  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const send = (m) => { console.log("👆 [Trigger]: " + m.cmd); vscode.postMessage(m); };
  let st = null;
  let asking = null; // "root" | "phone" while the move confirmation is shown
  const MOVE_TEXT = ${JSON.stringify(MOVE_TEXT)};
  const where = (x) => x.group === "projects" ? "" : ' <small>(in the older ' + esc(x.group) + '/projects folder)</small>';
  const nameProblem = ${nameProblem.toString()};

  function placeChoices(p) {
    const card = (w, title, points) => {
      const on = (w === "root") === p.inRoot;
      return '<div class="choice' + (on ? ' on' : '') + '">' +
        '<div class="t">' + title + '</div>' +
        '<ul>' + points.map((x) => '<li>' + x + '</li>').join("") + '</ul>' +
        (on ? '<span class="badge">✓ Kept here now</span>'
            : asking === w
              ? '<div class="confirm">' + MOVE_TEXT[w] + '<div class="row"><button data-confirm-move="' + w + '">Yes, move it</button>' +
                '<button class="secondary" data-cancel="move">Cancel</button></div></div>'
              : '<button data-ask-move="' + w + '"' + (st.busy ? ' disabled' : '') + '>Move the project here</button>') +
        '</div>';
    };
    return '<p><b>Where is this project kept?</b> Tap the other option to move it.</p><div class="choices">' +
      card("phone", "📱 Phone storage", ["Visible in My Files; copy it to a computer", "Stays if you uninstall the app", "Heavy folders go to root automatically"]) +
      card("root", "⚡ Root", ["Faster; every Linux command works", "In My Files only under \\"CodeNest\\" in the side menu", "Deleted with the app unless backed up"]) +
      '</div><p class="note">The path does not change when you move it, so the agents keep their conversations.</p>';
  }

  function render() {
    console.log("⚙️ [Function Started]: render()", st.kind);
    $("busy").classList.toggle("hidden", !st.busy);
    $("busy").textContent = st.busy ? "⏳ " + st.busy + "…" : "";
    const p = st.project;
    let h = "";
    if (st.kind === "project" && p) {
      h = '<div class="box"><div><b>' + esc(p.name) + '</b>' + where(p) + '</div>' +
        '<div class="path">' + esc(p.dir) + '</div></div>' + placeChoices(p);
    } else if (st.kind === "phone") {
      h = '<div class="box"><div><b>📂 A folder of the phone\\'s storage</b></div><div class="path">' + esc(st.folder) + '</div>' +
        '<p class="note">You can edit its files, run commands and install packages here; heavy folders are kept in root automatically. ' +
        'Moving to root and backups are for CodeNest projects: create a "New project" if you want them.</p></div>';
    } else if (st.kind === "codenest") {
      h = '<div class="box"><div><b>🏠 The CodeNest folder</b> (phone storage)</div><div class="path">' + esc(st.folder) + '</div>' +
        '<p class="note">It holds your projects and the agents\\' skills and conversations. To choose where a project is kept, open the project itself from "My projects" below, or create a new one.</p></div>';
    } else if (st.kind === "linux") {
      h = '<div class="box"><div><b>🐧 A folder inside the app\\'s Linux</b> (root; not in My Files)</div><div class="path">' + esc(st.folder) + '</div></div>';
    } else {
      h = '<div class="box">No folder is open yet. Open a folder from the phone, open one of your projects, or create a new one.</div>';
    }
    $("current").innerHTML = h;
    $("protect").classList.toggle("hidden", !p);
    if (p) $("backupNote").textContent = p.inRoot
      ? "The whole project, as one file in CodeNest/backups (phone storage)"
      : "The heavy folders (node_modules…), as one file in the project folder";
    const rows = st.projects.map((x) =>
      '<tr><td><b>' + esc(x.name) + '</b>' + where(x) + '</td>' +
      '<td>' + (x.inRoot ? "⚡ Root" : "📱 Phone") + '</td>' +
      '<td><button class="secondary" data-open="' + esc(x.dir) + '">Open</button></td></tr>').join("");
    $("list").innerHTML = rows ? '<table>' + rows + '</table>' : 'No projects yet.';
    document.querySelectorAll("button[data-cmd]").forEach((b) => { b.disabled = !!st.busy; });
    renderPhone();
    renderUpdate();
  }

  let shownUpdate = null;
  function renderUpdate() {
    const u = st.update || {};
    const news = !!u.latest;
    const mb = Math.round((u.size || 0) / 1e6);
    const text = {
      checking: "⏳ Checking…",
      downloading: "⬇️ Downloading " + esc(u.latest || "") + ": " + (u.progress || 0) + "%",
      ready: "✅ " + esc(u.latest || "") + " is downloaded",
      error: "⚠️ " + (u.message || ""),
    }[u.state] || (news ? "🆕 <b>CodeNest " + esc(u.latest) + "</b> is available" + (u.skipped ? " (skipped)" : "") : "✅ You have the newest version known");
    const html = (u.state === "error" ? esc(text) : text) + '<br><span class="note">Your version: ' + esc(u.installed || "?") +
      (news ? ". Updating is your choice: this version goes on working." : "") + '</span>' +
      (news && u.notes ? '<details><summary>What is new</summary><div class="note" style="white-space:pre-wrap">' + esc(u.notes) + '</div></details>' : "");
    if (html !== shownUpdate) { shownUpdate = html; $("updateStatus").innerHTML = html; } // an open "What is new" stays open
    const busy = u.state === "downloading" || u.state === "checking";
    $("updateGet").textContent = u.state === "ready" ? "Install" : "Update" + (mb ? " (" + mb + " MB)" : "");
    $("updateGet").classList.toggle("hidden", !news || busy);
    $("updateSkip").classList.toggle("hidden", !news || busy || u.skipped);
    $("updateCheck").classList.toggle("hidden", busy);
    const a = u.agents || {};
    $("updateAgents").textContent = "Claude Code " + (a.claude || "(downloading)") + " and Antigravity " + (a.antigravity || "(downloading)") + " update by themselves, once a day on Wi-Fi.";
  }

  function renderPhone() {
    const ph = st.phone || { enabled: false, state: "OFF", message: "Off." };
    const icon = ph.state === "READY" ? "🟢" : !ph.enabled ? "⚪" : ph.state === "ERROR" ? "🔴" : "🟡";
    $("phoneStatus").innerHTML = '<b>' + icon + ' ' + (ph.state === "READY" ? "On" : ph.enabled ? "Turning on" : "Off") + '</b><br><span class="note">' + esc(ph.message || "") + '</span>';
    const retry = ph.enabled && ph.state !== "READY" && ph.state !== "STARTING" && ph.state !== "PAIRING";
    $("phoneOn").textContent = retry ? "Retry" : "Turn on";
    $("phoneOn").classList.toggle("hidden", ph.enabled && !retry);
    $("phoneOff").classList.toggle("hidden", !ph.enabled);
    $("phoneForget").classList.toggle("hidden", !ph.paired);
    $("phoneWatch").disabled = ph.state !== "READY";
    $("phoneWatchNote").textContent = ph.state === "READY" ? "See what it is doing on its hidden screen, and stop it if you want" : "Works when Phone control is on";
    const on = ph.state === "READY";
    $("agentSettingsBtn").disabled = !on;
    $("agentSettingsNote").textContent = on ? "Which screen the agents use, and when the hidden one closes" : "Opens when Phone control is on";
    if (!on) $("agentSettings").classList.add("hidden");
    for (const [name, value] of [["mode", ph.screenMode || "auto"], ["idle", String(ph.idleMinutes || 5)]])
      document.querySelectorAll('input[name="' + name + '"]').forEach((r) => { r.checked = r.value === value; });
    $("bubbleOff").classList.toggle("hidden", ph.bubble !== false);
  }

  document.addEventListener("click", (e) => {
    const b = e.target.closest("button");
    if (!b || b.disabled) return;
    if (b.dataset.askMove) { asking = b.dataset.askMove; render(); }
    else if (b.dataset.confirmMove) { asking = null; send({ cmd: "move", where: b.dataset.confirmMove }); render(); }
    else if (b.dataset.cancel === "move") { asking = null; render(); }
    else if (b.dataset.cancel) $(b.dataset.cancel).classList.add("hidden");
    else if (b.id === "restoreBtn") $("restoreConfirm").classList.remove("hidden");
    else if (b.dataset.open) send({ cmd: "open", dir: b.dataset.open });
    else if (b.dataset.cmd) { if (b.dataset.cmd === "restore") $("restoreConfirm").classList.add("hidden"); send({ cmd: b.dataset.cmd }); }
    else if (b.id === "newBtn") { $("newForm").classList.toggle("hidden"); $("name").focus(); }
    else if (b.id === "listBtn") $("list").classList.toggle("hidden");
    else if (b.id === "phoneOn") send({ cmd: "phone", action: "on" });
    else if (b.id === "phoneOff") send({ cmd: "phone", action: "off" });
    else if (b.id === "phoneWatch") send({ cmd: "phone", action: "watch" });
    else if (b.id === "agentSettingsBtn") $("agentSettings").classList.toggle("hidden");
    else if (b.id === "bubbleAllow") send({ cmd: "phone", action: "bubble" });
    else if (b.id === "updateGet") send({ cmd: "update", action: "get" });
    else if (b.id === "updateSkip") send({ cmd: "update", action: "skip" });
    else if (b.id === "updateCheck") send({ cmd: "update", action: "check" });
    else if (b.id === "phoneManual") send({ cmd: "phone", action: "manual" });
    else if (b.id === "phoneForget") $("phoneForgetConfirm").classList.remove("hidden");
    else if (b.id === "phoneForgetYes") { $("phoneForgetConfirm").classList.add("hidden"); send({ cmd: "phone", action: "forget" }); }
    else if (b.id === "create") {
      const name = $("name").value;
      const problem = nameProblem(name);
      $("nameErr").textContent = problem || "";
      if (problem) return;
      send({ cmd: "new", name, where: document.querySelector('input[name="where"]:checked').value });
    }
  });
  document.addEventListener("change", (e) => {
    if (e.target.name !== "mode" && e.target.name !== "idle") return;
    if (e.target.name === "mode") st.phone.screenMode = e.target.value; else st.phone.idleMinutes = Number(e.target.value);
    send({ cmd: "phone", action: e.target.name + "-" + e.target.value });
  });
  $("name").addEventListener("input", () => { $("nameErr").textContent = ""; });
  function measure() {
    // A narrow panel on a phone: ask for the side bars to make room.
    if (window.innerWidth < 560) send({ cmd: "narrow", width: window.innerWidth });
  }
  window.addEventListener("message", (e) => {
    if (e.data && e.data.type === "state") { st = e.data.state; console.log("📦 [State Update]: panel state", st.kind); render(); }
    if (e.data && e.data.type === "measure") setTimeout(measure, 300);
  });
  send({ cmd: "ready" });
  setTimeout(measure, 300);
</script>
</body></html>`;
}

// ---- New projects made by an agent or in the terminal -----------------------

/** Asks once, for every new project folder, where it should be kept. */
function watchNewProjects(context) {
  const ids = () => listProjects().map((p) => p.id);
  if (!Array.isArray(context.globalState.get(SEEN_KEY))) context.globalState.update(SEEN_KEY, ids());
  const timer = setInterval(async () => {
    const seen = context.globalState.get(SEEN_KEY) || [];
    const now = ids();
    const fresh = now.filter((id) => !seen.includes(id));
    if (fresh.length === 0) return;
    context.globalState.update(SEEN_KEY, [...new Set(seen.concat(now))]);
    for (const id of fresh) {
      const slash = id.indexOf("/");
      const g = id.slice(0, slash);
      const n = id.slice(slash + 1);
      if (fs.existsSync(path.join(PRIVATE_ROOT, g, n))) continue;
      console.log(`📦 [State Update]: new project ${id}`);
      const choice = await vscode.window.showInformationMessage(
        `New project "${n}" is in the phone's storage 📱. Keep it there, or keep the whole project in root ⚡?`,
        "Keep on the phone",
        "Move to root",
        "What's the difference?"
      );
      if (choice === "Move to root") await codenest(["move", "root", id], `moving "${n}" to root`);
      else if (choice === "What's the difference?") showHome();
    }
  }, 10000);
  context.subscriptions.push({ dispose: () => clearInterval(timer) });
}

function activate(context) {
  console.log("⚙️ [Function Started]: CodeNest extension activate()");
  extContext = context;
  output = vscode.window.createOutputChannel("CodeNest");
  item = vscode.window.createStatusBarItem("codenest.place", vscode.StatusBarAlignment.Left, 10000);
  item.name = "CodeNest";
  item.command = "codenest.home";
  place = vscode.window.createStatusBarItem("codenest.location", vscode.StatusBarAlignment.Left, 9999.5);
  place.name = "CodeNest: where the project is (Root or Phone)";
  place.command = "codenest.location";
  context.subscriptions.push(item, place, output);

  const reg = (id, fn) => context.subscriptions.push(vscode.commands.registerCommand(id, fn));
  reg("codenest.home", showHome);
  reg("codenest.menu", showHome);
  reg("codenest.pickFolder", pickFolder);
  reg("codenest.location", chooseLocation);
  reg("codenest.newProject", showHome);
  reg("codenest.moveRoot", () => moveTo("root"));
  reg("codenest.movePhone", () => moveTo("phone"));
  reg("codenest.backup", () => simple("backup"));
  reg("codenest.restore", () => simple("restore"));
  reg("codenest.export", () => simple("export"));
  reg("codenest.relink", () => codenest(["relink"], "restarting the editor"));

  context.subscriptions.push(vscode.window.onDidChangeActiveTextEditor(refresh));
  context.subscriptions.push(vscode.workspace.onDidChangeWorkspaceFolders(refresh));
  const t = setInterval(refresh, 3000);
  context.subscriptions.push({ dispose: () => clearInterval(t) });
  watchNewProjects(context);
  setUpAgents(context);
  setUpAgentWaits(context);
  refresh();

  // Version 2.0.x closed the agent panel without always giving it back: once,
  // put the app's normal layout (Antigravity full screen) back.
  if (!context.globalState.get("codenest.layoutRepaired.v3")) {
    context.globalState.update("codenest.layoutRepaired.v3", true);
    context.globalState.update(RESTORE_KEY, true);
  }
  // A reload (e.g. a folder opened from the panel) left the side bars closed.
  setTimeout(() => restoreLayout("editor started"), 1500);

  // Show the panel once, so that a new user finds it.
  if (!context.globalState.get("codenest.homeShown.v2")) {
    context.globalState.update("codenest.homeShown.v2", true);
    setTimeout(showHome, 2500);
  }
  console.log("✅ [activate]: CodeNest ready");
}

function deactivate() {}

module.exports = { activate, deactivate };
