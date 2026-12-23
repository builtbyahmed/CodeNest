#!/data/data/com.termux/files/usr/bin/bash
# CodeNest Stage 1 builder — runs ONCE inside Termux.
# Produces, on /sdcard/Download/codenest-out/:
#   rootfs.tar.gz      Debian arm64 + Node + code-server (offline-ready)
#   proot/             proot runtime files for embedding in the APK
#   build.log          full log    DONE.txt  final marker with sizes
set -u
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
OUT=/sdcard/Download/codenest-out
LOG="$OUT/build.log"
CS_VER=4.141.0
DISTRO=debian
RFS="$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO"

say(){ echo "[codenest] $*"; }
mkdir -p "$OUT" 2>/dev/null || { echo "Cannot write $OUT — run: termux-setup-storage (tap Allow), then re-run."; exit 3; }
exec > >(tee -a "$LOG") 2>&1
say "===== build start $(date) ====="

# 0) storage sanity
if [ ! -d /sdcard/Download ]; then say "No /sdcard access. Run termux-setup-storage and allow, then re-run."; exit 3; fi

# 1) proot-distro
say "installing proot-distro ..."
yes | pkg install -y proot-distro tar >/dev/null 2>&1 || pkg install -y proot-distro tar
command -v proot-distro >/dev/null || { say "proot-distro install FAILED (need internet)."; exit 1; }

# 2) debian rootfs (ask proot-distro itself; don't guess the path)
if proot-distro login "$DISTRO" -- true >/dev/null 2>&1; then
  say "debian already installed, reusing."
else
  say "installing debian rootfs (downloads ~80MB) ..."
  proot-distro install "$DISTRO" || { say "debian install FAILED."; exit 1; }
fi
# discover the rootfs path dynamically (layout varies by proot-distro version)
proot-distro login "$DISTRO" -- bash -c 'touch /.codenest_root_marker' 2>/dev/null
RFS=$(find "$PREFIX" -maxdepth 9 -name .codenest_root_marker 2>/dev/null | head -1)
RFS=${RFS%/.codenest_root_marker}
say "discovered RFS=$RFS"
[ -n "$RFS" ] && [ -d "$RFS" ] || { say "ERROR: could not locate debian rootfs under \$PREFIX."; exit 1; }
rm -f "$RFS/.codenest_root_marker" 2>/dev/null || true

# 3) inside debian: node + code-server (standalone bundles its own node)
say "installing code-server $CS_VER inside debian (downloads ~110MB) ..."
proot-distro login "$DISTRO" -- bash -lc "
  set -e
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -y
  apt-get install -y curl ca-certificates tar gzip git >/dev/null
  mkdir -p /opt
  if [ ! -x /opt/code-server/bin/code-server ]; then
    cd /tmp
    curl -fL -o cs.tgz https://github.com/coder/code-server/releases/download/v${CS_VER}/code-server-${CS_VER}-linux-arm64.tar.gz
    rm -rf /opt/code-server
    mkdir -p /opt/code-server
    tar -xzf cs.tgz -C /opt/code-server --strip-components=1
    rm -f cs.tgz
  fi
  /opt/code-server/bin/code-server --version
  echo 'node:'; /opt/code-server/lib/node --version 2>/dev/null || true
  git --version
" || { say "code-server install inside debian FAILED."; exit 1; }

# 4) launch test (offline-style: bind loopback, no auth), then confirm it serves
say "launch test ..."
proot-distro login "$DISTRO" -- bash -lc '
  set -e
  export HOME=/root
  nohup /opt/code-server/bin/code-server --bind-addr 127.0.0.1:18088 --auth none --disable-telemetry >/tmp/cs.out 2>&1 &
  CSPID=$!
  for i in $(seq 1 25); do
    if curl -sf http://127.0.0.1:18088/healthz >/dev/null 2>&1 || curl -sf http://127.0.0.1:18088/ >/dev/null 2>&1; then
      echo LAUNCH_OK; break; fi
    sleep 1
  done
  kill $CSPID 2>/dev/null || true
  tail -n 3 /tmp/cs.out || true
' | tee "$OUT/launchtest.txt"
grep -q LAUNCH_OK "$OUT/launchtest.txt" || { say "LAUNCH TEST FAILED — see log."; exit 1; }
say "launch test OK."

# 5) write a default startup script into the rootfs for the app to call
cat > "$RFS/opt/start.sh" <<'EOS'
#!/bin/bash
export HOME=/root
export SHELL=/bin/bash
export LANG=C.UTF-8
cd /root
exec /opt/code-server/bin/code-server \
  --bind-addr 127.0.0.1:${CODENEST_PORT:-18088} \
  --auth none --disable-telemetry --disable-update-check /root
EOS
chmod +x "$RFS/opt/start.sh"

# 6) collect proot runtime for the APK
say "collecting proot runtime ..."
mkdir -p "$OUT/proot"
cp -f "$PREFIX/bin/proot" "$OUT/proot/proot" 2>/dev/null
cp -f "$PREFIX/libexec/proot/loader" "$OUT/proot/loader" 2>/dev/null || true
cp -f "$PREFIX/libexec/proot/loader32" "$OUT/proot/loader32" 2>/dev/null || true
cp -f "$PREFIX/lib/libtalloc.so.2" "$OUT/proot/libtalloc.so.2" 2>/dev/null || true
( cd "$PREFIX" && proot --version 2>&1 | head -2 ) > "$OUT/proot/proot-version.txt" 2>&1 || true

# 7) pack the rootfs
say "packing rootfs tar (this is the big step) ..."
rm -f "$OUT/rootfs.tar.gz"
tar --numeric-owner -C "$RFS" -czf "$OUT/rootfs.tar.gz" . || { say "TAR FAILED."; exit 1; }

# 8) done marker
{
  echo "codenest stage1 DONE $(date)"
  echo "code-server: $CS_VER   distro: $DISTRO"
  echo "rootfs.tar.gz: $(du -h "$OUT/rootfs.tar.gz" | cut -f1)"
  echo "proot files:"; ls -la "$OUT/proot"
} | tee "$OUT/DONE.txt"
say "===== ALL DONE — artifacts in $OUT ====="
