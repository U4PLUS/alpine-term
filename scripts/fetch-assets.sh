#!/usr/bin/env bash
# Fetches the payload for each app flavor:
#   app/src/proot/assets/bootstrap.tar.gz  PRoot + loader + libs (Termux packages)
#   app/src/proot/assets/alpine.tar.gz     Alpine minirootfs
#   app/src/qemu/assets/qemu.bin           static QEMU 11.1.4 (gzipped tar)
#
# Usage: scripts/fetch-assets.sh [proot|qemu|all]      (default: all)
# The two flavors are independent APKs, so neither ships the other's assets.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-all}"
CACHE="${CACHE_DIR:-$ROOT/.cache}"
TERMUX_REPO="https://packages.termux.dev/apt/termux-main"
ALPINE_REPO="https://dl-cdn.alpinelinux.org/alpine"
QEMU_URL="https://github.com/U4PLUS/qemu-android/releases/download/v11.1.4/qemu-11.1.4-aarch64-android.tar.gz"

ALPINE_VER=3.25.0
ALPINE_SHA=d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672

mkdir -p "$CACHE"

fetch() { # url dest sha256
    local url="$1" dest="$2" sha="$3"
    if [ ! -f "$dest" ]; then
        echo "==> download $(basename "$dest")"
        curl -fsSL --retry 4 --retry-delay 2 -o "$dest.part" "$url"
        mv "$dest.part" "$dest"
    fi
    echo "$sha  $dest" | sha256sum -c - >/dev/null
}

extract_deb() { # deb destdir
    local deb="$1" dir="$2"
    mkdir -p "$dir"
    if command -v dpkg-deb >/dev/null 2>&1; then
        dpkg-deb -x "$deb" "$dir"
    else
        ( cd "$dir" && ar x "$deb" && tar -xf data.tar.* )
    fi
}

# Termux drops old builds from its pool as soon as a package is rebuilt, so a
# hardcoded .deb URL starts returning 404 within weeks (proot 5.1.107.104 is
# already gone). Read the current filename and checksum from the repo index.
termux_index() { # [refresh]
    local idx="$CACHE/Packages.gz"
    if [ "${1:-}" = refresh ] || [ ! -s "$idx" ]; then
        echo "==> fetch Termux package index"
        curl -fsSL --retry 4 --retry-delay 2 \
            "$TERMUX_REPO/dists/stable/main/binary-aarch64/Packages.gz" -o "$idx.part"
        mv "$idx.part" "$idx"
    fi
    # Decompress once: `gzip -dc | awk` would trip pipefail whenever awk exits
    # early (SIGPIPE -> exit 141).
    gzip -dc "$idx" > "$CACHE/Packages.txt"
}

fetch_termux_pkg() { # package dest [retried]
    local pkg="$1" dest="$2" line fname sha ver
    termux_index
    line=$(awk -v p="$pkg" '
        /^Package: / { cur = $2 }
        cur == p && /^Version: / { ver = $2 }
        cur == p && /^Filename: / { fn = $2 }
        cur == p && /^SHA256: / { sha = $2 }
        cur == p && /^$/ && fn != "" { print fn, sha, ver; exit }' "$CACHE/Packages.txt")
    if [ -z "$line" ]; then
        echo "ERROR: $pkg not found in the Termux index" >&2
        exit 1
    fi
    fname=$(echo "$line" | cut -d' ' -f1)
    sha=$(echo "$line" | cut -d' ' -f2)
    ver=$(echo "$line" | cut -d' ' -f3)
    if [ ! -f "$dest" ]; then
        echo "==> download $pkg $ver"
        if ! curl -fsSL --retry 4 --retry-delay 2 -o "$dest.part" "$TERMUX_REPO/$fname"; then
            # The cached index may name a build that has just been replaced.
            [ "${3:-}" = retried ] && exit 1
            rm -f "$dest.part" "$CACHE/Packages.gz"
            fetch_termux_pkg "$pkg" "$dest" retried
            return
        fi
        mv "$dest.part" "$dest"
    fi
    echo "$sha  $dest" | sha256sum -c - >/dev/null
}

fetch_proot() {
    local assets="$ROOT/app/src/proot/assets"
    mkdir -p "$assets"

    fetch_termux_pkg proot "$CACHE/proot.deb"
    fetch_termux_pkg libtalloc "$CACHE/libtalloc.deb"
    fetch_termux_pkg libandroid-shmem "$CACHE/libandroid-shmem.deb"

    rm -rf "$CACHE/root"
    for deb in proot libtalloc libandroid-shmem; do
        extract_deb "$CACHE/$deb.deb" "$CACHE/root"
    done

    local usr="$CACHE/root/data/data/com.termux/files/usr"
    local boot="$CACHE/bootstrap"
    rm -rf "$boot"
    mkdir -p "$boot/bin" "$boot/libexec/proot" "$boot/lib"
    cp "$usr/bin/proot" "$boot/bin/proot"
    cp "$usr/libexec/proot/loader" "$boot/libexec/proot/loader"
    cp "$usr/lib/libtalloc.so.2.5.0" "$boot/lib/libtalloc.so.2.5.0"
    ln -sf libtalloc.so.2.5.0 "$boot/lib/libtalloc.so.2"
    cp "$usr/lib/libandroid-shmem.so" "$boot/lib/libandroid-shmem.so"
    chmod 755 "$boot/bin/proot" "$boot/libexec/proot/loader"
    tar -czf "$assets/bootstrap.tar.gz" -C "$boot" .

    fetch "$ALPINE_REPO/v3.25/releases/aarch64/alpine-minirootfs-${ALPINE_VER}-aarch64.tar.gz" \
        "$assets/alpine.tar.gz" "$ALPINE_SHA"
}

fetch_qemu() {
    local assets="$ROOT/app/src/qemu/assets"
    mkdir -p "$assets"

    local tgz="$CACHE/qemu.tar.gz"
    if [ ! -f "$tgz" ]; then
        local ok=0
        for attempt in 1 2 3 4 5; do
            echo "==> download qemu (attempt $attempt)"
            if curl -fsSL --connect-timeout 20 --max-time 900 -o "$tgz.part" "$QEMU_URL"; then
                mv "$tgz.part" "$tgz"
                ok=1
                break
            fi
            rm -f "$tgz.part"
            sleep 3
        done
        [ "$ok" = 1 ] || { echo "ERROR: qemu download failed" >&2; exit 1; }
    fi

    # Sanity check the archive layout. Do NOT use `tar -t | grep -q`: with pipefail the
    # consumer exits early, tar dies of SIGPIPE and the pipeline reports failure even
    # though the file is fine.
    local check="$CACHE/qemu-check"
    rm -rf "$check"
    mkdir -p "$check"
    tar -xzf "$tgz" -C "$check"
    [ -f "$check/bin/qemu-system-x86_64" ] || { echo "ERROR: qemu binary missing" >&2; exit 1; }
    [ -f "$check/share/qemu/bios-256k.bin" ] || { echo "ERROR: qemu firmware missing" >&2; exit 1; }
    rm -rf "$check"

    cp "$tgz" "$assets/qemu.bin"
}

case "$MODE" in
    proot) fetch_proot ;;
    qemu)  fetch_qemu ;;
    all)   fetch_proot; fetch_qemu ;;
    *) echo "usage: $0 [proot|qemu|all]" >&2; exit 2 ;;
esac

echo "==> assets"
ls -lh "$ROOT"/app/src/*/assets 2>/dev/null || true
