#!/usr/bin/env python3
"""
slim_rootfs.py - last step before an image ships: drop what must not be in it.

Removes from the Linux image (rootfs.img, gzip bytes):
  - Claude Code: Anthropic's own software. The app installs it from Anthropic's npm
    package on the first start, as it does with the other agents.
  - the package cache, logs and server password left behind by building the image.

It also reads every remaining file and reports the ones that contain one of the
--scan words (names, e-mail addresses, computer names...), so nothing personal ships.

    python slim_rootfs.py IN.img OUT.img --scan "word1,word2"
"""
import argparse
import re
import sys
import tarfile

DROP = (
    "opt/node/lib/node_modules/@anthropic-ai", "opt/node/bin/claude", "usr/local/bin/claude",
    "root/.npm", "root/.claude", "root/.claude.json", "root/.bash_history", "root/.cache",
    "root/.config/code-server/config.yaml", "root/.local/share/code-server/coder-logs",
    "tmp/", "var/tmp/", "var/cache/apt/archives/", "etc/machine-id", "var/lib/dbus/machine-id",
)
SECRETS = rb"BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY|ghp_[A-Za-z0-9]{36}|sk-ant-[a-z0-9]{4,}-[A-Za-z0-9_-]{20}|ya29\.[A-Za-z0-9_-]{20}|AIza[0-9A-Za-z_-]{35}"


def clean(name):
    return name[2:] if name.startswith("./") else name


def dropped(name):
    for d in DROP:
        if d.endswith("/"):
            if name.startswith(d) and name != d:
                return True
        elif name == d or name.startswith(d + "/"):
            return True
    return False


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("src")
    p.add_argument("dst")
    p.add_argument("--scan", default="", help="comma-separated words to look for (case does not matter)")
    p.add_argument("--level", type=int, default=9)
    a = p.parse_args()
    words = [re.escape(w.strip().encode()) for w in a.scan.split(",") if w.strip()]
    found = re.compile(b"|".join(words + [SECRETS]), re.I if words else 0)
    kept, gone, gone_bytes, hits, lost = 0, 0, 0, 0, []
    names = set()
    with tarfile.open(a.src, "r|gz", bufsize=1 << 20) as src, \
            tarfile.open(a.dst, "w:gz", compresslevel=a.level, format=tarfile.PAX_FORMAT) as dst:
        for m in src:
            name = clean(m.name)
            if dropped(name):
                gone += 1
                gone_bytes += m.size
                continue
            m.uid = m.gid = 0
            m.uname = m.gname = "root"
            if m.islnk() and clean(m.linkname) not in names:
                lost.append(f"{name} -> {m.linkname}")
            names.add(name)
            if m.isreg():
                data = src.extractfile(m).read()
                got = sorted({x.group(0)[:60] for x in found.finditer(data)})
                if got:
                    hits += 1
                    print(f"SCAN {name}: {got[:4]}", flush=True)
                import io
                dst.addfile(m, io.BytesIO(data))
            else:
                dst.addfile(m)
            kept += 1
    print(f"kept {kept} entries, dropped {gone} ({gone_bytes / 1e6:.0f} MB), files with scan hits: {hits}")
    if lost:
        print("ERROR hard links whose file was dropped:\n  " + "\n  ".join(lost))
        sys.exit(1)


if __name__ == "__main__":
    main()
