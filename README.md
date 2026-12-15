# LAN Mesh

局域网多跳 Mesh 通信软件。同一群组内的设备只要存在任意直连链路即可通信，消息可经中间设备多跳转发到达目标，不要求全网互相连通。支持群聊、单聊、文件传输与更新互助，无需互联网与中心服务器。

## 功能特性

- **群组通信**：Windows 创建或加入群后默认参与中继；可以在设置中为所有群或单个群关闭本机转发。Android 每个群只连接一台中继。
- **群管理与头像**：新版创建的群由建群人设置群头像和中继台数上限。直连算 0 台，每台实际转发消息的设备算 1 台。旧版群可继续收发消息；需要签名管理时，由原建群人创建新群并分享新邀请。两端都可以在个人设置中更换或清空各群共用的个人头像。
- **群聊与单聊**：群发消息通过多跳洪泛到达所有成员；单聊通过路径发现建立定向转发路径，仅沿该路径传递，不做全群广播。
- **文件传输**：大文件自动分片发送，支持断点续传（中断后只补传缺失分片），接收完成后用 SHA256 校验完整性。
- **成员状态与昵称**：实时展示成员上线/下线、在线状态，以及直连与多跳可达标记；设置的昵称会广播给群组其他成员，无需对方手动备注。
- **连接保活**：邻居间定时心跳，超时自动判定离线；Leaf 角色断线后指数退避自动重连。
- **多网卡选择**：创建或加入群组时可指定本机网卡，避免系统默认路由选错网络接口；加入群组时的中继发现在所有本机网卡上并行扫描，多网卡环境下发现更快速、更可靠。
- **一键分享码快速加群**：建群方可将群组名、Group ID 与各网卡可连接地址压缩为一段分享码；新设备粘贴分享码即可自动填入加群信息，并自动探测当前可用的中继地址与本机网卡，无需手动逐项输入。
- **客户端自动更新**：程序启动时自动检查新版本，也可手动触发检查；发现新版本后可查看版本号、发布时间与更新说明，确认后自动下载并安装，无需手动下载安装包。
- **更新互助**：下载的更新安装包可分享给局域网群组中的其他设备；接收方完成完整性校验后可一键确认安装，让无法访问更新服务器的受限网络设备也能离线升级。
- **托盘驻留与桌面通知**：最小化后可从任务栏返回。启用关闭到托盘后，关闭窗口会继续收信，可从托盘菜单打开主界面或退出。窗口隐藏或最小化时，通知显示群名和发送者，点击可进入对应会话。关窗行为和通知均可在设置中调整。
- **Windows 托盘未读提醒**：群聊闪群头像，单聊闪对方头像。鼠标移到托盘图标上可查看未读条数和最新摘要，点击一行进入对应聊天。「查看全部」打开未读会话列表，「忽略全部」只停止本轮托盘提醒，保留未读标记。可在设置中单独关闭托盘提醒。
- **离线分发**：Windows 端可打包为 NSIS 单文件安装程序，体积经 LTO 与符号裁剪优化。

Android 客户端以 Leaf 身份加入已有群组。一个前台服务同时维护多个群组，支持发现与手动加入、成员列表、群聊、私聊和文件收发。手机每天启动时最多检查一次官方更新，也可在「设置」中手动检查、查看更新说明和下载 APK。校验通过后，由系统提示确认安装。

## 前置条件

- **操作系统**：Windows 10/11（客户端基于 Tauri，依赖系统 WebView2，Win10/11 通常已预装）。
- **Rust 工具链**：使用 `edition = "2024"`，需较新版本的 stable Rust（含 MSVC 目标）。
- **Tauri CLI 2.x**：通过 `cargo install tauri-cli --version "^2"` 安装，或使用项目脚本调用。
- **PowerShell**：打包脚本基于 PowerShell（Windows 自带）。

## 快速开始

```bash
# 克隆后进入客户端目录，开发模式运行（会自动准备前端产物并启动窗口）
cd tauri-app
cargo tauri dev
```

启动后在界面中：选择网卡 → 创建群组（或发现并加入已有群组）→ 即可开始群聊/单聊与文件传输。

## Android 客户端

