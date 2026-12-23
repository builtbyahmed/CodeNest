#!/usr/bin/env python3
"""
flatten_l2s.py - make a proot-distro rootfs archive portable into the CodeNest app.

Runs on the PC (any OS with Python 3.9+), after the Termux stage scripts
(codenest-build.sh, then codenest-addclaude.sh) produced rootfs.tar.gz.

Why it is needed
----------------
proot-distro runs with --link2symlink: every hard link created inside the guest
becomes a symlink to a hidden file under /.l2s/, written with an ABSOLUTE
Termux path (/data/data/com.termux/files/usr/var/lib/proot-distro/...). Once the
rootfs is moved into the app those paths do not exist, so the files are broken.
The Claude Code binary (~290 MB) is one of them.

What it does (output order = input order, so extraction stays streaming)
-----------------------------------------------------------------------
1. Every symlink into /.l2s/ is resolved inside the archive. The first referrer
   becomes a real file with the .l2s content and mode; later referrers become
   tar hard links to it. Contents of ./.l2s/ are dropped (the empty dir stays).
2. Symlinks with absolute paths into the Termux rootfs are rewritten to the
   guest path; --relink fixes the rest (default: /usr/local/bin/claude).
3. Identical regular files >= --dedupe-min-size are stored once (hard links),
   e.g. claude.exe and the platform binary: ~100 MB smaller APK.
4. Anything still pointing into /data/data/com.termux is reported as a warning.

Usage
-----
    python flatten_l2s.py rootfs.tar.gz ../../app/src/main/assets/rootfs.img
    python flatten_l2s.py IN OUT --dedupe-min-size 0 --relink ./usr/local/bin/x=/opt/x

The output is gzip bytes; the app ships it as assets/rootfs.img (a neutral name
so AAPT does not auto-gunzip it).
"""
import argparse
import copy
import hashlib
import os
import re
import sys
import tarfile
import tempfile

TERMUX_ROOTFS_RE = re.compile(
    r"^/data/data/com\.termux/files/usr/var/lib/proot-distro/"
    r"(?:containers/[^/]+/rootfs|installed-rootfs/[^/]+)(/.*)?$"
)
TERMUX_PREFIX = "/data/data/com.termux/"
DEFAULT_RELINKS = {"./usr/local/bin/claude": "/opt/node/bin/claude"}
CHUNK = 1 << 20


def log(msg):
    print(msg, flush=True)


def is_l2s_member(name):
    return name.startswith("./.l2s/") or name.startswith(".l2s/")


def l2s_key(linkname):
    """'/abs/.../.l2s/.l2s.foo0001.0002' -> './.l2s/.l2s.foo0001.0002' (or None)."""
    if "/.l2s/" not in linkname:
        return None
    return "./.l2s/" + linkname.rsplit("/.l2s/", 1)[1]


def norm(name):
    return name if name.startswith("./") or name == "." else "./" + name


def sha256_of(fobj):
    d = hashlib.sha256()
    for chunk in iter(lambda: fobj.read(CHUNK), b""):
        d.update(chunk)
    return d.hexdigest()


def parse_args():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("input", help="rootfs.tar.gz from the Termux stage")
    p.add_argument("output", help="flattened gzip tar (e.g. app/src/main/assets/rootfs.img)")
    p.add_argument("--dedupe-min-size", type=int, default=1 << 20,
                   help="store identical files of at least this many bytes once (0 = off). Default 1 MiB")
    p.add_argument("--relink", action="append", default=[], metavar="NAME=TARGET",
                   help="force symlink NAME to point at TARGET (repeatable)")
    p.add_argument("--strict", action="store_true", help="exit 1 if anything dangles or still points into Termux")
    return p.parse_args()


