# LocalTransfer：Windows ↔ Android 极轻局域网互传与剪贴板同步设计文档

---

## 1. 意图与背景（Why）

用户日常需要在 **Windows 电脑**与 **Android 手机**之间高频互传文件（单文件 ≤ 10GB）和文本/图片，不希望依赖微信等第三方软件（限速、压缩、依赖公网）。

在实测现有主流开源方案（LocalSend）后，确认了以下核心痛点，驱动自研一套专用工具：
1. **桌面端后台占用偏高**：LocalSend 基于 Flutter，最小化到托盘待机仍占用 ~122 MB 专用工作集内存、119 个线程；用户希望桌面端常驻托盘时达到**极轻级别（约 10~20 MB）**。
2. **缺少大文件断点续传**：局域网 Wi-Fi 波动、手机锁屏或休眠中断传输后只能从 0 重传。
3. **缺少自动剪贴板同步**：日常复制链接、验证码、截图仍需手动点开软件发送。
4. **本地零编译环境约束**：用户电脑未安装 Rust/Cargo/JDK/Android SDK，且不希望在本机折腾开发环境，要求**全部走云端（GitHub Actions）自动编译出包**。

---

## 2. 目标、非目标与反目标

### 目标（Goals）
1. **极轻桌面常驻 + 独立原生小窗（Windows）**：
   - 采用 Rust 后台引擎 + Tauri v2 窗口按需创建/关闭即销毁架构。
   - **纯托盘待机内存控制在 ~10–20 MB**；需要看进度、拖拽文件或改设置时点托盘弹出独立原生小窗（复用 Windows WebView2），关窗立即销毁 WebView 释放内存。
2. **后台常驻自动接收（双端）**：
   - 一次配对建立信任后，受信设备发来的文件直接静默落盘到预设目录，无需弹窗点确认，仅发轻量系统通知。
3. **大文件分块断点续传（≤ 10GB）**：
   - 支持单文件及多文件（含文件夹）分块传输、完整性校验与持久化断点记录；Wi-Fi 断开、锁屏、软件重启后可从已完成分块继续传输，不重头来。
4. **顺带双向剪贴板同步（文本 + 图片）**：
   - Windows 端事件驱动监听剪贴板，自动推送到在线受信手机（可一键开关），并支持快捷键手动推送。
   - Android 端收到剪贴板更新自动写入（对限制后台写入的国产 ROM 提供通知栏一键复制兜底）；手机推电脑通过前台自动读取、通知栏快捷按钮、下拉快捷磁贴或系统分享触发（遵守 Android 10+ 隐私规范）。
5. **随手传输交互**：
   - Windows：原生小窗拖拽发送、资源管理器右键菜单“发送到手机”（不弹窗直接后台静默发送）、全局快捷键推送剪贴板。
   - Android：系统“分享”菜单（相册/文件管理器直接分享发送）、App 内快速选文件。
6. **云端零环境构建**：
   - 通过 GitHub Actions 云端自动编译并输出 Windows 便携版/安装包与 Android APK，本机无需安装任何编译工具链。

### 非目标（Non-Goals）
- 不做跨公网中继、云存储、账号体系（严格限定局域网直传）。
- v1 不支持 iOS / macOS / Linux 客户端。
- 不做类似 Syncthing 的长期双向文件夹镜像同步。
- v1 不通过 Root / Shizuku / 无障碍服务绕过 Android 10+ 后台剪贴板读取限制。

### 反目标（Anti-Goals）
- **禁止“假关闭真隐藏”**：若关闭 Windows 窗口只是 `hide()` 而不是真正销毁 WebView，导致托盘待机内存常年停留在 60~100MB+，视为失败。
- **禁止静默数据损坏**：断点续传后绝不允许拼出损坏或截断的“拼接文件”。
- **禁止剪贴板死循环**：绝不允许 A→B→A 无限来回触发同步。
- **禁止受信设备每次弹窗打扰**：配对后的日常传输必须免确认直落盘。
- **禁止依赖本机编译环境**：不得要求用户在本地安装 Rust / JDK / Android SDK 才能产出可用包。

