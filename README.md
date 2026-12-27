# LocalTransfer

> 极轻、免公网、免依赖微信的 **Windows ↔ Android** 局域网文件互传与剪贴板同步工具。

[![Build Windows](https://github.com/chenjl30/LocalTransfer/actions/workflows/build-windows.yml/badge.svg)](https://github.com/chenjl30/LocalTransfer/actions/workflows/build-windows.yml)
[![Build Android](https://github.com/chenjl30/LocalTransfer/actions/workflows/build-android.yml/badge.svg)](https://github.com/chenjl30/LocalTransfer/actions/workflows/build-android.yml)

---

## 核心特性

- **极轻 Windows 后台常驻（~10–20 MB 待机）**：基于 **Rust + Tauri v2**，启动即纯系统托盘运行（不创建 WebView2 进程）；左键托盘按需弹出紧凑原生小窗，**关闭窗口即彻底销毁 WebView 释放内存**。
- **后台静默自动接收**：首次通过 6 位 PIN 码完成双向 mTLS 证书钉扎配对后，受信设备发来的文件直接静默落盘并弹出轻量通知，无需每次弹窗点确认。
- **大文件分块断点续传（≤ 10 GiB+）**：固定 **4 MiB 分块** + 每块 `SHA-256` 校验 + 64 位偏移量写入 + `.part` 原子重命名（同名自动追加 `(1)`/`(2)` 避让，7 天过期临时文件自动清理）；Wi-Fi 抖动、锁屏、暂停或重启均可无缝续传。
- **双向剪贴板同步（文本 + 图片）**：
  - **Windows**：Win32 `AddClipboardFormatListener` 事件驱动零轮询监听，内置 2 秒哈希防回环保护（图片上限 20 MiB），支持全局快捷键 `Ctrl+Alt+S` 静默推送。
  - **Android**：前台服务自动接收并写入剪贴板（附通知栏一键复制兜底）；支持**通知栏快捷按钮**、**下拉控制中心快捷磁贴**与**系统分享**将手机剪贴板合规推回电脑。
- **随手即发**：
  - **Windows**：小窗拖拽文件/文件夹、一键注册**资源管理器右键菜单“通过 LocalTransfer 发送”**（`HKCU` 免管理员权限，后台静默直发不弹窗）。
  - **Android**：原生支持相册/文件管理器的**系统分享菜单**（单文件/多文件/文本）与大文件零拷贝 `FileChannel` 流式上传。
- **默认端口避让**：使用 `53327`（TCP HTTPS + UDP 局域网发现），可与 LocalSend（`53317`）和平共存。

---

## 下载与快速上手

前往 [Releases 页面](https://github.com/chenjl30/LocalTransfer/releases) 下载最新版本：

| 平台 | 文件 | 说明 |
| :--- | :--- | :--- |
| **Windows (x86-64)** | `LocalTransfer-Windows-portable.zip` | 绿色便携版（解压即用，内置空 `config.json`） |
| **Windows (x86-64)** | `LocalTransfer_*_x64-setup.exe` | NSIS 标准安装版 |
| **Android (10+ / API 29+)** | `LocalTransfer-Android.apk` | 原生 Kotlin 安装包（侧载安装） |

### 1. Windows 端启动
1. 解压 `LocalTransfer-Windows-portable.zip`，双击运行 `localtransfer.exe`（首次运行若弹出防火墙提示，请允许**专用网络**访问）。
2. 软件启动后直接常驻右下角系统托盘，左键点击托盘图标打开控制小窗。
3. 在「⚙ 设置」中可自定义保存目录，并一键开启 **Windows 右键菜单发送** 与 **自动同步剪贴板**。

### 2. Android 端启动
1. 安装 APK 并打开 App。
2. 按顶部引导开启 **所有文件访问权限**（用于支持 10 GiB 大文件随机偏移断点续传与自定义目录）和 **忽略电池优化**（保持后台常驻接收）。
3. 接收文件默认保存至 `/storage/emulated/0/Download/LocalTransfer/`，图片/视频接收完成后自动刷新系统相册。

### 3. 首次配对（仅需一次）
确保电脑和手机在同一局域网（Wi-Fi）下：
1. 在电脑端点击 **配对**，生成 6 位一次性 PIN 码（有效期 120 秒）。
2. 在手机端点击 **配对电脑**，选择自动发现的电脑（或手动填入电脑局域网 IP 与端口 `53327`），输入 6 位 PIN 码确认。
3. 配对成功后双方持久化保存彼此的 TLS 证书指纹，之后传文件和同步剪贴板全部自动加密放行。

---

## 仓库结构

```text
.
├── desktop/                   # Windows 端（Rust + Tauri v2 + 零打包 Vanilla UI）
│   ├── src-tauri/             # 协议、TLS 钉扎、分块存储、UDP 发现、Axum 服务端、剪贴板、外壳
│   └── ui/                    # 紧凑原生小窗前端页面
├── android/                   # Android 端（原生 Kotlin + Jetpack Compose Material3）
├── protocol-fixtures/         # 双端共享 v1 协议黄金测试样本（Rust 与 Kotlin 共同校验）
├── docs/superpowers/          # 设计文档与分步实现计划
└── .github/workflows/         # GitHub Actions 云端自动测试与双端打包
```

---

## 协议与安全概览

- **传输加密**：ECDSA P-256 自签名证书 + 双向 mTLS 证书指纹钉扎（SHA-256），强制 `HTTP/1.1` ALPN，绕过系统代理直连局域网 IP。
- **未受信拦截**：除 `/api/v1/pair/request` 外，所有传输与剪贴板接口均校验客户端证书指纹是否在 `trusted_peers` 白名单中，未配对设备直接返回 `403 Forbidden`。
- **核心接口（端口 `53327`）**：
  - `POST /api/v1/pair/request` & `POST /api/v1/pair/confirm`
  - `POST /api/v1/transfers/init`
  - `PUT /api/v1/transfers/{id}/chunks/{index}`（携带 `X-Chunk-Sha256`）
  - `POST /api/v1/transfers/{id}/complete`
  - `POST /api/v1/clipboard`

---

## 云端构建（GitHub Actions）

本项目支持在 GitHub Actions 上零本地环境自动测试与构建：
- 推送到 `main`（按 `desktop/`、`android/`、`protocol-fixtures/` 路径触发）、手动 `workflow_dispatch` 或推送 `v*` 版本标签时自动运行测试并打包。
- 如需让 Android 云端构建输出固定正式签名 APK（覆盖升级不丢配对信息），请在仓库 `Settings → Secrets and variables → Actions` 配置以下 4 项 Secret：
  - `ANDROID_KEYSTORE_BASE64`
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`
  - `ANDROID_KEY_PASSWORD`
