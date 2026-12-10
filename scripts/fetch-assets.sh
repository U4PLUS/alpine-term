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

PROOT_VER=5.1.107.104
PROOT_SHA=deecd14c8f2e05f2235d9edddc211ba288033091e10dbc06c0619a5af6f064db
TALLOC_VER=2.5.0
TALLOC_SHA=556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7
SHMEM_VER=0.7
SHMEM_SHA=0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6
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

fetch_proot() {
    local assets="$ROOT/app/src/proot/assets"
    mkdir -p "$assets"

    fetch "$TERMUX_REPO/pool/main/p/proot/proot_${PROOT_VER}_aarch64.deb" \
        "$CACHE/proot.deb" "$PROOT_SHA"
    fetch "$TERMUX_REPO/pool/main/libt/libtalloc/libtalloc_${TALLOC_VER}_aarch64.deb" \
        "$CACHE/libtalloc.deb" "$TALLOC_SHA"
    fetch "$TERMUX_REPO/pool/main/liba/libandroid-shmem/libandroid-shmem_${SHMEM_VER}_aarch64.deb" \
        "$CACHE/libandroid-shmem.deb" "$SHMEM_SHA"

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