---

## 3. 约束条件

- **本机环境现状**：Windows (AMD64)，已装 `git`、`node`、`python`、`.NET Runtime`；无 Rust/Go/JDK/Android SDK。
- **工作区保护**：`e:\Chen30-workspace\Multi-device-transfer` 当前已有用户正在使用的 `LocalSend-Windows/`、`LocalSend-Android/`、`transfer-data/`，新项目必须通过 `.gitignore` 完全隔离，不得修改或删除这些目录。
- **网络端口避让**：不得占用 LocalSend 默认端口 `53317`，选用独立可配置端口（默认建议 `53327` TCP/UDP）。
- **Android 10+ 系统机制**：
  - 后台持续接收文件需要开启 Android **前台服务（Foreground Service）** 并展示常驻低优先级通知，同时引导用户关闭电池优化。
  - **存储权限（用户已确认方式 A）**：由于 APK 通过 GitHub Releases 侧载安装（不上架 Google Play），首次启动引导用户开启 **所有文件访问权限（`MANAGE_EXTERNAL_STORAGE`）**，默认保存至 `/storage/emulated/0/Download/LocalTransfer/`（支持用户在设置中改为任意目录）。底层直接使用标准 `RandomAccessFile` 随机偏移写入、同目录 `.localtransfer-tmp/` 暂存与原子重命名，并在接收完成后调用 `MediaScannerConnection.scanFile()` 让图片/视频立刻出现在系统相册中。
  - 后台静默读剪贴板被系统禁止，手机→电脑采用合规的**通知栏快捷按钮 / 下拉磁贴 / 前台自动同步 / 系统分享**。

---

## 4. 方案对比与选型

前期评估了三个真实可行方案（已排除内存过重的 Electron 和与 LocalSend 同级的 Flutter）：

| 方案 | 桌面端形态 | Android 端形态 | 待机内存 | 云端编译耗时 | 权衡 |
| :--- | :--- | :--- | :---: | :---: | :--- |
| 方案 1：Go 托盘 + Kotlin | 单文件无界面托盘 + 浏览器打开管理页 | 原生 Kotlin APK | ~8–18 MB | ~1–2 分钟 | 最稳最快，但无桌面原生独立小窗 |
| 方案 2：Go 托盘 + 手机网页 | 单文件托盘 + 内嵌网页 | 浏览器 / PWA（免装 App） | ~8–18 MB | ~30 秒 | 零手机安装成本，但手机无法后台自动收、无系统分享菜单 |
| **方案 3（已选定）：Rust + Tauri v2 + Kotlin** | **Rust 常驻核心 + 按需创建的原生独立小窗** | **原生 Kotlin APK** | **关窗 ~10–20 MB / 开窗 ~60–100 MB** | **~5–10 分钟** | 兼顾独立原生拖拽小窗、极轻托盘待机与完整手机端体验；云端编译时间稍长 |

用户明确选择 **方案 3**。

---

## 5. 系统架构与核心设计

> 标注 `[我的建议]` 的部分是我替你补齐的工程默认决策，如有不同偏好可直接调整。

### 5.1 仓库目录规划 `[我的建议]`
```text
Multi-device-transfer/
├── .gitignore                 # 忽略 LocalSend-Windows/、LocalSend-Android/、transfer-data/ 等
├── .github/workflows/
│   ├── build-windows.yml              # windows-latest：desktop 变更/手动/tag 触发，cargo test + tauri build
│   └── build-android.yml              # ubuntu-latest：android 变更/手动/tag 触发，单元测试 + 正式签名 APK 构建
├── docs/superpowers/specs/    # 设计文档与计划
├── desktop/                   # Windows 端（Rust + Tauri v2）
│   ├── src-tauri/             # Rust 后台引擎、托盘、剪贴板、HTTP/TLS 传输引擎、CLI 参数处理
│   └── ui/                    # 极简前端页面（原生小窗 UI，轻量化无重型框架）
└── android/                   # Android 端（原生 Kotlin + Jetpack Compose / Material3）
```

