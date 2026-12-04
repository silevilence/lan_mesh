# AGENTS.md

本文件为 AI 编码代理(以及人类协作者)提供本项目的上下文说明、结构约定与操作规范。开始任何任务前请先阅读本文件。

## 项目概述

局域网 Mesh 通信软件。群组内允许任意数量设备加入,设备间只要存在任意直连链路即可,消息通过多跳转发到达目标(不要求全连通网状)。支持群发文本/文件消息、限定范围内的单聊与群组内更新包互助分发。

- **Windows 端**:可作为 Relay(多连接中继)或 Leaf(单连接叶子)角色,使用 Tauri 框架。
- **Android 端**:固定为 Leaf 角色,仅维护单条连接,不承担多路转发/路由发现职责。
- **序列化**:统一使用 JSON(serde + serde_json),不使用 Protobuf 等二进制格式。
- **传输层**:TCP,应用层自行处理帧边界(长度前缀)。

## 技术栈与版本约束

| 项 | 选型 | 版本 | 硬约束 |
|---|---|---|---|
| 语言 | Rust | `edition = "2024"` | 全 crate 统一,不得降级 |
| 异步运行时 | tokio(`features = full`) | 1.52.3 | 禁止引入 async-std 等其他运行时 |
| 序列化 | serde + serde_json | 1.0.228 / 1.0.150 | 统一 JSON,禁止 Protobuf 等二进制格式 |
| 消息类型区分 | serde 内部标签(`#[serde(tag = "type")]`) | - | 不使用外部标签或数字枚举 |
| 唯一标识 | uuid(`v4`,`serde`) | 1.23.4 | 设备/群组/消息/文件/邻居 ID 一律走 UUID 封装类型,禁止裸用字符串 |
| 文件分片编码 | base64 | 0.22.1 | 二进制分片内嵌 JSON(`#[serde(with = "base64_data")]`),全项目统一,禁止混用其他编码 |
| 完整性校验 | sha2 | 0.10.9 | 文件接收完成后用 SHA256 校验 |
| 帧格式 | 4 字节大端长度前缀 + JSON 体 | - | 长度前缀统一大端序,读写工具仅放在 `frame.rs`,不得在多处重复实现 |
| Windows 客户端 | Tauri | 2 | 后端通过本地路径依赖 `core`,禁止在 `tauri-app` 内重实现网络/协议逻辑 |
| 前端 | 原生 HTML + JavaScript | - | 无框架、无打包器;不引入重型状态管理库 |
| 安装包 | NSIS | - | 通过 `scripts/dist.ps1` 瘦身构建 |

关键常量(实际取值,修改前评估影响范围):`DEFAULT_TTL = 8`、`DISCOVERY_PORT = 37020`、`FILE_CHUNK_SIZE = 64 KiB`、`MAX_FRAME_LEN = 16 MiB`、消息去重缓存有效期 `MESSAGE_ID_TTL = 300s`。

## Workspace 结构

```
/                       # workspace 根,仅包含 Cargo.toml(workspace 容器)与本文件
├── core/               # 核心通信库(lib crate),网络/协议/路由/文件传输逻辑,不含任何UI代码
├── core-ffi/           # Android Leaf 专用 JNI 绑定、事件与文件适配
├── tauri-app/          # Windows 客户端(Tauri 2 壳 + 原生 JS 前端),已完成
└── android-app/        # Android 客户端(Kotlin + Compose),单一前台服务运行多组 Leaf 会话
```

## 通用规则

1. **角色能力边界严格区分**。任何时候新增代码前,先确认该逻辑属于 Relay 专属、Leaf 专属,还是两者共用:
   - Relay 专属能力(多网卡绑定、监听、洪泛转发、路由发现中转)**不得**编译进 `core-ffi`(Android 侧禁止暴露)。
   - Leaf 专属能力(唯一连接、断线重连)在 `core` 中实现后由 `core-ffi` 选择性暴露。
