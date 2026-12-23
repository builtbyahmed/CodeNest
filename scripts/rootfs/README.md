# Rebuilding the embedded Linux image (`rootfs.img`)

The app ships a full Debian arm64 userland (code-server 4.141, Node 22)
as `app/src/main/assets/rootfs.img`. It is too big for git, so it is published as a
GitHub Release asset. You only need this pipeline to **change what is inside Linux**
(newer code-server or Node, extra tools).

The AI agents are **not** in the image. The app downloads them from their makers on its first
start (Claude Code from npm and Open VSX, Antigravity from Google and Open VSX) and keeps them
up to date.

The image must be produced on an arm64 Linux, and an Android phone with Termux is
the simplest one. The pipeline has four steps:

| # | Where | Script | Output |
|---|-------|--------|--------|
| 1 | Termux (phone) | `codenest-build.sh` | Debian + code-server + git, plus the `proot` runtime |
| 2 | Termux (phone) | `codenest-addnode.sh` | + Node 22, npm |
| 3 | PC | `flatten_l2s.py` | an image that works outside Termux |
| 4 | PC | `slim_rootfs.py` | `rootfs.img` without caches, logs, passwords or anything personal |

## Steps 1 and 2: on the phone (Termux from F-Droid)

```bash
termux-setup-storage            # allow storage once
bash codenest-build.sh          # writes /sdcard/Download/codenest-out/
bash codenest-addnode.sh        # re-packs rootfs.tar.gz with Node
```

## Steps 3 and 4: on the PC

```powershell
adb pull /sdcard/Download/codenest-out/rootfs.tar.gz .
python scripts\rootfs\flatten_l2s.py rootfs.tar.gz flat.img --strict
python scripts\rootfs\slim_rootfs.py flat.img app\src\main\assets\rootfs.img --scan "yourname,your-pc-name"
```

`flatten_l2s.py` fixes what proot-distro leaves behind, which only works inside Termux:

- **`--link2symlink` links into `/.l2s/`**: each one becomes a real file, and later copies become hard links.
- **Absolute Termux paths**: these are rewritten to guest paths.
- **Identical large files**: each is stored once.

With `--strict`, the script fails if anything still points into Termux.

`slim_rootfs.py` removes what building leaves behind, then reads every file and lists the ones
that contain a `--scan` word or something that looks like a key. Look at that list before publishing.

## After a new image

1. In `LinuxEnvironment.kt`, raise `INSTALL_VERSION`. Installed apps then re-extract
   Linux on their next start. User files in `/root` and `/root/projects` are kept,
   because they live outside the image.
2. In `app/build.gradle.kts`, raise `versionCode`, build, and publish.