在 [Releases](https://github.com/silevilence/lan_mesh/releases/latest) 下载 `LAN.Mesh_<版本>_android.apk`，在手机上打开即可安装。同一个 APK 支持 ARM64 手机和 x86_64 模拟器；后续正式版可直接覆盖升级。曾经安装自行构建的调试版时，Android 可能提示签名冲突，请先另存需要的文件，再卸载调试版并安装正式版。

支持 Android 8.0（API 26）及以上的 ARM64 和 x86_64 设备。构建使用 JDK 17、Android SDK Platform 35、Build Tools 35.0.0、NDK 27.2.12479018，以及 Rust 的 `aarch64-linux-android` 和 `x86_64-linux-android` 目标。将 `JAVA_HOME` 和 `ANDROID_HOME` 指向已有安装。Gradle wrapper 会为两种架构编译并打包 JNI 库。

```powershell
cd android-app
.\gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

在 Windows 客户端创建群组后，手机连上同一局域网，打开“加入群组”。可以从“附近群组”选择，也可以粘贴 Windows 分享码或完整的中继地址。在首页「设置」中修改昵称后，各群共用该昵称。点击成员即可私聊，首页的未读提示也能直接打开对应对话。切换群或聊天对象后，未发出的文字会留在原输入框。

手机退到后台后，前台服务继续收信。连接通知显示在线群组数，可以在“后台连接设置”里查看通知权限和电池设置。退出最后一个群组会停止连接服务。允许识别 Wi-Fi 后，手机记住成功连到各群的网络。换网时仍能通信的会话会保留；断开后只在已知网络自动重连。首次使用、旧群或无法读取网络名称时，进入群组点「在当前网络连接」。

选择“发送文件”后，先核对文件名和收件人，再点“确认发送”。传输中可在该文件上点“停止发送”，已经发出的部分无法撤回。接收文件通过 SHA256 校验后，可在聊天中读文本、看图片或播放视频。点“另存为”可把缓存副本复制到所选位置。运行期间每小时清理已满 7 天的附件缓存。群组身份与中继地址可在重启后恢复。聊天记录、续传状态和待导出文件只在本次会话中可用。

Windows 中继与 Android 模拟器的自动化互通测试见[互通验收说明](android-app/acceptance/README.md)。

## 构建与生产运行

```bash
cd tauri-app

# 标准构建（生成 NSIS 安装包到 src-tauri/target/release/bundle/nsis/）
cargo tauri build

# 瘦身发布构建（opt-level=z、LTO、strip、panic=abort，产物更小）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/dist.ps1
```

前端为原生 HTML + JavaScript，无打包步骤：`scripts/prepare-dist.ps1` 仅将 `index.html` 与 `src/main.js` 复制到 `dist/` 供 Tauri 嵌入。

## 测试

核心库包含会话隔离、消息去重、路径发现等单元测试，桌面端 Rust 后端另有版本比较、事件序列化等少量单元测试：

```bash
cargo test -p core
cargo test -p core-ffi
cargo test -p lan-mesh-tauri
```

## 项目结构

```
lan_mesh/
├── Cargo.toml              # workspace 容器（声明 core / core-ffi / tauri-app）
├── core/                   # 核心通信库（网络 / 协议 / 路由 / 文件传输，不含 UI）
│   └── src/                # protocol.rs / frame.rs / session.rs / file_transfer.rs
├── core-ffi/               # Android Leaf JNI 绑定、事件与文件适配
├── android-app/            # Android 客户端（Kotlin / Compose / 前台服务）
├── tauri-app/              # Windows 客户端
│   ├── index.html          # 前端入口
│   ├── src/main.js         # 前端逻辑（原生 JS，无框架）
│   ├── scripts/            # 打包 / 发布脚本（PowerShell）
│   └── src-tauri/          # Tauri 后端（Rust，转调 core 接口）
└── ROADMAP.md              # 任务分解与进度
```

## 技术栈

| 层 | 技术 | 版本 |
|---|---|---|
| 核心库语言 | Rust（edition 2024） | — |
| 异步运行时 | tokio（features = full） | 1.52.3 |
| 序列化 | serde + serde_json（JSON，内部标签区分消息类型） | 1.0.228 / 1.0.150 |
| 唯一标识 | uuid（v4） | 1.23.4 |
| 文件分片编码 | base64（内嵌 JSON） | 0.22.1 |
| 完整性校验 | sha2（SHA256） | 0.10.9 |
| 传输层 | TCP（4 字节大端长度前缀 + JSON 体）/ UDP（设备发现广播） | — |
| Windows 客户端 | Tauri | 2 |
| 前端 | 原生 HTML + JavaScript（无框架、无打包器） | — |
| 安装包 | NSIS | — |
