# Alpine Term

> Terminal-first PRoot Alpine container for Android. Standalone APK, no Termux required.

一个独立运行于 Android 的 PRoot 容器 App：内置 Alpine Linux rootfs，安装后点开即进入终端，
无需安装 Termux，也不需要 root。整个发行版层只是一个普通的 Alpine minirootfs，
用 `apk` 就能继续安装任何软件包。

## 状态

可用的终端 + Alpine 容器，以及一个无图形的 QEMU x86_64 虚拟机——现在是两个独立的 APK。
仅提供 `arm64-v8a`（绝大多数近几年的手机）。

## 安装

每次推送到 `main` 都会自动发布一个 `nightly` 预发布版本，APK 文件名固定为 `alpine-term.apk`，链接长期有效：

- 加速下载（推荐，国内）：<https://gh-proxy.org/https://github.com/U4PLUS/alpine-term/releases/download/nightly/alpine-term.apk>
- 直连：<https://github.com/U4PLUS/alpine-term/releases/download/nightly/alpine-term.apk>
- 发布页：<https://github.com/U4PLUS/alpine-term/releases/tag/nightly>

带版本号的正式版通过 `v*` 标签发布。

- 需要 Android 8.0+（API 26）。
- 首次启动会在应用私有目录解压 PRoot 与 Alpine rootfs（约 3–4 MB），耗时数秒。
- **不能上架 Google Play，也不应期待 Play 版本**：本项目 `targetSdk = 28`，原因见下文。

## 使用

- 打开 App 即进入 Alpine 的 root shell。
- 单指点击屏幕弹出软键盘；双指捏合调整字号。
- `apk add <pkg>` 安装软件，例如 `apk add htop nano git`。
- 返回键把 App 退到后台（容器进程继续运行，直到系统回收）。
- 长按 / 选择复制走系统剪贴板。
- 扩展键栏：`ESC` `-`(长按 `|`) `HOME` `↑` `END` `PGUP` / `TAB` `CTRL` `ALT` `←` `↓` `→` `PGDN` `⌨`；`CTRL`/`ALT` 为粘滞键。
- 首次启动会申请存储权限；允许后宿主机的 `/sdcard` 会挂载到容器内同名路径，可直接
  `ls /sdcard`、`cp` 文件。
- `apk` 源默认指向清华 TUNA 镜像（`https://mirrors.tuna.tsinghua.edu.cn/alpine/`），
  可按需改 `/etc/apk/repositories`。
- 标题栏右侧 **「更多」→「日志」** 显示持久化运行日志（时间戳、QEMU 命令行、退出码、会话末尾输出），
  可一键复制或清空；每个会话结束时终端转录另存为 `files/logs/session-*.log`。

## 三个独立的 App

仓库现在构建三个互不依赖的 APK，共用终端界面但各自只打包必需的载荷：

| APK | 包名 | 内容 |
|-----|------|------|
| `alpine-term.apk` | `com.u4plus.alpterm` | PRoot 容器（proot + Alpine minirootfs） |
| `alpine-term-qemu.apk` | `com.u4plus.alpterm.qemu` | x86_64 客户机虚拟机（静态 QEMU + 固件），不含 PRoot |
| `alpine-term-qemu64.apk` | `com.u4plus.alpterm.qemu64` | aarch64 客户机虚拟机（同架构直译，自带 rootfs），不含 PRoot |

三者可以同时安装。对应 Gradle flavor：`proot` / `qemu` / `qemu64`。

## QEMU 虚拟机（aarch64，qemu64 flavor）

- 客户机与宿主同为 aarch64：Android 上没有 KVM，QEMU 只能走 TCG 软件翻译，
  同架构翻译几乎没有额外开销，启动和运行明显快于 x86_64 客户机。
- **没有安装流程**：APK 内置 Alpine minirootfs 生成的 ext4 镜像（gzip 压缩，2 GB），
  首次启动解压 + 展开成 qcow2，之后直接开机到 `login:`（root 无密码）。
- minirootfs 只有 16 个包，**不含 openrc**，所以 `/etc/inittab` 直接跑一个自写的
  `/etc/init.d/boot.sh`：挂 proc/sys/devpts、设置主机名（`localhost`）、
  按 slirp 固定地址配好 `eth0`（`10.0.2.15/24`，网关 `10.0.2.2`，DNS `10.0.2.3`），
  并在磁盘被扩容后自动 `resize2fs /dev/vda`。
