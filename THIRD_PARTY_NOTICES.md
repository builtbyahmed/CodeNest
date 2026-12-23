# Third-party components

CodeNest bundles the following open-source software. Each one stays under its own license.

## Inside the APK (`app/src/main/jniLibs/arm64-v8a/`)

`libtalloc.so` and `libandroid-shmem.so` were taken from the Termux packages. Their source code
is in the [termux-packages](https://github.com/termux/termux-packages) repository and the
upstream projects below. The three proot files are built from Termux proot at commit `3135229`
with one addition of ours; the addition and the build script are in
[`native/proot`](native/proot/README.md).

| File | Project | License |
|------|---------|---------|
| `libproot.so`, `libloader.so`, `libloader32.so` | [PRoot](https://github.com/termux/proot) (Termux fork, modified) | GPL-2.0 |
| `libtalloc.so` | [talloc](https://talloc.samba.org/) | LGPL-3.0 |
| `libandroid-shmem.so` | [libandroid-shmem](https://github.com/termux/libandroid-shmem) | BSD-3-Clause |

## Inside the Linux image (`rootfs.img`, in the APK and on the Releases page)

| Component | License |
|-----------|---------|
| Debian GNU/Linux userland | various free licenses (see `/usr/share/doc/*/copyright` in the image); the source of every package is at [snapshot.debian.org](https://snapshot.debian.org/) |
| [code-server](https://github.com/coder/code-server) 4.141.0 | MIT |
| [Node.js](https://nodejs.org/) 22.20.0 | MIT |

## Downloaded by the app, not included in it

On the first start, and later when there is a newer version, the app downloads these from their
makers. They are not part of CodeNest and are not covered by its license. Each user signs in with
their own account and accepts the maker's own terms.

| Component | Downloaded from | Terms |
|-----------|-----------------|-------|
| Claude Code (terminal command and extension) | npm, Open VSX | Anthropic's own terms |
| Google Antigravity (extension and its program) | Open VSX, Google | Google's own terms |

CodeNest is an independent project. It is not made, sponsored or endorsed by Anthropic, Google,
Microsoft or Coder. Their names and logos belong to them and are used only to say what the app
works with.

## Java/Kotlin libraries

| Library | License |
|---------|---------|
| AndroidX, Kotlin standard library and coroutines | Apache-2.0 |
| Apache Commons Compress, Codec, IO, Lang | Apache-2.0 |
| [libadb-android](https://github.com/MuntashirAkon/libadb-android), © Muntashir Al-Islam | GPL-3.0-or-later or Apache-2.0 |
| [spake2-java](https://github.com/MuntashirAkon/spake2-java), © Muntashir Al-Islam | LGPL-3.0 |
| [Bouncy Castle](https://www.bouncycastle.org/) | Bouncy Castle License (MIT style) |
| [Conscrypt](https://github.com/google/conscrypt) | Apache-2.0 |
