#!/data/data/com.termux/files/usr/bin/bash
# Add Node 22 + npm to the existing Debian rootfs, then re-pack.
# Claude Code is not added here: the app installs it from npm on its first start.
set -u
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
OUT=/sdcard/Download/codenest-out
LOG="$OUT/addnode.log"
DISTRO=debian
NODE_VER=22.20.0

say(){ echo "[codenest+node] $*"; }
mkdir -p "$OUT" 2>/dev/null || { echo "Cannot write $OUT — run: termux-setup-storage"; exit 3; }
exec > >(tee "$LOG") 2>&1
say "===== start $(date) ====="

command -v proot-distro >/dev/null || { say "proot-distro missing"; exit 1; }
proot-distro login "$DISTRO" -- true >/dev/null 2>&1 || { say "debian not installed"; exit 1; }

# discover rootfs path
proot-distro login "$DISTRO" -- bash -c 'touch /.cn_marker' 2>/dev/null
RFS=$(find "$PREFIX" -maxdepth 9 -name .cn_marker 2>/dev/null | head -1); RFS=${RFS%/.cn_marker}
[ -n "$RFS" ] && [ -d "$RFS" ] || { say "rootfs not found"; exit 1; }
rm -f "$RFS/.cn_marker" 2>/dev/null
say "RFS=$RFS"

say "installing Node $NODE_VER inside debian (needs internet) ..."
proot-distro login "$DISTRO" -- bash -lc "
  set -e
  export DEBIAN_FRONTEND=noninteractive
  if [ ! -x /opt/node/bin/node ]; then
    cd /tmp
    curl -fL -o node.tgz https://nodejs.org/dist/v${NODE_VER}/node-v${NODE_VER}-linux-arm64.tar.gz
    rm -rf /opt/node; mkdir -p /opt/node
    tar -xzf node.tgz -C /opt/node --strip-components=1
    rm -f node.tgz
  fi
  ln -sf /opt/node/bin/node /usr/local/bin/node
  ln -sf /opt/node/bin/npm  /usr/local/bin/npm
  ln -sf /opt/node/bin/npx  /usr/local/bin/npx
  export PATH=/opt/node/bin:\$PATH
  echo node=\$(node --version) npm=\$(npm --version)
" || { say "install inside debian FAILED"; exit 1; }

# sanity: verify binaries exist in the rootfs tree
say "verify in rootfs tree:"
ls -la "$RFS/opt/node/bin/node" 2>&1 | sed 's/^/  /'

say "re-packing rootfs tar (big step) ..."
rm -f "$OUT/rootfs.tar.gz"
tar --numeric-owner -C "$RFS" -czf "$OUT/rootfs.tar.gz" . || { say "TAR FAILED"; exit 1; }

{
  echo "codenest+node DONE $(date)"
  echo "node: v$NODE_VER"
  echo "rootfs.tar.gz: $(du -h "$OUT/rootfs.tar.gz" | cut -f1)"
} | tee "$OUT/DONE_NODE.txt"
say "===== ALL DONE ====="
