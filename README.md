# CodeNest

**VS Code, a real Linux terminal and AI coding agents, in one Android app.** No Termux to set
up, no computer, no browser tab.

CodeNest runs [code-server](https://github.com/coder/code-server) on a Debian system inside the
app's own sandbox and shows it full-screen. Your work keeps running when the screen is off.

## What it does

- **Editor and terminal:** full VS Code with git, Node.js and `apt`.
- **AI agents:** Claude Code, Google Antigravity and Gemini CLI. The app downloads them from their
  makers on the first start. You sign in with your own accounts.
- **Your files stay yours:** projects are in the `CodeNest` folder of the phone's storage, so any
  file manager can open them. Heavy folders such as `node_modules` are kept in fast app storage
  by themselves.
- **Agents that can use the phone (optional):** after you connect phone control, an agent can open
  apps, tap and type on a **hidden screen**, while you go on using the phone.
  - A 👀 bubble shows you what the agent is doing, with a red **Stop agent** button.
  - The agent uses your own screen only when you ask for it by name.
- **Updates:** the agents update by themselves. CodeNest tells you when it has a new version, and
  installs it only when you tap Update.

## Install

You need Android 10 or newer, an arm64 phone and about 4 GB of free space.

1. Download `CodeNest-x.y.z.apk` from the [latest release](../../releases/latest).
2. Open it. Android asks once to allow installing from your browser or file manager.
3. Open CodeNest and stay on Wi-Fi. It unpacks Linux, then downloads the agents, which can take
   several minutes.
4. Open Claude Code or Antigravity in the editor and sign in.

Every release lists the SHA-256 of its APK, so you can check your download.

## Phone control and safety

Phone control is **off until you connect it**, in the CodeNest panel, using Android's own wireless
debugging (Android 11 or newer) or a cable. Before you turn it on, know that:

- An agent with phone control can do what `adb shell` can do: open apps, read what is on the
  hidden screen, change settings. AI agents make mistakes. Watch them on anything important.
- **Stop agent** ends everything the agent is running, at once.
- In the settings you choose where agents work, and how soon the hidden screen closes by itself.

CodeNest has no account, no ads and no analytics. It connects to GitHub to look for its own
updates, and to npm, Open VSX and Google to download the agents. What you type to an agent goes
to that agent's maker, under their terms.

## Your data

- Projects in `CodeNest/projects` on the phone stay there even if you uninstall the app.
- Sign-ins, editor settings and packages are in the app's private storage. App updates keep them;
  uninstalling deletes them.

## Build from source

The Linux image is too large for git:

1. Download `rootfs.img` from the latest release into `app/src/main/assets/`, or build it with
   [`scripts/rootfs`](scripts/rootfs/README.md).
2. Build with Android Studio's JDK:
   ```powershell
   $env:JAVA_HOME = "<Android Studio>\jbr"
   .\gradlew.bat :app:assembleDebug
   ```

| Path | What |
|------|------|
| `app/src/main/java/com/codenest/ide/` | The app: Linux, the editor server, updates |
| `app/src/main/java/com/codenest/ide/phone/` | Phone control, the hidden screen, the bubble |
| `app/src/main/assets/codenest/` | The CodeNest panel in the editor, and the agents' `adb` tool |
| `native/proot/` | Our addition to proot, and how to build it |
| `scripts/rootfs/` | How the Linux image is made |

## License

CodeNest is free software under the [GNU GPL v3](LICENSE). You may use, study, change and share
it. If you publish a version of your own, you must keep the copyright notices, say what you
changed, and publish its source under the same license.

The license covers the code, not the name. Please give your version a different name and icon, so
that people can tell the two apart.

CodeNest is an independent project, not made or endorsed by Anthropic, Google, Microsoft or Coder.
Other software it includes or downloads keeps its own license; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