2. **单个代码文件尽量不超过 1000 行**。超过时优先按职责拆分模块;确有特殊原因必须超过的,在文件头部注释说明原因与后续拆分条件。

## Git提交规范

### 格式

```
<emoji> <type>(<scope>): <subject>

<body>

<footer>
```

- **emoji**：视觉分类标识，必须使用
- **type**：`feat` / `fix` / `refactor` / `docs` / `test` / `chore` / `style` / `perf`
- **scope**：可选，如 `(opds)`、`(spider)`、`(api)`、`(web)`
- **subject**：中文标题，概括变更内容，首字无需空格
- **body**：英文或中英文混排，每行为一个 `- ` 开头的条目，描述具体变更
- **footer**：可选的 `Refs:` 或 `BREAKING CHANGE:`

### Emoji 对照表

| Type | Emoji | 含义 |
|---|---|---|
| `feat` | ✨ | 新功能 |
| `fix` | 🐛 | Bug 修复 |
| `refactor` | ♻️ | 代码重构 |
| `docs` | 📚 | 文档变更 |
| `test` | 🧪 | 测试相关 |
| `chore` | 🔧 | 工程化/依赖/配置 |
| `style` | 🎨 | 代码格式/样式 |
| `perf` | ⚡ | 性能优化 |
| `wip` | 🚧 | 进行中（仅临时使用，合并前必须 squash） |

### 示例

```
✨ feat(opds): 实现 OPDS 基础层——可见性控制与 EPUB 制品生命周期

- DB: add opds_visible, content_updated_at, epub_compiled_at columns
- Repository: add OPDS CRUD methods
- OpdsCompilationService: new cron-based scheduler

Refs: ROADMAP OPDS 书源服务构建与分发
```

```
🐛 fix(api): 修复定时更新策略变更后调度器未正确重载的并发问题
```

```
📚 docs: 添加 OPDS 书源服务任务到路线图
```

### 约定

- 多条变更在同一提交中时，`subject` 概括主要变更，`body` 逐条列举
- 每行 body 以 `- ` 开头，长度不超过 72 字符（英文）或适当截断
- **禁止**仅重复文件列表而无语义描述的提交
- **禁止**在提交消息中包含内部指令或占位符（如 "TODO"、"TBD"）


## 核心库(core)开发规范

- `core/src/lib.rs` 只作为 crate 入口,负责声明模块与 re-export 公开 API;具体实现按职责拆到独立模块文件中。当前约定:
  - `protocol.rs`: ID、消息结构、序列化辅助、时间戳辅助。
  - `frame.rs`: "4字节长度前缀 + JSON消息体"帧读写与帧错误。
  - `session.rs`: 会话、连接、路由、成员状态、Relay/Leaf 行为。
  - `file_transfer.rs`: 文件分片读写、断点续传、SHA256 校验、更新包元数据消息构造。
  - `session/tests.rs`: core 单元测试,可访问会话内部状态验证隔离与路由行为。
- 新增 core 代码时优先放入已有职责模块;只有出现稳定的新职责边界时才新增模块,避免把实现重新堆回 `lib.rs`。
- 异步运行时统一使用 `tokio`,禁止引入其他异步运行时(如 async-std)造成运行时冲突。
- 所有消息结构体通过 `serde` 派生 `Serialize`/`Deserialize`,消息类型区分使用 `#[serde(tag = "type")]` 内部标签,不使用外部标签或数字枚举。
- 网络字节序列使用"4字节长度前缀 + JSON消息体"的帧格式,长度前缀统一大端序,读写工具函数放在同一模块,不要在多处重复实现。
- 文件二进制分片在 JSON 消息中的编码方案以任务分解文档任务02中的选型结论为准,选定后全项目统一,不要出现两种编码方式混用。
- 去重缓存、路径缓存等状态,禁止使用全局静态变量(`static`/`lazy_static` 全局单例),必须挂载在会话实例(Session)结构体上,保证同一进程内多群组会话状态互相隔离(参考任务05"多会话并存验证")。
- 公开给 `core-ffi` 和 `tauri-app` 的接口保持精简且语义明确,内部实现细节(如具体的洪泛算法)不应通过公开接口暴露。