### 5.2 Windows 端极轻内存机制（核心设计）
1. **启动即纯托盘模式**：启动时不创建 WebView 窗口，仅初始化 Rust 托盘图标、UDP 发现服务、HTTPS 传输服务与 Win32 剪贴板监听，内存稳定在 **10~20 MB**。
2. **窗口按需创建、关闭即销毁**：
   - 左键点击托盘图标（或右键菜单选“打开主窗口”）时，通过 `WebviewWindowBuilder` 动态创建原生小窗（默认紧凑尺寸，支持文件拖放、查看实时传输进度/暂停恢复、管理配对设备与历史）。
   - 点击窗口关闭按钮时，**彻底销毁窗口与 WebView 实例**，而非隐藏；Rust 后台引擎持续运行，正在进行的传输与自动接收不受任何影响。
3. **免弹窗随手发（单实例 IPC 与右键菜单）** `[我的建议]`：
   - 通过 `tauri-plugin-single-instance` 保证单实例。
   - 在设置中提供一键开关注册 **Windows 资源管理器右键菜单“通过 LocalTransfer 发送”**（写入当前用户注册表 `HKCU\Software\Classes\*\shell\LocalTransfer` 与 `HKCU\Software\Classes\Directory\shell\LocalTransfer`，同时支持文件与文件夹，无需管理员权限、无需额外 COM DLL / MSIX 签名，保持纯单文件便携）。在 Windows 11 中该入口位于右键「显示更多选项」（或 `Shift + 右键`）菜单内。
   - 右键触发 `localtransfer.exe --send "<path>"` 时，通过单实例 IPC 交给后台 Rust 进程直接静默开传，**连窗口都不用拉起**。

### 5.2.1 多设备拓扑与目标路由规则 `[我的建议]`
- 底层协议保持**对等对称**（允许配对多台设备，天然兼容 Win↔Android、Win↔Win、Android↔Android，不按平台硬过滤）。
- 每台设备维护一个**默认目标设备**（当已配对设备只有 1 台时自动选中该设备）。
- **右键静默发（`--send`）路由**：优先发给在线的默认目标设备；若仅 1 台受信设备在线则直接发给它；若有多台受信设备在线且未命中默认设备，再弹出小窗并预载文件让用户点选一次目标。
- **小窗拖拽 / Android 系统分享**：发给当前选中的设备（或单设备直接免选发送）。
- **剪贴板自动同步**：推送给当前所有在线且开启了剪贴板同步的受信设备（支持按设备独立开关）。

### 5.3 局域网发现、配对与加密协议 `[我的建议]`
- **局域网自动发现**：双方在 UDP `53327` 发送轻量 JSON 心跳/发现包（包含 `device_id`、`alias`、`platform`、`tcp_port`、`protocol_version`、`cert_fingerprint`），实现秒级自动发现；同时提供**手动输入 IP:端口**兜底（应对禁用组播/广播的路由器或手机热点场景）。
- **首次配对与信任**：
  - 首次建立信任采用 **6 位一次性配对码**（或 Windows 窗口展示二维码、手机扫码）。
  - 配对成功后，双方持久化保存对方的 `device_id` 与自签名 TLS 证书指纹（证书钉扎 / Certificate Pinning）。
  - 所有传输均走 **TLS 1.3（HTTPS）**；受信设备发起的文件传输和剪贴板推送**默认自动接收，不弹确认框**；未配对设备的请求默认拒绝或弹窗提示。
- **便携配置存储（Windows）**：`config.json` 与传输元数据默认支持与可执行文件同目录存放（便携模式），默认接收目录可在设置中自定义。

### 5.4 大文件分块断点续传协议（≤ 10GB）`[我的建议]`
采用简单、跨语言零歧义的 HTTP 分块协议（Rust 与 Kotlin 均可轻松实现且极易单测）：

