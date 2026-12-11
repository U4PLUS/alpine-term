#!/usr/bin/env bash
# Fetches the payload for each app flavor:
#   app/src/proot/assets/bootstrap.tar.gz  PRoot + loader + libs (Termux packages)
#   app/src/proot/assets/alpine.tar.gz     Alpine minirootfs
#   app/src/qemu/assets/qemu.bin           static QEMU 11.1.4 (gzipped tar)
#   app/src/qemu64/assets/{qemu.bin,vmlinuz.bin,initramfs.bin,rootfs.bin}
#                                          aarch64 guest: emulator, kernel, initramfs
#                                          and a ready-to-boot ext4 root image
#
# Usage: scripts/fetch-assets.sh [proot|qemu|qemu64|all]      (default: all)
# The two flavors are independent APKs, so neither ships the other's assets.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-all}"
CACHE="${CACHE_DIR:-$ROOT/.cache}"
TERMUX_REPO="https://packages.termux.dev/apt/termux-main"
ALPINE_REPO="https://dl-cdn.alpinelinux.org/alpine"
TUNA_BASE="https://mirrors.tuna.tsinghua.edu.cn/alpine"
QEMU_URL="https://github.com/U4PLUS/qemu-android/releases/download/v11.1.4-r2/qemu-11.1.4-aarch64-android.tar.gz"
# aarch64-softmmu build: -M virt only, no firmware blobs in the tarball.
QEMU_A64_URL="https://github.com/U4PLUS/qemu-android/releases/download/v11.1.4-arm64/qemu-11.1.4-aarch64-guest.tar.gz"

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