- 不需要固件、不需要 ISO、不需要 syslinux：`-M virt` + `-kernel/-initrd` 直启，
  串口是 `ttyAMA0`。
- 磁盘整块就是一个 ext4 文件系统（没有分区表）。设置里调大容量后重启即可，
  客户机会在开机脚本里自动 `resize2fs /dev/vda`（镜像里预装了 e2fsprogs）；
  没有自动生效时手动执行一次同样命令（不需要 `growpart`）。
- `/etc/apk/repositories` 已指向 TUNA，`eth0` 走 DHCP，`/etc/resolv.conf`
  指向 slirp 的 `10.0.2.3`（由打了 `SLIRP_DNS` 补丁的 libslirp 转发）。

## QEMU 虚拟机（x86_64）

- QEMU（静态、aarch64）与固件直接打包在 APK 内，首次启动解压到 `filesDir/qemu/`。
- 虚拟机磁盘是 `filesDir/vm/disk.qcow2`（稀疏 qcow2，默认 8 GB，可在设置里改），只占用实际写入量。
- **启动前会询问从哪里启动**：光盘（安装 / 救援）或硬盘（已安装的系统）。App 会记住上次选择，
  也可以在「更多」→「重新选择启动方式」里改。
- 首次选光盘会**在线下载最新版 Alpine virt ISO**（解析镜像站的 `latest-stable`，并校验 SHA256）。
  ISO 的 syslinux 配置没有 `console=ttyS0`，直接 `-boot d` 会让串口停在 `boot:` 看不到任何输出，
  所以 App 从 ISO 里取出 `/boot/vmlinuz-virt` 与 `/boot/initramfs-virt`，用
  `-kernel/-initrd -append "console=ttyS0 … alpine_dev=cdrom"` 启动，ISO 继续以光盘形式提供软件包。
- 在 live 环境里执行 `setup-alpine`：`us` → 主机名随意 → `eth0` + `dhcp` → 镜像站选 TUNA →
  磁盘选 `/dev/vda` → **`Enter where to store configs` 答 `none`（这是配置文件位置，不是磁盘）** →
  `How would you like to use it?` 答 `sys` → 确认擦除答 `y`。
- 安装完成后退出 QEMU（串口下 `Ctrl-A` 然后 `x`）：选「安装完成，删除镜像」或重新选「硬盘启动」。
  ISO 会被删除，kernel/initramfs 保留下来用于带串口输出地引导已安装系统
  （`root=/dev/vda3`，对应 `setup-alpine` 的 `sys` 布局）。
- 硬盘启动时可以用 `-boot c` 之外的这条路径，所以内核日志同样出现在终端里；
  若 kernel/initramfs 被清理掉了，则回退为普通 `-boot c`（内核阶段无输出，但 getty 会打印登录提示）。
- QEMU 的串口直接接在当前终端里：键盘、扩展键（两行 Termux 风格按键）、复制粘贴都可用。
- 唯一的加速是 TCG（无 KVM），CPU 性能约为原生的 1/5 到 1/20，开机需要几十秒。
- 网络是 QEMU user-mode NAT（guest 内 `10.0.2.15`，自带 DHCP/DNS），**不是桥接**：
  局域网设备访问不到 guest，除非在设置页里加端口映射（`手机端口:客户机端口`，如 `8080:80`、`2222:22`）。
  Android 上没有 `/etc/resolv.conf`，slirp 的 DNS 代理原本没有上游，因此打包的 libslirp
  被改造成读 `SLIRP_DNS` 环境变量（App 设为 `223.5.5.5,119.29.29.29`），客户机里才解析得了域名。
- 长按标题栏右侧 **「更多」** 打开设置页：内存、CPU 核心数、硬盘大小、端口映射。
  硬盘调大后，下次启动会自动 `qemu-img resize` 扩容，进系统再执行
  `apk add --no-cache growpart && growpart /dev/vda 3 && resize2fs /dev/vda3` 把分区和文件系统撑满。
- 「更多」短按是菜单（日志 / 设置 / 重新选择启动方式）。
- 会话以非 0 退出码结束（例如 QEMU 启动失败）时，App 不会提示“安装完成”，
  而是显示退出码并引导打开「日志」，其中会附上 QEMU 报错和终端末尾输出。

## 为什么 targetSdk 是 28