- **分块大小**：固定 **4 MiB**（10GB 文件共 2,560 块，位图状态不到 1KB，既能跑满 Wi-Fi 6 / 千兆带宽，断线最多只重传 4MB）。
- **传输流程**：
  1. **初始化/续传协商 `POST /api/v1/transfers/init`**：
     - 发送方提交：`transfer_id`（基于 `file_name + file_size + quick_fingerprint` 确定性生成，便于重发同一文件自动命中续传）、`file_name`、`relative_path`（支持文件夹）、`file_size`、`chunk_size`、`total_chunks`、`file_hash`（可选或完成后校验）。
     - 接收方检查目标目录的临时状态文件（`.localtransfer-tmp/<transfer_id>.part` 与 `.meta.json`）：
       - 若存在未完成记录且元信息匹配，返回已校验通过的 `completed_chunks` 列表（位图/区间），实现**秒级断点续传**。
       - 否则先检查剩余磁盘空间，空间足够则初始化 `.part` 和 `.meta.json` 并返回空列表。
  2. **分块写入 `PUT /api/v1/transfers/{transfer_id}/chunks/{index}`**：
     - 请求头带 `X-Chunk-Sha256`（当前 4MiB 分块的 SHA-256）。
     - 接收方校验分块哈希无误后，按偏移量 `index * chunk_size` 写入 `.part` 文件并更新 `.meta.json` 持久化状态。
     - 支持并发 2~4 个分块流以拉满局域网带宽，同时避免把手机闪存写卡。
  3. **完成校验与原子落盘 `POST /api/v1/transfers/{transfer_id}/complete`**：
     - 接收方确认 `0..total_chunks-1` 全部就绪，校验整文件哈希（若开启）无误后，将 `.part` **原子重命名**为最终文件名（若目标已存在同名文件则自动追加 `(1)`、`(2)` 避让，绝不静默覆盖），删除 `.meta.json`，发送系统完成通知。
  4. **中断、暂停与清理**：
     - 任意一方支持暂停/取消；断网/休眠/重开后，任务留在队列中显示“已中断（可续传）”，网络恢复后支持一键续传或重新拖入同一文件自动续传。
     - 超过 7 天未完成的残留 `.part` 临时文件自动清理。

### 5.5 双向剪贴板同步机制 `[我的建议]`
- **支持类型**：纯文本（UTF-8）与图片（PNG，单张上限建议 20MB，更大图片走文件传输）。
- **接口**：`POST /api/v1/clipboard`，包含 `event_id`、`origin_device_id`、`content_type`、`content_hash`、`timestamp`、数据体。
- **防死循环机制**：接收方写入系统剪贴板前，记录 `last_applied_hash` 并开启 2 秒忽略窗口；本地剪贴板监听器检测到变化时，若哈希与 `last_applied_hash` 一致则直接忽略，彻底杜绝 A↔B 回环。
- **Windows 端实现**：使用 Win32 原生消息窗口 `AddClipboardFormatListener` 事件驱动监听（0 轮询 CPU 占用），检测到新文本/图片且同步开关打开时，自动推送给在线受信手机；支持全局快捷键（如 `Ctrl+Alt+S`）手动即时推送。
- **Android 端实现**：
  - **收（电脑 → 手机）**：前台服务收到后尝试写入 `ClipboardManager`，并弹出一条轻量通知（带“一键复制”按钮，防止部分国产 ROM 在息屏/后台拦截剪贴板写入）。
  - **发（手机 → 电脑）**：提供 3 种免 Root 合规触发方式——(1) 打开 App 到前台自动读取推送；(2) 常驻通知栏点「发送剪贴板到电脑」快捷按钮（拉起透明极速 Activity 在 100ms 内读剪贴板并自动关闭）；(3) 下拉控制中心快捷磁贴 / 系统“分享”文本。

### 5.6 界面草图