def main():
    a = parse_args()
    log(f"⚙️ [flatten_l2s]: input={a.input} output={a.output}")
    relinks = dict(DEFAULT_RELINKS)
    for item in a.relink:
        k, _, v = item.partition("=")
        relinks[norm(k)] = v
    if os.path.abspath(a.input) == os.path.abspath(a.output):
        sys.exit("🛑 input and output must differ")

    tmpdir = tempfile.mkdtemp(prefix="flatten_l2s_")
    l2s_meta = {}      # './.l2s/x' -> TarInfo
    l2s_files = {}     # './.l2s/x' -> temp path (regular files only)
    l2s_hash = {}      # './.l2s/x' -> sha256
    file_hash = {}     # regular member name -> sha256 (only >= dedupe size)

    # ---- pass 1: index .l2s, save its file contents, hash big files ----------
    log("🚀 [pass 1]: indexing archive ...")
    n = 0
    with tarfile.open(a.input, "r|gz") as tin:
        for m in tin:
            n += 1
            name = norm(m.name)
            if is_l2s_member(name):
                l2s_meta[name] = m
                if m.isfile():
                    path = os.path.join(tmpdir, f"{len(l2s_files):06d}")
                    src = tin.extractfile(m)
                    d = hashlib.sha256()
                    with open(path, "wb") as out:
                        for chunk in iter(lambda: src.read(CHUNK), b""):
                            d.update(chunk)
                            out.write(chunk)
                    l2s_files[name] = path
                    l2s_hash[name] = d.hexdigest()
            elif m.isfile() and a.dedupe_min_size and m.size >= a.dedupe_min_size:
                file_hash[name] = sha256_of(tin.extractfile(m))
            if n % 5000 == 0:
                log(f"   ... {n} entries")
    log(f"✅ [pass 1]: {n} entries, {len(l2s_meta)} under .l2s ({len(l2s_files)} files), "
        f"{len(file_hash)} large files hashed")

    def resolve(key, depth=0):
        """Follow .l2s chains to a regular file inside the archive."""
        if key is None or depth > 16:
            return None
        m = l2s_meta.get(key)
        if m is None:
            return None
        if m.isfile():
            return key
        if m.issym():
            return resolve(l2s_key(m.linkname), depth + 1)
        return None

    # ---- pass 2: rewrite --------------------------------------------------------
    log("🚀 [pass 2]: writing flattened archive ...")
    stats = dict(flattened=0, l2s_hardlinks=0, deduped=0, deduped_bytes=0, relinked=0,
                 rerooted=0, dangling=0, dropped_l2s=0, termux_left=0)
    first_for_l2s = {}   # resolved .l2s file -> output name of its real copy
    first_for_hash = {}  # sha256 -> output name of the first real copy
    n = 0
    tmp_out = a.output + ".partial"
    with tarfile.open(a.input, "r|gz") as tin, \
            tarfile.open(tmp_out, "w:gz", compresslevel=9, format=tarfile.PAX_FORMAT) as tout:
        for m in tin:
            n += 1
            name = norm(m.name)
            if is_l2s_member(name):
                stats["dropped_l2s"] += 1
                continue
            ti = copy.copy(m)

            if m.issym():
                key = l2s_key(m.linkname)
                if key is not None:
                    real = resolve(key)
                    if real is None:
                        stats["dangling"] += 1
                        log(f"   ⚠️ dangling .l2s link dropped: {name} -> {m.linkname}")
                        continue
                    src_meta = l2s_meta[real]
                    if real in first_for_l2s:
                        ti.type, ti.linkname, ti.size = tarfile.LNKTYPE, first_for_l2s[real], 0
                        ti.mode = src_meta.mode
                        tout.addfile(ti)
                        stats["l2s_hardlinks"] += 1
                        continue
                    h = l2s_hash[real]
                    if a.dedupe_min_size and src_meta.size >= a.dedupe_min_size and h in first_for_hash:
                        ti.type, ti.linkname, ti.size = tarfile.LNKTYPE, first_for_hash[h], 0
                        ti.mode = src_meta.mode
                        tout.addfile(ti)
                        first_for_l2s[real] = first_for_hash[h]
                        stats["deduped"] += 1
                        stats["deduped_bytes"] += src_meta.size
                        continue
                    ti.type, ti.linkname = tarfile.REGTYPE, ""
                    ti.size, ti.mode, ti.mtime = src_meta.size, src_meta.mode, src_meta.mtime
                    with open(l2s_files[real], "rb") as f:
                        tout.addfile(ti, f)
                    first_for_l2s[real] = name
                    if a.dedupe_min_size and src_meta.size >= a.dedupe_min_size:
                        first_for_hash.setdefault(h, name)
                    stats["flattened"] += 1
                    continue
                if name in relinks and ti.linkname != relinks[name]:
                    log(f"   🔗 relink {name}: {ti.linkname} -> {relinks[name]}")
                    ti.linkname = relinks[name]
                    stats["relinked"] += 1
                mt = TERMUX_ROOTFS_RE.match(ti.linkname)
                if mt:
                    ti.linkname = mt.group(1) or "/"
                    stats["rerooted"] += 1
                if ti.linkname.startswith(TERMUX_PREFIX):
                    stats["termux_left"] += 1
                    log(f"   ⚠️ still points into Termux: {name} -> {ti.linkname}")
                tout.addfile(ti)
                continue

            if m.isfile():
                h = file_hash.get(name)
                if h is not None and h in first_for_hash:
                    ti.type, ti.linkname, ti.size = tarfile.LNKTYPE, first_for_hash[h], 0
                    tout.addfile(ti)
                    stats["deduped"] += 1
                    stats["deduped_bytes"] += m.size
                    continue
                if h is not None:
                    first_for_hash[h] = name
                tout.addfile(ti, tin.extractfile(m))
                continue

            if m.islnk():
                ti.linkname = norm(m.linkname)
            tout.addfile(ti)
            if n % 5000 == 0:
                log(f"   ... {n} entries")

    os.replace(tmp_out, a.output)
    for path in l2s_files.values():
        os.remove(path)
    os.rmdir(tmpdir)

    log(f"📦 [stats]: {stats}")
    log(f"   saved by dedupe: {stats['deduped_bytes'] / 1048576:.1f} MiB (uncompressed)")
    log(f"✅ [flatten_l2s]: wrote {a.output} ({os.path.getsize(a.output) / 1048576:.1f} MiB)")
    if a.strict and (stats["dangling"] or stats["termux_left"]):
        log("🛑 [flatten_l2s]: --strict and problems remain")
        return 1
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa: BLE001 - top-level report
        print(f"🛑 [flatten_l2s]: failed: {e}", file=sys.stderr)
        raise