## Windows 客户端(tauri-app)开发规范

- Rust 后端通过本地路径依赖引用 `core` crate,禁止在 `tauri-app` 内重新实现任何网络/协议逻辑。
- 所有 Tauri command 只做参数校验与转调 `core` 接口,不写业务逻辑。
- 前端与后端之间的实时更新(新消息、成员上下线、传输进度)使用 Tauri 事件系统主动推送,禁止使用前端定时轮询后端状态。
- 前端技术栈无强制要求,但需保持轻量,不引入重型状态管理框架(需求规模不大)。
- `src-tauri/src/` 模块职责(新增代码优先放入已有职责模块):
  - `lib.rs`:Tauri 应用入口,注册插件(`tauri-plugin-updater`)、状态与 command handler,声明 `DEFAULT_TTL`/`DISCOVERY_PORT` 常量。
  - `commands.rs`:全部 Tauri command,仅做参数校验与转调 `core` 接口。
  - `events.rs`:`forward_events` 作为 Tauri adapter 将 `GroupEvent` 转发为前端事件,并处理文件/更新包分片接收组装、断点续传重发。
  - `updates.rs`:`check_update`/`install_update` 命令、保留安装包存储(`RetainedUpdatePackage`)、接收更新包的版本校验与本地安装执行;待安装更新暂存于 `PendingUpdate` 状态。
  - `transfers.rs`:`send_file_from_client` 统一文件发送路径,`send_file` 与 `share_retained_update_package` 共用。
  - `groups.rs`:群组 lifecycle deep module,统一拥有创建/加入/恢复/重试/移除、按群组串行、runtime registry、事件任务、可用性与后台自动重连;对 caller 仅暴露快照和不可变 runtime handle。
  - `persistence.rs`:`groups` module 的内部 JSON 持久化 implementation(app_local_data_dir 下 `groups.json`),其他 module 不直接访问。
  - `notifications.rs`:窗口隐藏时的新消息 Windows 桌面通知,点击通知打开主界面。
  - `tray.rs`:托盘图标与菜单、关闭窗口时按设置驻留托盘、主窗口显示/隐藏；最小化保留任务栏入口。
  - `state.rs`:`AppState` 持有 `Groups` handle 与 `SentFiles`/`ReceivedFiles`/`ReceivedUpdatePackages` 等跨 command 共享状态;不保存后端 active group。
  - `network.rs`:网卡枚举、广播发现目标计算、地址解析、多网卡并行发现的绑定地址计算。
  - `views.rs`:面向前端的序列化视图结构与转换函数。
  - `ids.rs`:ID/角色/错误等参数解析与格式化辅助。
- 自动更新相关约束:启动时仅检查并提示,不得静默下载/安装/重启;下载安装必须经用户确认,安装完成后由用户选择是否重启。updater 公钥写在 `tauri.conf.json`,私钥与密码仅通过 GitHub Actions Secrets 注入,禁止提交到仓库。
- 更新互助约束:更新分享的唯一来源是"保留安装包"(`get_retained_update_package`,官方更新流程安装前保存的最新一份安装包);接收端安装前必须通过 SHA256 完整性校验,且包版本必须严格高于当前版本,不得安装同版本或旧版本。

## Android 客户端(android-app)开发规范

- 通过 JNI 调用 `core-ffi` 暴露的接口,Kotlin 侧不重复实现网络协议逻辑。
- 长连接与消息收发必须运行在前台服务中,禁止依赖普通后台线程或 WorkManager 做长期连接保活。
- 涉及设备发现的多播操作必须正确获取与释放 `MulticastLock`,注意不同 Android 版本行为差异。
- 文件读写遵循分区存储(Scoped Storage)规范,不假设有任意路径的文件系统访问权限。
- Android 端界面不提供"创建群组"入口,仅提供"加入群组"(自动发现 + 手动输入IP)。

