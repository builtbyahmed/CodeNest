# CodeNest's proot

`app/src/main/jniLibs/arm64-v8a/libproot.so`, `libloader.so` and
`libloader32.so` are built from [Termux proot](https://github.com/termux/proot)
(GPL-2.0) at commit `3135229` and one CodeNest addition, `codenest.c`.

## What `codenest.c` adds

Projects live in the phone's storage, `/sdcard/CodeNest/projects/<name>` (shared by
all agents; its group is `projects`) or, for older ones,
`/sdcard/CodeNest/<agent>/projects/<name>` (group = the agent). `<group>` below is
one of these. That storage has no symlinks, no executable bit and no hard links. Before each
path is resolved, proot calls `codenest_autobind()`, which adds proot bindings
on the fly, without restarting the editor:

| Case | Bound to |
|---|---|
| A project kept in root: `.codenest/root/<group>/<name>` exists | the whole project path |
| A heavy folder (`node_modules`, `.venv`, `venv`, `target`, `.gradle`, `.next`, `.nuxt`) of a phone project, once it exists | `.codenest/shadow/<group>/<name>/<folder>` |
| A heavy folder anywhere else in `/sdcard` (not at its top level, not in `Android/` or a hidden top-level folder), in a project of its kind | `.codenest/shadow/ext/<path>/<folder>` |

Outside CodeNest projects, a heavy folder is linked only next to the file that
makes it a project of that kind, so an ordinary folder called `target` in
`Documents` stays in phone storage:

| Folder | Needs, in the same parent folder |
|---|---|
| `node_modules`, `.next`, `.nuxt` | `package.json` |
| `target` | `Cargo.toml` or `pom.xml` |
| `.gradle` | `build.gradle(.kts)`, `settings.gradle(.kts)` or `gradlew` |
| `venv`, `.venv` | nothing |

Only the first heavy folder of a path counts (`node_modules/x/node_modules` is
inside the first link already).

How the heavy-folder links behave:

- **A folder made in the phone project, such as `npm install`'s first `mkdir`, moves to app storage.** This happens on its first use while it is still empty. An empty folder stays in the phone project, so the Files app still lists it.
- **A folder that already holds files in phone storage is left alone.** This covers a folder copied from a PC, for example.
- **A project moved by `codenest move` drops the bindings that no longer apply.**

These are normal proot bindings. So `getcwd()` and `/proc/self/cwd` show the
`/sdcard/...` path, and child processes inherit the bindings. proot is
configured through its own environment, which `SharedStorage.prootEnv()` sets:
`CODENEST_GUEST_ROOT`, `CODENEST_PHONE_ROOT`, `CODENEST_SHADOW`,
`CODENEST_ROOT_PROJECTS` and `CODENEST_HEAVY`, plus `CODENEST_STORAGE_GUEST`
(`/sdcard`) and `CODENEST_STORAGE_HOST` for the rest of the phone's storage.
Without these variables the addition does nothing.

## Build (Windows, Git Bash)

```
git clone https://github.com/termux/proot && git -C proot checkout 3135229
NDK=/c/Users/<you>/AppData/Local/Android/Sdk/ndk/android-ndk-r27c \
PROOT_SRC=/path/to/proot \
bash native/proot/build.sh
```

Do not export `MSYS_NO_PATHCONV=1` in that shell. The NDK's clang needs Git
Bash to convert the `/c/...` paths.

The script works like this:

- **Patch:** it patches `path/path.c`, the single call in `translate_path_guest()`.
- **Compile:** it compiles everything with the NDK, with no `make`.
- **Fix the talloc reference:** proot must load the app's `libtalloc.so`, whose SONAME is `libtalloc.so.2`. The script rewrites proot's reference to that name.
- **Copy:** it copies the three binaries into `jniLibs`.

`include/talloc.h` comes from talloc 2.4.2 (LGPL-3.0+).