PRoot 通过 `ptrace` 拦截系统调用并重写路径，但 guest 的二进制最终仍由内核按**真实路径**
执行。Android 10（API 29）起，`targetSdk >= 29` 的应用位于 `untrusted_app` SELinux 域，
失去对自己数据目录（`app_data_file`）中文件执行 `execve` 的权限，唯一被系统认可的可执行
位置是 `nativeLibraryDir`。因此保留 `targetSdk = 28` 是这类方案（Termux、UserLAnd、
Andronix 同理）能工作的前提。

代价：无法通过 Google Play 分发，只能 GitHub Releases / Obtainium / F-Droid 侧载。

## 构建

需要 JDK 17、Android SDK（compileSdk 34）、NDK `26.3.11579264`。

```bash
bash scripts/fetch-assets.sh all        # 或 proot / qemu，只取某个 flavor 的载荷
./gradlew :app:assembleProotRelease :app:assembleQemuRelease
```

产物在 `app/build/outputs/apk/{proot,qemu}/release/`。`scripts/fetch-assets.sh` 会把资产缓存在
`.cache/`，重复构建不会重复下载；资产被 `.gitignore` 忽略，CI 每次按缓存键获取。

CI（`.github/workflows/build.yml`）在 push 到 `main`、推送 `v*` 标签或手动触发时构建；
打标签会自动创建 GitHub Release。

## 架构

```
APK (proot flavor)
├── assets/bootstrap.tar.gz   Termux 版 proot + loader + libtalloc + libandroid-shmem
└── assets/alpine.tar.gz      Alpine 3.25 minirootfs (aarch64)

APK (qemu flavor)
└── assets/qemu.bin           静态 QEMU 11.1.4 (x86_64 target) + SeaBIOS 1.17 固件，gzip tar
        │  首次启动解压到 filesDir/
        ▼
filesDir/usr/     宿主层：proot 及其动态库
filesDir/rootfs/  发行版层：Alpine
filesDir/qemu/    静态 qemu-system-x86_64 / qemu-img / share/qemu 固件
filesDir/vm/      disk.qcow2 虚拟磁盘
filesDir/iso/     安装用 ISO（安装完成后删除）与提取出的 vmlinuz / initramfs
filesDir/etc/resolv.conf  →  bind 进 guest 的 /etc/resolv.conf
```

启动命令（见 `ProotLauncher.kt`）：

```bash
proot --link2symlink -0 --kill-on-exit -r rootfs \
      -b /dev -b /proc -b /sys -b etc/resolv.conf:/etc/resolv.conf \
      -w /root /usr/bin/env -i HOME=/root TERM=xterm-256color LANG=C.UTF-8 PATH=... \
      /bin/sh -l
```

- `--link2symlink` 是 apk-tools 3.x 的硬性要求：它用硬链接重写数据库，proot 需要模拟。
- 终端模拟器与视图直接复用 Termux 的 `terminal-emulator` / `terminal-view`（Apache-2.0），
  只做了最小改动。
- 详细说明见 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)。

## 已知限制

- 终端界面；PRoot 模式没有 X11 / VNC / 图形界面，QEMU 模式同理（只有串口）。
- QEMU 只能跑 TCG，性能有限；磁盘大小在设置里配置，只对尚未创建的磁盘生效。
- 虚拟机是 NAT，默认外部不可访问；需要局域网访问请配端口映射。
- 无 root 下 `ping` 不可用（缺 `CAP_NET_RAW`），这是 Android 限制。
- Android 12+ 的 Phantom Process Killer 可能杀掉容器内的多个子进程；如在编译等场景遇到，
  可执行：
  ```bash
  adb shell settings put global settings_enable_monitor_phantom_procs false
  ```
  或在开发者选项中关闭“停用子进程限制”。
- 部分厂商 ROM 会激进杀后台，需要给 App 关闭电池优化。
- PRoot 的 root 是 fakeroot，**不是安全隔离**；容器内进程与 App 同权限。
- 尚未适配 Android 15 的 16 KB page size（NDK 构建参数计划中）。

## 签名

Release APK 由仓库内 `keystore/alpterm.jks` 签名（自签名，密码在
`app/build.gradle.kts` 中公开）。这是为保证侧载升级连续性；请只从本仓库 Releases 下载。

## 许可

- 本项目：GNU GPL v3（见 `LICENSE`）。
- 终端模拟器/视图：Termux，Apache-2.0。
- PRoot：GPL-2.0-or-later。
- QEMU：GPL-2.0（静态二进制，源码与构建脚本见 `U4PLUS/qemu-android`）。
- Alpine rootfs 及各软件包：各自的许可证。
- 详见 `NOTICE`。