## 接口参考

以下为当前已实现的公开接口,新增功能应复用而非重复实现。

### core 公开 API(`core/src/lib.rs` re-export)

- 标识类型:`DeviceId`、`GroupId`、`MessageId`、`FileId`、`NeighborId`(均基于 UUID 封装,`#[serde(transparent)]`)。
- 角色与目标:`DeviceRole`(`Relay`/`Leaf`)、`MessageTarget`(`Broadcast`/`Device { device_id }`)。
- 消息:`Message` 枚举(内部标签 `#[serde(tag = "type")]`),变体 `Text`/`FileChunk`/`FileResumeRequest`/`UpdatePackage`/`Heartbeat`/`MemberChanged`/`RouteDiscoveryRequest`/`RouteDiscoveryResponse`,各含 `header: MessageHeader` 与对应 payload。
- 序列化辅助:`message_to_json`、`message_from_json`、`now_timestamp_ms`、`encode_file_chunk_data`、`decode_file_chunk_data`。
- 帧(`frame.rs`):`MAX_FRAME_LEN`、`FrameError`、`write_message_frame`、`read_message_frame`。
- 会话(`session.rs`):`Session` 关键方法 `new`/`with_config`/`create_group`/`join_group`/`subscribe`/`role`/`device_id`/`listen`/`connect`/`send_message`/`broadcast_message`/`route_message`/`send_group_message`/`send_group_message_with_nickname`/`send_direct_message`/`send_direct_message_with_nickname`/`discover_route`/`routes`/`members`/`neighbors`/`announce_member_change`/`announce_nickname`/`member_changed_message`/`start_relay_announcement`/`discover_relays`/`destroy`;事件类型 `SessionEvent`(`NeighborOnline`/`NeighborOffline`/`MessageReceived`);快照 `NeighborSnapshot`/`MemberSnapshot`/`RouteSnapshot`/`RelayAnnouncement`;配置与错误 `ConnectionConfig`/`NetworkError`。
- 文件传输(`file_transfer.rs`):`FILE_CHUNK_SIZE`、`FileChunkReader`、`FileAssembler`、`FileAssemblyStatus`、`FileTransferError`、`resend_file_chunks`、`file_resume_request_message`、`update_package_message`、`sha256_file`。

### Tauri commands(`tauri-app/src-tauri/src/commands.rs` + `updates.rs`)

每个 command 仅做参数校验并转调 `core` 接口,不写业务逻辑(`updates.rs` 中的更新检查/安装命令除外,它们转调 `tauri-plugin-updater` 或执行本地安装):

- 会话与消息:`create_group`、`discover_relays`、`join_group`、`close_session`、`list_saved_groups`、`activate_saved_group`、`retry_saved_group`、`delete_saved_group`、`send_group_text`、`send_direct_text`、`announce_nickname`。
- 文件传输:`send_file`、`resume_file_transfer`、`request_file_resume`、`pick_file`、`save_temp_file`、`save_file_as`。
- 状态与网络:`get_members`、`get_connection_status`、`list_network_interfaces`、`probe_relay_addr`(用于分享码解析时从候选中继地址探测可用项并回填本机网卡)、`app_version`。

需要已连接群组的 command(`close_session`、消息发送、文件发送/续传、成员与连接状态查询)必须显式接收 `group_id`;active group 仅属于前端选择状态,不得在 Rust 后端恢复隐式全局指针。
- 托盘与通知(`tray.rs`/`notifications.rs`):`set_close_to_tray`、`open_main_window`、`is_main_window_visible`、`set_notifications_enabled`。
- 自动更新与更新互助(`updates.rs`):`check_update`(检查并暂存待安装更新,返回版本号/发布时间/更新说明)、`install_update`(下载并安装已暂存的更新,由用户确认后重启)、`set_retain_installer`、`get_retained_update_package`、`share_retained_update_package`(向指定群组发送保留安装包)、`install_received_update_package`(校验并启动本地安装,退出应用)。