# The aarch64 flavor needs three things the ISO offered before: a kernel, an
# initramfs that can mount the root filesystem, and the root filesystem itself.
# Building the ext4 image here (and not on the phone) keeps the file ownership
# right: mke2fs -d copies uid/gid from the tree, which an app process cannot set.
fetch_qemu64() {
    local assets="$ROOT/app/src/qemu64/assets"
    mkdir -p "$assets"
    for tool in mke2fs gzip tar cpio; do
        command -v "$tool" >/dev/null 2>&1 || {
            echo "ERROR: $tool not found (apt-get install e2fsprogs cpio)" >&2
            exit 1
        }
    done

    local tgz="$CACHE/qemu-a64.tar.gz"
    if [ ! -f "$tgz" ]; then
        local ok=0
        for attempt in 1 2 3 4 5; do
            echo "==> download qemu (aarch64, attempt $attempt)"
            if curl -fsSL --connect-timeout 20 --max-time 900 -o "$tgz.part" "$QEMU_A64_URL"; then
                mv "$tgz.part" "$tgz"
                ok=1
                break
            fi
            rm -f "$tgz.part"
            sleep 3
        done
        [ "$ok" = 1 ] || { echo "ERROR: qemu aarch64 download failed" >&2; exit 1; }
    fi
    local check="$CACHE/qemu-a64-check"
    rm -rf "$check"
    mkdir -p "$check"
    tar -xzf "$tgz" -C "$check"
    [ -f "$check/bin/qemu-system-aarch64" ] || { echo "ERROR: qemu-system-aarch64 missing" >&2; exit 1; }
    [ -f "$check/bin/qemu-img" ] || { echo "ERROR: qemu-img missing" >&2; exit 1; }
    rm -rf "$check"
    cp "$tgz" "$assets/qemu.bin"

    # Kernel and initramfs come from the SAME linux-virt apk. The netboot
    # initramfs ships modules for an older kernel and carries no ext4 at all, so
    # it cannot mount our root image; a tiny initramfs of our own (static busybox
    # plus the five modules ext4 needs) is 8 MB smaller and cannot drift.
    local idx="$CACHE/APKINDEX-v325-aarch64.txt"
    if [ ! -s "$idx" ]; then
        echo "==> download aarch64 APKINDEX"
        curl -fsSL --retry 4 -o "$CACHE/APKINDEX-a64.tar.gz" \
            "$ALPINE_REPO/v3.25/main/aarch64/APKINDEX.tar.gz"
        tar -xzf "$CACHE/APKINDEX-a64.tar.gz" -C "$CACHE" APKINDEX
        mv "$CACHE/APKINDEX" "$idx"
    fi
    pkg_ver() {
        awk -v p="$1" '$0 == "P:" p { f = 1 } f && /^V:/ { sub(/^V:/, ""); print; exit }' "$idx"
    }
    local lv_ver bb_ver
    lv_ver="$(pkg_ver linux-virt)"
    bb_ver="$(pkg_ver busybox-static)"
    if [ -z "$lv_ver" ] || [ -z "$bb_ver" ]; then
        echo "ERROR: cannot resolve linux-virt/busybox-static from APKINDEX" >&2
        rm -f "$idx"
        exit 1
    fi
    echo "==> linux-virt $lv_ver, busybox-static $bb_ver"

    local lv="$CACHE/linux-virt-$lv_ver.apk" lvdir="$CACHE/linux-virt-extract"
    if [ ! -s "$lv" ]; then
        curl -fsSL --retry 4 --retry-delay 3 -o "$lv.part" \
            "$ALPINE_REPO/v3.25/main/aarch64/linux-virt-$lv_ver.apk"
        mv "$lv.part" "$lv"
    fi
    if [ ! -f "$lvdir/boot/vmlinuz-virt" ]; then
        rm -rf "$lvdir"
        mkdir -p "$lvdir"
        # apk v2 is a concatenation of gzip streams (signature, control, data);
        # --ignore-zeros lets GNU tar walk past the control archive.
        gzip -dc "$lv" | tar -x --ignore-zeros -C "$lvdir" 2>/dev/null
    fi
    local kver
    kver="$(ls "$lvdir/lib/modules")"
    if [ -z "$kver" ] || [ ! -f "$lvdir/boot/vmlinuz-virt" ]; then
        echo "ERROR: unexpected linux-virt apk layout" >&2
        exit 1
    fi
    cp "$lvdir/boot/vmlinuz-virt" "$assets/vmlinuz.bin"

    local bb="$CACHE/busybox-static-$bb_ver.apk" bbdir="$CACHE/busybox-static-extract"
    if [ ! -s "$bb" ]; then
        curl -fsSL --retry 4 --retry-delay 3 -o "$bb.part" \
            "$ALPINE_REPO/v3.25/main/aarch64/busybox-static-$bb_ver.apk"
        mv "$bb.part" "$bb"
    fi
    if [ ! -f "$bbdir/bin/busybox.static" ]; then
        rm -rf "$bbdir"
        mkdir -p "$bbdir"
        gzip -dc "$bb" | tar -x --ignore-zeros -C "$bbdir" 2>/dev/null
    fi
    [ -f "$bbdir/bin/busybox.static" ] || { echo "ERROR: busybox.static missing" >&2; exit 1; }

    local tree="$CACHE/initramfs-a64"
    rm -rf "$tree"
    mkdir -p "$tree/bin" "$tree/dev" "$tree/proc" "$tree/sys" "$tree/newroot" \
        "$tree/lib/modules/$kver"
    cp "$bbdir/bin/busybox.static" "$tree/bin/busybox"
    chmod 755 "$tree/bin/busybox"
    # Flat layout: the kernel does not care where a .ko sits, only the order of
    # insmod (virtio_blk first, then ext4 and its three dependencies).
    for m in virtio_blk crc16 mbcache jbd2 ext4; do
        local ko
        ko="$(find "$lvdir/lib/modules/$kver" -name "$m.ko.gz" -print -quit)"
        [ -n "$ko" ] || { echo "ERROR: module $m missing from linux-virt apk" >&2; exit 1; }
        gzip -dc "$ko" > "$tree/lib/modules/$kver/$m.ko"
    done
    cat > "$tree/init" <<EOF
#!/bin/busybox sh
# Minimal init: bring up devtmpfs, load the modules ext4 needs, mount the ext4
# root image on /dev/vda and hand over to the real init.
export PATH=/bin:/sbin
/bin/busybox --install -s /bin
mount -t proc proc /proc
mount -t sysfs sysfs /sys
mount -t devtmpfs devtmpfs /dev
for m in virtio_blk crc16 mbcache jbd2 ext4; do
    insmod "/lib/modules/$kver/\$m.ko" 2>/dev/null
done
n=0
while [ ! -b /dev/vda ] && [ \$n -lt 50 ]; do n=\$((n + 1)); sleep 0.2; done
if ! mount -t ext4 -o rw /dev/vda /newroot; then
    echo "rootfs: cannot mount /dev/vda"
    exec /bin/sh
fi
mount --move /dev /newroot/dev
mount --move /proc /newroot/proc
mount --move /sys /newroot/sys
exec switch_root /newroot /sbin/init
EOF
    chmod 755 "$tree/init"
    echo "==> pack initramfs ($kver)"
    ( cd "$tree" && find . -print | cpio -o -H newc --quiet 2>/dev/null | gzip -9 ) \
        > "$assets/initramfs.bin"
    [ "$(wc -c < "$assets/initramfs.bin")" -gt 200000 ] || {
        echo "ERROR: initramfs.bin looks truncated" >&2
        exit 1
    }

    local gz="$CACHE/rootfs-$ALPINE_VER.ext4.gz"
    if [ ! -s "$gz" ]; then
        fetch "$ALPINE_REPO/v3.25/releases/aarch64/alpine-minirootfs-${ALPINE_VER}-aarch64.tar.gz" \
            "$CACHE/alpine-aarch64.tar.gz" "$ALPINE_SHA"
        # mke2fs -d has to chown the tree, so this part runs as root on CI.
        local sudo=""
        [ "$(id -u)" -ne 0 ] && sudo="sudo"
        local rootdir="$CACHE/rootfs-tree" raw="$CACHE/rootfs.ext4"
        rm -rf "$rootdir"
        mkdir -p "$rootdir"
        $sudo tar -xzf "$CACHE/alpine-aarch64.tar.gz" -C "$rootdir"
        # The minirootfs is 16 packages of busybox and apk: no openrc, no
        # /etc/init.d at all, so nothing would configure the network or the
        # hostname and apk would fail with "DNS: transient error". Boot it with a
        # /etc/inittab that runs one small script instead of /sbin/openrc.
        $sudo sh -c "printf '%s\n' \
            '::sysinit:/etc/init.d/boot.sh' \
            'ttyAMA0::respawn:/sbin/getty -L 115200 ttyAMA0 vt100' \
            > '$rootdir/etc/inittab'"
        # The minirootfs has no /etc/init.d directory at all.
        $sudo mkdir -p "$rootdir/etc/init.d"
        $sudo sh -c "printf '%s\n' \
            '#!/bin/sh' \
            'mount -t proc proc /proc 2>/dev/null' \
            'mount -t sysfs sysfs /sys 2>/dev/null' \
            'mkdir -p /dev/pts && mount -t devpts devpts /dev/pts 2>/dev/null' \
            'hostname \"\$(cat /etc/hostname 2>/dev/null || echo localhost)\"' \
            '# slirp user-mode networking is always 10.0.2.15/24 via 10.0.2.2.' \
            'busybox ip link set lo up 2>/dev/null' \
            'busybox ip link set eth0 up 2>/dev/null' \
            'busybox ip addr add 10.0.2.15/24 dev eth0 2>/dev/null' \
            'busybox ip route add default via 10.0.2.2 2>/dev/null' \
            'printf \"nameserver 10.0.2.3\\n\" > /etc/resolv.conf' \
            > '$rootdir/etc/init.d/boot.sh'"
        $sudo chmod 755 "$rootdir/etc/init.d/boot.sh"
        # The app grows the image to the configured size, so the guest needs
        # resize2fs to claim the extra space. apk.static runs on the x86 runner and
        # installs foreign-arch packages without executing their scripts.
        local apkstatic="$CACHE/apk.static"
        if [ ! -x "$apkstatic" ]; then
            if [ ! -s "$CACHE/APKINDEX-v325-x86_64.txt" ]; then
                curl -fsSL --retry 4 -o "$CACHE/APKINDEX-x86.tar.gz" \
                    "$ALPINE_REPO/v3.25/main/x86_64/APKINDEX.tar.gz"
                tar -xzf "$CACHE/APKINDEX-x86.tar.gz" -C "$CACHE" APKINDEX
                mv "$CACHE/APKINDEX" "$CACHE/APKINDEX-v325-x86_64.txt"
            fi
            local apkv
            apkv="$(awk '$0 == "P:apk-tools-static" { f = 1 } f && /^V:/ { sub(/^V:/, ""); print; exit }' \
                "$CACHE/APKINDEX-v325-x86_64.txt")"
            [ -n "$apkv" ] && curl -fsSL --retry 4 -o "$CACHE/apk-tools-static.apk" \
                "$ALPINE_REPO/v3.25/main/x86_64/apk-tools-static-$apkv.apk" || true
            if [ -s "$CACHE/apk-tools-static.apk" ]; then
                rm -rf "$CACHE/apkstatic" && mkdir -p "$CACHE/apkstatic"
                tar -xzf "$CACHE/apk-tools-static.apk" -C "$CACHE/apkstatic" sbin/apk.static 2>/dev/null && \
                    cp "$CACHE/apkstatic/sbin/apk.static" "$apkstatic" && chmod 755 "$apkstatic"
            fi
        fi
        if [ -x "$apkstatic" ]; then
            $sudo "$apkstatic" --root "$rootdir" --arch aarch64 --no-scripts \
                --allow-untrusted --repositories-file /dev/null \
                --repository "$TUNA_BASE/v3.25/main" add e2fsprogs >/dev/null 2>&1 || \
                echo "WARN: e2fsprogs not installed into the image (resize2fs will be missing)"
        else
            echo "WARN: apk.static unavailable, skipping e2fsprogs"
        fi
        $sudo sh -c "printf '%s\n' 'root::0:0:99999:7:::' > '$rootdir/etc/shadow'"
        $sudo sh -c "printf '%s\n' 'nameserver 10.0.2.3' > '$rootdir/etc/resolv.conf'"
        $sudo sh -c "printf '%s\n' 'localhost' > '$rootdir/etc/hostname'"
        $sudo sh -c "printf '%s\n' \
            '$TUNA_BASE/v3.25/main' \
            '$TUNA_BASE/v3.25/community' > '$rootdir/etc/apk/repositories'"
        $sudo sh -c "printf '%s\n' 'auto lo' 'iface lo inet loopback' '' \
            'auto eth0' 'iface eth0 inet dhcp' > '$rootdir/etc/network/interfaces'"
        echo "==> build ext4 root image"
        rm -f "$raw"
        # 2 GB keeps the first-run unpack short (the whole image is inflated on the
        # phone); the app grows the qcow2 to the configured size afterwards and the
        # guest runs resize2fs once to use the extra space.
        $sudo mke2fs -q -F -t ext4 -b 4096 -L alpine -d "$rootdir" "$raw" 2G
        [ -s "$raw" ] || { echo "ERROR: mke2fs produced no image" >&2; exit 1; }
        gzip -9 -c "$raw" > "$gz"
        rm -f "$raw"
        $sudo rm -rf "$rootdir"
    fi
    cp "$gz" "$assets/rootfs.bin"
}

case "$MODE" in
    proot) fetch_proot ;;
    qemu)  fetch_qemu ;;
    qemu64) fetch_qemu64 ;;
    all)   fetch_proot; fetch_qemu; fetch_qemu64 ;;
    *) echo "usage: $0 [proot|qemu|qemu64|all]" >&2; exit 2 ;;
esac

echo "==> assets"
ls -lh "$ROOT"/app/src/*/assets 2>/dev/null || true
