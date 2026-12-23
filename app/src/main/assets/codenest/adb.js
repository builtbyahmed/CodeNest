#!/usr/local/bin/node
// adb - CodeNest phone control (installed by the CodeNest app at every start;
// edits here are overwritten).
//
// There is no computer and no adb server here: every command goes to
// CodeNest's helper, which runs on this phone with ADB ("shell") rights and
// listens on 127.0.0.1 only. The helper's port and secret token are in
// ~/.codenest/phone/helper.json (written by the app, private to it).
//
// Apps, taps, typing and screenshots work on a hidden screen of the agents' own,
// so the owner can go on using the phone. "adb -s owner-screen ..." works on the
// screen the owner sees.
//
// Supported: devices, get-state, get-serialno, wait-for-device, shell,
// exec-out, install, uninstall, push, pull, logcat, reboot, bugreport,
// version, help. Debug output: CODENEST_ADB_DEBUG=1 (on stderr).
"use strict";

const fs = require("fs");
const net = require("net");
const path = require("path");
const cp = require("child_process");

const DIR = process.env.CODENEST_PHONE_DIR || "/root/.codenest/phone"; // override: tests only
const DEBUG = !!process.env.CODENEST_ADB_DEBUG;
const dbg = (...a) => { if (DEBUG) console.error(...a); };
const SUPPORTED = "devices, shell, exec-out, install, uninstall, push, pull, logcat, reboot, bugreport, get-state, wait-for-device";

const OWNER = "owner-screen";
let ownerScreen = false; // -s owner-screen, or the owner's setting
/** The owner's setting in the CodeNest panel: auto, hidden (always) or owner (always). The helper enforces it too. */
const screenMode = () => (readJson("state.json") || {}).screenMode || "auto";