### 前端事件通道(`tauri-app/src-tauri/src/events.rs`)

核心库事件经 `forward_events` 转发到前端,前端通过 `tauri.event.listen(...)` 订阅,禁止轮询:

`mesh://neighbor-online`、`mesh://neighbor-offline`、`mesh://message-received`、`mesh://member-changed`、`mesh://transfer-progress`、`mesh://groups-changed`、`mesh://update-package-ready`、`mesh://notification-opened`。

## 构建与验证命令

```bash
# 初始化/编译核心工作区
cargo build

# 运行核心库测试(会话隔离、去重、路径发现等单元测试)
cargo test -p core

# 运行桌面端 Rust 单元测试(updates.rs/events.rs/commands.rs 中的 #[cfg(test)] 模块)
cargo test -p lan-mesh-tauri

# Windows 客户端本地开发运行
cd tauri-app && cargo tauri dev

# Windows 客户端构建
cd tauri-app && cargo tauri build

# Windows 客户端瘦身发布构建(NSIS, opt-level=z / LTO / strip)
cd tauri-app && powershell -NoProfile -ExecutionPolicy Bypass -File scripts/dist.ps1

# Android 构建、JVM 测试与 lint（Gradle 自动编译 ARM64 / x86_64 JNI 库）
cd android-app && ./gradlew assembleDebug testDebugUnitTest lintDebug

# 单独验证 Leaf 构建与 JNI 适配
cargo test -p core-ffi
```

## 测试规范

- 单元测试集中在 `core/src/session/tests.rs`,可直接访问会话内部状态,验证会话隔离、消息去重、路径发现等行为。
- 桌面端 `tauri-app/src-tauri` 的 `updates.rs`/`events.rs`/`commands.rs` 内含少量 `#[cfg(test)]` 单元测试(如版本比较、序列化视图、更新包匹配)。
- 运行:`cargo test -p core`(核心库)、`cargo test -p lan-mesh-tauri`(桌面端)。
- 修改 `session.rs` 内部结构后,优先补/调对应测试,保证多会话状态隔离与路由行为不回归。

## 发布流程

- 发布版本号只维护两处,必须保持一致:`tauri-app/src-tauri/Cargo.toml` 的 `[package] version` 与 `tauri-app/src-tauri/tauri.conf.json` 的 `version`。
- 打 `v*`/`V*` 标签会触发 `.github/workflows/release.yml`。CI 校验版本并提取更新说明，在同一份 Release 草稿上传 Windows 安装包、更新签名、更新清单与 Android APK，上传全部成功后公开。
- Android 的 `versionName` 读取 Tauri 配置，`versionCode` 按 `major × 1,000,000 + minor × 1,000 + patch` 递增。正式 APK 包含 arm64-v8a 和 x86_64。使用仓库 Actions Secrets `ANDROID_RELEASE_KEYSTORE_BASE64`（PKCS12，别名 `lan-mesh`）与 `ANDROID_RELEASE_STORE_PASSWORD` 签名，发布脚本校验既有证书指纹，以便用户覆盖升级。

## 提交前检查清单

- [ ] 是否明确对应任务分解文档中的某一个顶层任务编号
- [ ] 是否未跨越角色边界(Relay 逻辑未混入 Leaf/core-ffi)
- [ ] 是否复用了前置任务已提供的接口,而非重复实现
- [ ] `cargo build` 与相关 `cargo test` 是否通过
- [ ] 任务分解文档中对应条目是否已勾选更新

## Agent skills

### Issue tracker

Issues live as markdown files under `.scratch/<feature-slug>/` (local-markdown tracker; no PR triage surface). See `docs/agents/issue-tracker.md`.

### Triage labels

Default vocabulary: `needs-triage` / `needs-info` / `ready-for-agent` / `ready-for-human` / `wontfix`, recorded as a `Status:` line in each issue file. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context layout: one `CONTEXT.md` + `docs/adr/` at the repo root. See `docs/agents/domain.md`.
