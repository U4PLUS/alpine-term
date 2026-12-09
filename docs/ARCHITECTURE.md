# 架构说明

## 分层

```
┌──────────────────────────── Android App (Kotlin) ────────────────────────────┐
│ MainActivity                                                                │
│   ├── TerminalView          (terminal-view, Apache-2.0)                     │
│   ├── TerminalSession       (terminal-emulator, Apache-2.0)                 │
│   │     └── JNI createSubprocess → fork/execve                              │
│   ├── Installer             首次解压 assets → filesDir                      │
│   └── ProotLauncher         组装 proot 命令行与宿主环境                      │
├──────────────────────────────────────────────────────────────────────────────┤
│ 宿主层 filesDir/usr        proot + loader + libtalloc + libandroid-shmem     │
│ 发行版层 filesDir/rootfs   Alpine 3.25 minirootfs                           │
└──────────────────────────────────────────────────────────────────────────────┘
```

App 进程只做两件事：提供 pty（通过 Termux 的 JNI 层）和 exec 一次 `proot`。
之后的 shell、包管理、用户程序全部发生在 rootfs 内。

## 首次启动

1. `Installer.isInstalled()` 检查 `filesDir/.installed-v1` 与 `filesDir/usr/bin/proot`。
2. 解压 `assets/bootstrap.tar.gz` → `filesDir/usr`。
   包含：
   - `bin/proot`（Termux 构建的 5.1.107.104）
   - `libexec/proot/loader`（proot 注入 tracee 的 ELF loader，需 `PROOT_LOADER` 指向）
   - `lib/libtalloc.so.2.5.0` + `libtalloc.so.2`
   - `lib/libandroid-shmem.so`
3. 解压 `assets/alpine.tar.gz` → `filesDir/rootfs`。
   使用自带的 `TarGzExtractor`：Android 没有 tar API，厂商 toybox 行为也不一致；
   实现支持 ustar/GNU 长名/pax、符号链接、硬链接，并校验路径逃逸。
4. 生成 `filesDir/etc/resolv.conf`：优先取当前网络 DNS（仅 IPv4），否则 1.1.1.1 + 8.8.8.8。
5. 写 `.installed-v1` 标记。

解压全部在主线程之外的线程完成，完成后创建终端会话。

## 启动参数

```
proot --link2symlink -0 --kill-on-exit \
      -r  <filesDir>/rootfs \
      -b  /dev -b /proc -b /sys \
      -b  <filesDir>/etc/resolv.conf:/etc/resolv.conf \
      -w  /root \
      /usr/bin/env -i HOME=/root TERM=xterm-256color LANG=C.UTF-8 PATH=... \
      /bin/sh -l
```

宿主进程环境（`TerminalSession` 会 `clearenv()` 后只保留这些）：

```
PROOT_LOADER=<filesDir>/usr/libexec/proot/loader
PROOT_TMP_DIR=<filesDir>/tmp
LD_LIBRARY_PATH=<filesDir>/usr/lib
PATH=/system/bin:/system/xbin
HOME=/root
```

要点：

- `--link2symlink`：apk-tools 3.x 在写包数据库时使用硬链接；没有该参数时
  `apk add` 会以 `failed to write database: Permission denied` 失败（已验证）。
- `-0`：把宿主 uid/gid 映射为 root（fakeroot，非安全隔离）。
- `--kill-on-exit`：proot 退出时清理所有 tracee，避免僵尸进程。
- `/proc` 绑定宿主 procfs；guest 内看到的进程列表包含 Android 进程，属预期行为。
- guest 的环境变量由 `env -i` 重新建立，Android 注入的 `LD_PRELOAD` 不会进入容器。

## 终端

`MainActivity` 同时实现 `TerminalViewClient` 与 `TerminalSessionClient`：

- `TerminalSession(args[0], cwd, args, env, 2000, this)`。
  注意 Termux 的 JNI `createSubprocess` **不会**把 `cmd` 放进 `argv[0]`，
  `argv` 完全等于传入的 `args`，所以 `args[0]` 必须是 proot 的完整路径。
- `attachSession()` → `TerminalView.updateSize()` 时才真正 fork 子进程。
- `onTextChanged` → `TerminalView.onScreenUpdated()` 触发重绘。
- `onScale` 调整字号（8–80 px），`onSingleTapUp` 弹出软键盘。
- 复制/粘贴走系统剪贴板。

## 为什么 targetSdk = 28

Android 10 起，`targetSdk >= 29` 的 App 在 `untrusted_app` 域中不能执行自己数据目录里的
文件（`app_data_file` 的 `execute` 权限被移除）。PRoot 的 tracee 最终由内核按其真实路径
`execve`，因此必须保留 `targetSdk 28`。这也意味着不能上架 Google Play。

## 资产流水线

`scripts/fetch-assets.sh`：

- 固定版本与 SHA-256，从 `packages.termux.dev` 下载 proot / libtalloc / libandroid-shmem 的
  aarch64 deb，从 `dl-cdn.alpinelinux.org` 下载 Alpine minirootfs。
- 用 `dpkg-deb`（没有则 `ar` + `tar`）解包，只取需要的文件。
- 组装 `bootstrap/` 并打成 `assets/bootstrap.tar.gz`；Alpine 直接复制为 `assets/alpine.tar.gz`。
- 缓存目录默认 `.cache/`，CI 用 `hashFiles('scripts/fetch-assets.sh')` 作缓存键。

资产不提交进仓库，保持仓库体积小。

## CI

`.github/workflows/build.yml`：

1. `ubuntu-latest` + JDK 17 + `android-actions/setup-android`（安装 NDK 26.3.11579264）。
2. `gradle/actions/setup-gradle`（Gradle 8.7），缓存 `.cache`。
3. `bash scripts/fetch-assets.sh`（必须用 `bash` 调用：部分文件系统不保存可执行位）。
4. `gradle :app:assembleRelease`。
5. 上传 artifact；推送 `v*` 标签时用 `softprops/action-gh-release` 创建 Release。

## 后续方向

- ExtraKeysView：Ctrl / Alt / Esc / Tab / 方向键。
- 前台服务 + 通知，降低后台被回收概率。
- 多会话与 tmux 集成。
- 发行版管理（Debian/Ubuntu rootfs 首次使用时下载并校验）。
- 图形：Termux:X11 或 VNC（不属于 v0.1）。
