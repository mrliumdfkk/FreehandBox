# FreehandBox

FreehandBox 是一个 Android APK，把 [Microsoft FreeHand](https://github.com/microsoft/FreeHand) 的 Web 界面运行在手机本地：APK 内置 Alpine aarch64 用户空间，通过 `proot` 启动 Python 版 Freehand，再用 WebView 显示它的本机页面。应用不需要外部 FreehandBox 账户；模型连接使用你自己的服务账户或 API 密钥。

## 功能

- 首次启动向导：自动安装内置 Alpine 运行环境（网络可用时优先尝试 Release 下载并校验，失败回退 APK 内置 payload），完成后直接进入 Freehand。模型服务商与 API Key 在 Freehand 自己的设置界面中配置。后续启动直接进入主界面。
- 在 WebView 中运行 Freehand Web UI，保留终端、文件面板、Git、MCP 等能力。
- 内置浏览器（`BrowserActivity`）：会话里的外部链接在应用内打开，不跳到系统浏览器。
- 文件导出：需要 Android「所有文件访问」权限，文件写入 `Download/FreehandBox`。
- 三种特权入口：Root、Shizuku、无障碍。只做状态检测和用户引导，不会静默授权。
- 前台服务保持 Freehand 本地服务器存活；通知图标使用 Freehand 标记。
- 回到前台时恢复 WebView 绘制（`singleTask` + 重挂 WebView）。

## 架构

```
MainActivity (WebView)
    │  http://127.0.0.1:<随机端口>/
    ▼
Alpine aarch64 rootfs (proot, targetSdk 28)
    │  python3 -m freehand web --no-open --json
    ▼
Freehand server + workspace
    └── /root（启动目录，也是新建会话的工作目录：上游行为）
    └── /root/.freehand/workspaces/<sid>（「Conversation」会话各自的文件夹）
```

- `ServerService`：前台服务 + wake lock，保持本地服务器。
- `ServerController`：进程内单例，负责解包 rootfs、启动 proot、读取启动地址。
  换入新 rootfs 时会把旧 `/root` 里的内容整体搬到新 `/root`（会话、工作区、导入的文件），升级不再丢文件。
  启动时把 `/root` 写进 Freehand 配置的 `web_projects.added`，保证它始终出现在项目选择器里。
- `SetupActivity`：首次启动向导（运行环境安装进度，完成后进入主界面）。
- `RootfsInstaller`：从 Release 下载并校验 rootfs；失败时回退到 APK 内置 payload。
- `PrivilegeBridge`：Sum/Shizuku 特权桥；MCP 工具通过它访问 Android 主机。
- `StorageAccess`：处理「所有文件访问」和导出目录。
- `BrowserActivity`：应用内多标签浏览器。

## 目录结构

- `apksrc/`：APK 源码（Java、资源、Shizuku jar、proot 运行时）。
- `rootfs-work/`：Alpine rootfs 打包脚本、补丁和 MCP 桥。
  - `patches/`：相对 Freehand 0.1.3 的源码补丁，只做 Android WebView 适配（Web UI 弹层与输入法、下载文件名、提示文字等）；会话、工作区、启动目录都走上游逻辑，不再打补丁。
  - `mcp/freehandbox-mcp`：暴露 Android 特权和 WebView 浏览器的 MCP 服务器。
- `bin/aapt2`：aarch64 主机上的 aapt2 包装器（通过 qemu 运行 x86_64 版本）。
- `build-apk.sh`：构建 APK。
- `signing.properties.example`：签名配置示例；真实的 `signing.properties` 不提交。

## 构建

构建脚本针对 aarch64 Linux 主机（例如 Termux/Android）编写。

### 前置条件

- JDK 21（`javac`、`keytool`）
- Android SDK，包含 `platforms/android-34` 和 `build-tools/34.0.0`
- `qemu-x86_64-static`（运行 Google 的 x86_64 aapt2/zipalign）
- Python 3
- 一个已准备好的 Alpine rootfs：`rootfs-work/alpine-rootfs/`，其中已安装
  `freehand-ai==0.1.3` 及其依赖（安装方式见 FreeHand 上游文档）。

### 1. 应用 Freehand 补丁

```bash
bash rootfs-work/apply-patches.sh
```

脚本默认处理 `rootfs-work/alpine-rootfs`，会先对每个补丁做 dry-run，再实际应用。补丁只针对 Freehand 0.1.3。

### 2. 打包 rootfs 与 proot

```bash
bash rootfs-work/pack-rootfs.sh
bash rootfs-work/stage-proot.sh
```

`pack-rootfs.sh` 会拒绝包含 `root/.freehand/config.json`、`auth.json`、
`workbench.sqlite3` 的 payload，防止测试账户或密钥进入 APK。

### 3. 配置签名

```bash
cp signing.properties.example signing.properties
# 编辑 signing.properties，填入 keystore 路径、alias 和密码
```

`signing.properties` 与 `freehandbox.keystore` 都在 `.gitignore` 中，绝不能提交。

### 4. 构建

```bash
ANDROID_SDK=/path/to/android-sdk ./build-apk.sh
```

输出：`build/FreehandBox.apk`。

### 安装

```bash
adb install -r build/FreehandBox.apk
```

## 数据与隐私

- 模型密钥由 Freehand 保存在设备上的 `/root/.freehand/`，不会进入 APK 或本仓库。
- 构建脚本会检查并拒绝把运行时用户数据打进 rootfs。
- 应用内浏览器和特权页面只调用本机接口；请自行审查 `rootfs-work/mcp/freehandbox-mcp` 的权限范围。
- 本仓库不包含签名私钥，也不包含旧提交历史。

## 已知限制

- 目标 SDK 28；依赖 Android 对 legacy 存储和 WebView 调试的兼容行为。
- 构建依赖 aarch64 主机和 qemu；x86_64 主机需要调整 `bin/aapt2` 和构建脚本。
- Freehand 是上游项目；本仓库的补丁基于 0.1.3，升级 Freehand 时需要重新审视 `rootfs-work/patches/`。

## 许可

FreehandBox 自身的代码以 MIT 许可发布。内置的 FreeHand（`freehand-ai`）为 Microsoft Corporation 的 MIT 许可项目；proot、talloc、Shizuku 等第三方组件遵循各自许可。详见 `THIRD_PARTY_NOTICES.md`。
