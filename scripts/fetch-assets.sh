#!/usr/bin/env bash
# =============================================================================
# 下载并组装 APP 资源：
#   app/src/main/assets/bootstrap.tar.gz  PRoot + loader + 依赖库
#   app/src/main/assets/alpine.tar.gz     Alpine minirootfs
#   app/src/main/assets/qemu.bin          静态 QEMU（tar.gz，保持压缩）
#
# 版本与校验和全部固定，CI 与本地结果一致。
# 用法：bash scripts/fetch-assets.sh
# 缓存目录：$CACHE_DIR（默认 <repo>/.cache）
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
CACHE="${CACHE_DIR:-$ROOT/.cache}"
TERMUX_REPO="https://packages.termux.dev/apt/termux-main"
ALPINE_REPO="https://dl-cdn.alpinelinux.org/alpine"
QEMU_URL="https://github.com/U4PLUS/qemu-android/releases/download/v9.2.3-r2/qemu-9.2.3-aarch64-android.tar.gz"

# --- 固定版本 ---------------------------------------------------------------
PROOT_VER="5.1.107.104"
PROOT_SHA="deecd14c8f2e05f2235d9edddc211ba288033091e10dbc06c0619a5af6f064db"
TALLOC_VER="2.5.0"
TALLOC_SHA="556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7"
SHMEM_VER="0.7"
SHMEM_SHA="0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6"
ALPINE_VER="3.25.0"
ALPINE_SHA="d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672"

mkdir -p "$ASSETS" "$CACHE"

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

fetch "$TERMUX_REPO/pool/main/p/proot/proot_${PROOT_VER}_aarch64.deb" \
      "$CACHE/proot.deb" "$PROOT_SHA"
fetch "$TERMUX_REPO/pool/main/libt/libtalloc/libtalloc_${TALLOC_VER}_aarch64.deb" \
      "$CACHE/libtalloc.deb" "$TALLOC_SHA"
fetch "$TERMUX_REPO/pool/main/liba/libandroid-shmem/libandroid-shmem_${SHMEM_VER}_aarch64.deb" \
      "$CACHE/libandroid-shmem.deb" "$SHMEM_SHA"

rm -rf "$CACHE/root"
extract_deb "$CACHE/proot.deb" "$CACHE/root"
extract_deb "$CACHE/libtalloc.deb" "$CACHE/root"
extract_deb "$CACHE/libandroid-shmem.deb" "$CACHE/root"

U="$CACHE/root/data/data/com.termux/files/usr"
BOOT="$CACHE/bootstrap"
rm -rf "$BOOT"
mkdir -p "$BOOT/bin" "$BOOT/libexec/proot" "$BOOT/lib"
cp "$U/bin/proot" "$BOOT/bin/proot"
cp "$U/libexec/proot/loader" "$BOOT/libexec/proot/loader"
cp "$U/lib/libtalloc.so.2.5.0" "$BOOT/lib/libtalloc.so.2.5.0"
ln -sf libtalloc.so.2.5.0 "$BOOT/lib/libtalloc.so.2"
cp "$U/lib/libandroid-shmem.so" "$BOOT/lib/libandroid-shmem.so"
chmod 755 "$BOOT/bin/proot" "$BOOT/libexec/proot/loader"

echo "==> pack bootstrap.tar.gz"
tar -czf "$ASSETS/bootstrap.tar.gz" -C "$BOOT" .

echo "==> download alpine rootfs"
fetch "$ALPINE_REPO/v3.25/releases/aarch64/alpine-minirootfs-${ALPINE_VER}-aarch64.tar.gz" \
      "$ASSETS/alpine.tar.gz" "$ALPINE_SHA"

# --- QEMU（静态 aarch64 构建，来自 qemu-android 的 Release） -----------------
# 结构校验代替固定 sha256：既确认是完整包，也保证固件没被漏掉（0.1 的 v9.2.3
# 曾经因为 build/pc-bios 是空目录而缺少 bios-256k.bin）。
QEMU_TGZ="$CACHE/qemu.tar.gz"
for attempt in 1 2 3 4 5; do
    if [ ! -f "$QEMU_TGZ" ]; then
        echo "==> download qemu (attempt $attempt)"
        if curl -fsSL --retry 4 --retry-delay 2 -o "$QEMU_TGZ.part" "$QEMU_URL"; then
            mv "$QEMU_TGZ.part" "$QEMU_TGZ"
        else
            rm -f "$QEMU_TGZ.part"
            sleep 3
        fi
    fi
    [ -f "$QEMU_TGZ" ] && break
done
[ -f "$QEMU_TGZ" ] || { echo "ERROR: qemu download failed" >&2; exit 1; }
# Extract instead of `tar -t | grep -q`: under `set -o pipefail`, grep quitting on
# the first match sends SIGPIPE to tar and the pipeline fails even when the entry
# exists (this is what broke the first 0.1.5 build).
QEMU_CHECK="$CACHE/qemu-check"
rm -rf "$QEMU_CHECK"
mkdir -p "$QEMU_CHECK"
tar -xzf "$QEMU_TGZ" -C "$QEMU_CHECK"
[ -f "$QEMU_CHECK/bin/qemu-system-x86_64" ] \
    || { echo "ERROR: qemu archive lacks bin/qemu-system-x86_64" >&2; exit 1; }
[ -f "$QEMU_CHECK/share/qemu/bios-256k.bin" ] \
    || { echo "ERROR: qemu archive lacks SeaBIOS (share/qemu/bios-256k.bin)" >&2; exit 1; }
rm -rf "$QEMU_CHECK"
cp "$QEMU_TGZ" "$ASSETS/qemu.bin"

ls -lh "$ASSETS"