const q = (s) => "'" + String(s).replace(/'/g, "'\\''") + "'";

function die(msg, code = 1) {
  process.stderr.write(`adb: ${msg}\n`);
  process.exit(code);
}

function readJson(file) {
  try { return JSON.parse(fs.readFileSync(path.join(DIR, file), "utf8")); } catch { return null; }
}

function offMessage() {
  const st = readJson("state.json");
  if (st && !st.enabled) {
    return "The owner has turned phone control off. Stop this phone task and tell them; do not look for another way." +
      "\n  They can turn it on again in the CodeNest panel: Phone control (ADB).";
  }
  const why = st && st.message ? `\n  Status: ${st.message}` : "";
  return "CodeNest phone control is not running." + why +
    "\n  Turn it on in the CodeNest panel: Phone control (ADB).";
}

function helperInfo() {
  const info = readJson("helper.json");
  if (!info || !info.port || !info.token) die(offMessage());
  return info;
}

/** One-line request/answer (ping). Resolves null when the helper is not there. */
function call(op, timeoutMs = 2000) {
  const info = readJson("helper.json");
  if (!info || !info.port || !info.token) return Promise.resolve(null);
  return new Promise((resolve) => {
    let data = "";
    const s = net.connect({ host: "127.0.0.1", port: info.port });
    const t = setTimeout(() => { s.destroy(); resolve(null); }, timeoutMs);
    s.on("connect", () => s.write(JSON.stringify({ token: info.token, op }) + "\n"));
    s.on("data", (d) => { data += d; });
    s.on("error", () => { clearTimeout(t); resolve(null); });
    s.on("close", () => {
      clearTimeout(t);
      try { const r = JSON.parse(data.split("\n")[0]); resolve(r && r.ok ? r : null); } catch { resolve(null); }
    });
  });
}

const frame = (type, buf) => {
  const h = Buffer.alloc(5);
  h[0] = type;
  h.writeUInt32BE(buf.length, 1);
  return Buffer.concat([h, buf]);
};

/**
 * Runs argv on the phone through the helper.
 * opts.stdin: a readable stream to forward (null = none), opts.stdout /
 * opts.stderr: writable streams. Resolves with the exit code.
 */
function run(argv, opts = {}) {
  const info = helperInfo();
  const out = opts.stdout || process.stdout;
  const err = opts.stderr || process.stderr;
  dbg("🚀 [run]:", JSON.stringify(argv));
  return new Promise((resolve) => {
    let code = null;
    let buf = Buffer.alloc(0);
    const sock = net.connect({ host: "127.0.0.1", port: info.port });
    sock.setNoDelay(true);
    const stdin = opts.stdin || null;
    sock.on("connect", () => {
      sock.write(JSON.stringify({ token: info.token, op: "exec", argv, cwd: opts.cwd || "", main: ownerScreen }) + "\n");
      if (!stdin) { sock.write(frame(1, Buffer.alloc(0))); return; }
      stdin.on("data", (d) => {
        if (!sock.write(frame(0, Buffer.from(d)))) { stdin.pause(); sock.once("drain", () => stdin.resume()); }
      });
      stdin.on("end", () => { if (!sock.destroyed) sock.write(frame(1, Buffer.alloc(0))); });
      stdin.on("error", () => { if (!sock.destroyed) sock.write(frame(1, Buffer.alloc(0))); });
    });
    const handle = (type, p) => {
      if (type === 1) {
        if (!out.write(p)) { sock.pause(); out.once("drain", () => sock.resume()); }
      } else if (type === 2) err.write(p);
      else if (type === 3) code = p.readInt32BE(0);
      else if (type === 4) err.write(`adb: ${p.toString()}\n`);
    };
    sock.on("data", (d) => {
      buf = buf.length ? Buffer.concat([buf, d]) : d;
      while (buf.length >= 5) {
        const n = buf.readUInt32BE(1);
        if (buf.length < 5 + n) break;
        const type = buf[0];
        const p = buf.subarray(5, 5 + n);
        buf = buf.subarray(5 + n);
        handle(type, p);
      }
    });
    const stop = () => { if (!sock.destroyed) { sock.write(frame(2, Buffer.alloc(0))); setTimeout(() => process.exit(130), 300); } };
    process.once("SIGINT", stop);
    process.once("SIGTERM", stop);
    sock.on("error", (e) => {
      dbg("🛑 [run]: socket error", e.message);
      if (e.code === "ECONNREFUSED") die(offMessage());
      err.write(`adb: connection to the phone helper failed: ${e.message}\n`);
    });
    sock.on("close", () => {
      process.removeListener("SIGINT", stop);
      process.removeListener("SIGTERM", stop);
      if (stdin && stdin !== process.stdin) stdin.destroy();
      if (stdin === process.stdin) process.stdin.pause();
      dbg("✅ [run]: exit", code);
      // Cut off by "Stop" or "Turn off": say so, instead of a bare exit code.
      if (code === null || code === 137) { const st = readJson("state.json"); if (st && !st.enabled) err.write(`adb: ${offMessage()}\n`); }
      resolve(code === null ? 255 : code);
    });
  });
}

/** Runs a phone shell command and returns {code, out} (stdout as text). */
async function capture(cmd) {
  const chunks = [];
  const sink = new (require("stream").Writable)({ write(c, _e, cb) { chunks.push(Buffer.from(c)); cb(); } });
  const code = await run(["/system/bin/sh", "-c", cmd], { stdout: sink });
  return { code, out: Buffer.concat(chunks).toString() };
}

const sh = (cmd, opts) => run(["/system/bin/sh", "-c", cmd], opts);

function finished(stream) {
  return new Promise((resolve) => {
    if (stream === process.stdout || stream === process.stderr) return resolve();
    stream.end(() => resolve());
  });
}

// ---- Commands ----------------------------------------------------------------

async function cmdShell(args, raw) {
  let noStdin = false;
  while (args.length && /^-[tTxn]+$/.test(args[0])) { if (args[0].includes("n")) noStdin = true; args.shift(); }
  if (args[0] === "--") args.shift();
  if (args.length === 0) {
    if (raw) die("exec-out needs a command");
    // Interactive shell (no terminal emulation: one line at a time).
    return run(["/system/bin/sh", "-i"], { stdin: process.stdin });
  }
  const forward = !noStdin && !process.stdin.isTTY;
  return sh(args.join(" "), { stdin: forward ? process.stdin : null });
}

async function cmdInstall(args) {
  const opts = [];
  let apk = null;
  for (const a of args) {
    if (a.endsWith(".apk") && !a.startsWith("-")) apk = a;
    else if (["-l", "-s", "--streaming", "--no-streaming", "--fastdeploy", "--no-fastdeploy", "--incremental", "--no-incremental"].includes(a)) continue;
    else opts.push(a);
  }
  if (!apk) die("install: give the path of an .apk file");
  let size;
  try { size = fs.statSync(apk).size; } catch { die(`install: cannot read ${apk}`); }
  process.stdout.write(`Performing Streamed Install\n`);
  return sh(`pm install -S ${size} ${opts.map(q).join(" ")}`, { stdin: fs.createReadStream(apk) });
}

async function cmdPush(args) {
  const files = args.filter((a) => !/^-/.test(a));
  if (files.length < 2) die("push: usage: adb push LOCAL... REMOTE");
  const dst = files.pop();
  const isDir = files.length > 1 || dst.endsWith("/") ||
    (await capture(`[ -d ${q(dst)} ] && echo d`)).out.trim() === "d";
  let rc = 0;
  for (const src of files) {
    let st;
    try { st = fs.statSync(src); } catch { die(`push: cannot stat '${src}': No such file or directory`); }
    const base = path.basename(path.resolve(src));
    const target = isDir ? dst.replace(/\/+$/, "") + "/" + base : dst;
    const t0 = Date.now();
    let code;
    if (st.isDirectory()) {
      const tar = cp.spawn("tar", ["-cf", "-", "-C", src, "."], { stdio: ["ignore", "pipe", "inherit"] });
      code = await sh(`mkdir -p ${q(target)} && tar -xf - -C ${q(target)}`, { stdin: tar.stdout });
      process.stdout.write(`${src}/: directory pushed to ${target} (${((Date.now() - t0) / 1000).toFixed(1)}s)\n`);
    } else {
      code = await sh(`mkdir -p "$(dirname ${q(target)})" && cat > ${q(target)}`, { stdin: fs.createReadStream(src) });
      process.stdout.write(`${src}: 1 file pushed, ${st.size} bytes in ${((Date.now() - t0) / 1000).toFixed(1)}s\n`);
    }
    if (code !== 0) rc = code;
  }
  return rc;
}

async function cmdPull(args) {
  const files = args.filter((a) => !/^-/.test(a));
  if (files.length < 1) die("pull: usage: adb pull REMOTE [LOCAL]");
  const remote = files[0];
  const local = files[1];
  const kind = (await capture(`if [ -d ${q(remote)} ]; then echo d; elif [ -e ${q(remote)} ]; then echo f; else echo n; fi`)).out.trim();
  if (kind === "n") die(`error: remote object '${remote}' does not exist`);
  const base = path.posix.basename(remote.replace(/\/+$/, ""));
  const localIsDir = local && fs.existsSync(local) && fs.statSync(local).isDirectory();
  const t0 = Date.now();
  if (kind === "f") {
    const target = !local ? base : localIsDir ? path.join(local, base) : local;
    const ws = fs.createWriteStream(target);
    const code = await sh(`cat ${q(remote)}`, { stdout: ws });
    await finished(ws);
    if (code === 0) process.stdout.write(`${remote}: 1 file pulled, ${fs.statSync(target).size} bytes in ${((Date.now() - t0) / 1000).toFixed(1)}s\n`);
    return code;
  }
  const target = !local ? base : localIsDir ? path.join(local, base) : local;
  fs.mkdirSync(target, { recursive: true });
  const tar = cp.spawn("tar", ["-xf", "-", "-C", target], { stdio: ["pipe", "inherit", "inherit"] });
  const tarDone = new Promise((r) => tar.on("close", r));
  const code = await sh(`tar -cf - -C ${q(remote)} .`, { stdout: tar.stdin });
  tar.stdin.end();
  const tcode = await tarDone;
  if (code === 0 && tcode === 0) process.stdout.write(`${remote}/: directory pulled to ${target} (${((Date.now() - t0) / 1000).toFixed(1)}s)\n`);
  return code || tcode;
}

async function cmdBugreport(args) {
  const r = await capture("bugreportz");
  const m = r.out.match(/OK:(\S+)/);
  if (!m) { process.stderr.write(r.out); return r.code || 1; }
  const stamp = new Date().toISOString().replace(/[:T]/g, "-").slice(0, 19);
  let target = args[0] || `bugreport-${stamp}.zip`;
  if (fs.existsSync(target) && fs.statSync(target).isDirectory()) target = path.join(target, path.posix.basename(m[1]));
  return cmdPull([m[1], target]);
}

async function waitForDevice() {
  for (let i = 0; i < 600; i++) {
    if (await call("ping")) return 0;
    await new Promise((r) => setTimeout(r, 1000));
  }
  die("timed out waiting for the phone helper");
}

const UNSUPPORTED = {
  "forward": "port forwarding", "reverse": "port forwarding", "tcpip": "", "usb": "", "connect": "", "disconnect": "",
  "pair": "", "root": "", "unroot": "", "remount": "", "disable-verity": "", "enable-verity": "", "sideload": "",
  "backup": "", "restore": "", "jdwp": "", "emu": "", "sync": "", "install-multiple": "", "install-multi-package": "",
  "mdns": "", "attach": "", "detach": "", "ppp": "", "keygen": "", "track-devices": "", "reconnect": "",
};

function help() {
  process.stdout.write(`adb (CodeNest phone control)

Controls this phone with ADB (shell) rights through CodeNest's helper.

Apps open on a HIDDEN screen of your own: am start, monkey, input, screencap,
uiautomator dump and wm size work there, and the owner keeps using the phone.
Only when the user's message names their own screen ("on my screen"):
  adb -s owner-screen --user-said "THEIR WORDS" shell am start ...
  adb -s owner-screen --user-said "THEIR WORDS" exec-out screencap -p > s.png
The owner can choose "always hidden" or "always my screen" in the CodeNest
panel; plain adb then follows that by itself.

  adb devices                     list the phone (codenest) when it is on
  adb shell [COMMAND...]          run a command on the phone (no command: shell)
  adb exec-out COMMAND...         same, raw output (e.g. exec-out screencap -p > s.png)
  adb install [-r -d -g -t] APK   install an app
  adb uninstall [-k] PACKAGE      remove an app
  adb push LOCAL... REMOTE        copy files/folders to the phone
  adb pull REMOTE [LOCAL]         copy a file/folder from the phone
  adb logcat [OPTIONS]            the phone's log
  adb reboot                      restart the phone (phone control stops until the next Wi-Fi start)
  adb bugreport [PATH]            full report as a .zip
  adb get-state | wait-for-device | version | help

Not available here: forward/reverse, tcpip/connect/pair, root/remount, sideload,
backup/restore. Use "adb shell" instead. Turn phone control on/off in the
CodeNest panel.
`);
  return 0;
}

async function main() {
  const args = process.argv.slice(2);
  // Global options of real adb: accepted and ignored (there is one phone).
  while (args.length) {
    if (args[0] === "-s" && args[1] === OWNER) {
      ownerScreen = true;
      args.splice(0, 2);
      // The words are asked for on every command, so that no agent uses this screen on a guess.
      const mode = screenMode();
      if (mode === "hidden") {
        die("refused: in the CodeNest settings the owner chose \"always the hidden screen\"." +
          "\n  Work there (plain adb), and tell them if their task needs their own screen.");
      }
      const words = args[0] === "--user-said" ? String(args[1] || "").trim() : "";
      if (!words && mode !== "owner") {
        die("refused: the user's own screen is only for a task whose message names it, such as \"on my screen\" or \"على شاشتي\"." +
          "\n  \"Open\", \"open it for me\" and \"show me\" do not name it: use plain adb (your hidden screen) for them." +
          "\n  If the message does name it: adb -s owner-screen --user-said \"THEIR EXACT WORDS\" shell ...");
      }
      dbg("👆 [owner-screen]: the user said:", words);
      if (args[0] === "--user-said") args.splice(0, 2);
    }
    else if (["-s", "-t", "-H", "-P", "-L"].includes(args[0])) args.splice(0, 2);
    else if (["-d", "-e", "-a"].includes(args[0])) args.shift();
    else break;
  }
  const cmd = args.shift() || "help";
  if (!ownerScreen && screenMode() === "owner") {
    ownerScreen = true;
    if (/\b(am start|start-activity|monkey|screencap)\b/.test(args.join(" "))) {
      process.stderr.write("adb: note: the owner chose \"always my screen\" in the CodeNest settings, so this works on their own screen, in front of them.\n");
    }
  }
  dbg("⚙️ [main]:", cmd, args);
  switch (cmd) {
    case "devices": {
      const ok = await call("ping");
      process.stdout.write("List of devices attached\n" + (ok ? "codenest\tdevice\n" : "") + "\n");
      if (!ok) process.stderr.write(offMessage() + "\n");
      return 0;
    }
    case "get-state": if (await call("ping")) { process.stdout.write("device\n"); return 0; } die(offMessage());
    case "get-serialno": if (await call("ping")) { process.stdout.write("codenest\n"); return 0; } die(offMessage());
    case "wait-for-device": case "wait-for-any-device": case "wait-for-local-device": return waitForDevice();
    case "shell": return cmdShell(args, false);
    case "exec-out": return cmdShell(args, true);
    case "install": return cmdInstall(args);
    case "uninstall": return sh(`pm uninstall ${args.map(q).join(" ")}`);
    case "push": return cmdPush(args);
    case "pull": return cmdPull(args);
    case "logcat": return sh(`exec logcat ${args.map(q).join(" ")}`, { stdin: null });
    case "reboot": return sh(`svc power reboot ${args.map(q).join(" ")}`);
    case "bugreport": return cmdBugreport(args);
    case "version": case "--version":
      process.stdout.write("Android Debug Bridge (CodeNest phone control)\nRuns commands through CodeNest's helper on this phone.\n");
      return 0;
    case "start-server": case "kill-server": return 0;
    case "help": case "--help": case "-h": return help();
    default:
      if (cmd in UNSUPPORTED || cmd.startsWith("wait-for-")) {
        die(`"adb ${cmd}" is not available in CodeNest phone control (it covers: ${SUPPORTED}). Use "adb shell <command>" instead.`);
      }
      die(`unknown command "${cmd}". Try "adb help".`);
  }
}

main().then((code) => { process.exitCode = code || 0; }).catch((e) => {
  console.error("🛑 adb:", e && e.message ? e.message : e);
  process.exitCode = 1;
});