**Windows 原生紧凑小窗（点托盘弹出，关窗即销毁）**
```text
┌──────────────────────────────────────────────┐
│ LocalTransfer   ● x300 (已连接 · 192.168.x.x)  ⚙  │
├──────────────────────────────────────────────┤
│  ┌────────────────────────────────────────┐  │
│  │        拖入文件 / 文件夹立即发送        │  │
│  │        或点击选择文件  [发送剪贴板]     │  │
│  └────────────────────────────────────────┘  │
│  [自动同步剪贴板: 开]  [自动接收: 仅受信设备]  │
├──────────────────────────────────────────────┤
│ 进行中 / 最近传输                            │
│  ↑ backup.zip    4.2GB/8.0GB  ██████░░  52%  │
│    85 MB/s                        [暂停][×]  │
│  ↓ IMG_1530.jpg  3.5MB · 已保存  [打开目录]  │
│  📋 剪贴板文本   "https://..."   [复制]      │
└──────────────────────────────────────────────┘
```

**Android 端主界面（原生轻量页）**
```text
┌────────────────────────────────────┐
│ LocalTransfer      ● 后台接收运行中   ⚙ │
├────────────────────────────────────┤
│ 已配对电脑：Chen30 (在线)          │
│ [发送文件]  [发送剪贴板]  [扫一扫]  │
├────────────────────────────────────┤
│ 传输记录                           │
│  ↓ movie.mkv  2.1GB/4.5GB   [续传] │
│  ↑ photo.jpg  3.5MB · 已完成       │
└────────────────────────────────────┘
```
*(通知栏常驻条：`LocalTransfer 运行中 · 已连接 Chen30` `[发送剪贴板]` `[停止服务]`)*

### 5.7 云端构建与交付（GitHub 公有仓库 + GitHub Actions）
针对 **GitHub 公有仓库**（免费不限 Actions 时长）与 **本地无 JDK** 的约束，采用安全且自动化的 CI 设计：
- **触发策略（公有仓库）**：
  - 按路径过滤自动触发：`desktop/**` 或 `protocol-fixtures/**` 变动时自动跑 `build-windows.yml`；`android/**` 或 `protocol-fixtures/**` 变动时自动跑 `build-android.yml`；同时支持手动 `workflow_dispatch` 和版本标签 `v*`。
  - 打 `v*` 标签构建完成后自动创建 GitHub Release，将 Windows 便携 `.zip`、NSIS 安装包与已签名 Android `.apk` 一并挂到 Release 下载页。
- **零 JDK 安全生成固定签名密钥（本地 OpenSSL）**：
  - 为避免私钥出现在公有仓库的任何构建产物或日志中，使用电脑已安装 Git 自带的 `openssl.exe` 本地直接生成 PKCS12 签名密钥（`.p12` 已被 `.gitignore` 忽略，绝不提交进仓库）。
  - 用户将 Base64 与密码填入 GitHub 仓库 Secrets（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）后，所有云端 APK 均用固定签名构建，手机可直接覆盖升级且保留配对信息。
- **Windows 工作流（`build-windows.yml`）**：
  - 运行环境：`windows-latest`（启用 Rust/Cargo 缓存与 `Swatinem/rust-cache` 加速）
  - 步骤：运行 Rust 单元测试与集成测试 → 执行 Tauri v2 Release 构建 → 打包产出**绿色便携压缩包（`.zip`，含单文件 `.exe`）**和 **NSIS 安装包**上传为 Artifacts / Release。
- **Android 工作流（`build-android.yml`）**：
  - 运行环境：`ubuntu-latest`（启用 Gradle 缓存）
  - 步骤：运行 Kotlin 协议/断点续传单元测试 → 读取 Secrets 还原 keystore → 构建正式签名 `.apk` 上传为 Artifacts / Release。

---

## 6. 留给实现阶段决定的细节

以下内容不需要在设计阶段锁死，留给具体实现与计划阶段选择最稳定、云端编译最省心的方案：
- 具体的 Rust crate 与 Android Gradle 依赖版本（优先成熟、编译快、无系统 C 库复杂依赖的纯 Rust/Kotlin 库）。
- Windows 前端小窗的微交互细节与暗色/浅色主题跟随系统实现。
- 传输历史持久化存储选 JSON 文件还是轻量 SQLite。
- Windows 便携包内是否默认预置空 `config.json` 以开启便携模式。
- Android 电池优化白名单引导页的具体文案。
