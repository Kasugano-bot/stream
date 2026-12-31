---
description: "PureStream (流光直播) 项目工程索引、分支生命周期治理、本机 CI 红线与 Swarm 模块边界指南。"
---

# PureStream (`流光直播`) 项目工程规范与文档索引 (`AGENTS.md`)

本文件为 **PureStream**（`io.github.kasuganobot.stream`）仓库的项目级智能体工程索引与强制行为准则。任何进入本仓库的智能体、子智能体或 `/swarm` 工作节点在开展调研、编码、合流与发版前，应首先检索以下索引并严格遵守工程红线。

---

## 1. 项目文档与工具脚本总索引 (Documentation & Tooling Index)

| 文档 / 脚本路径 | 核心定位与查阅时机 |
| :--- | :--- |
| [`README.md`](README.md) | 项目特性总览、本机 JDK 21 / Android SDK 环境要求、Deep-Link 命令行直达调试及应用内公私仓自更新说明。 |
| [`docs/MACOS.md`](docs/MACOS.md) | Apple Silicon 原生应用、快捷键、播放与录制、跨端备份、测试及签名。三端发版使用 `./scripts/local-ci.sh ci --all` 与 `./scripts/local-ci.sh release vX.Y.Z`。 |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | **架构与协议白皮书**：整体分层、统一 `LivePlatformExtractor` / `DanmakuClient` 契约、B站/虎牙/斗鱼/抖音/快手/Twitch/Kick 七大平台 2026 防断流签名、弹幕接收与解析、Media3 软硬解 + FLV 无缝续期拼接、高刷精灵弹幕与崩溃安全录像设计。 |
| [`docs/BRANCH_MANAGEMENT.md`](docs/BRANCH_MANAGEMENT.md) | **Git 分支管理与多智能体工作流规范（必读）**：`main` 主干唯一常驻原则、短生命周期主题分支命名（`feat/*`、`fix/*`、`perf/*`）、Swarm 隔离工作区不推远端与**合流即删（禁止遗留已合并分支）**闭环。 |
| [`CHANGELOG.md`](CHANGELOG.md) | 遵循 Keep a Changelog 与 SemVer 2.0.0 的版本演进记录；每次发版前必须同步补齐对应 `[X.Y.Z]` 章节（发版脚本自动提取该章节作为 GitHub Release Notes）。 |
| [`scripts/local-ci.sh`](scripts/local-ci.sh) | **唯一官方 CI / 编译 / 发版 / 分支清理入口**：支持 `ci`、`test`、`build`、`release <vX.Y.Z>` 与 `prune-branches [--local-only]`。 |

---

## 2. 源码包所有权索引（Swarm 并行分片边界参考）

在执行 `/swarm` 或并行 `invoke_subagent`（`Workspace: "branch"` / `"share"`）时，应按以下无耦合包边界分配独占写入所有权，确保合流零冲突：

| 模块包路径 (`app/src/main/java/io/github/kasuganobot/stream/`) | 职责边界与关键类 | 对应单测目录 (`app/src/test/.../`) |
| :--- | :--- | :--- |
| `core/model/`、`core/platform/`、`core/proto/`、`core/network/`、`core/json/`、`core/text/`、`core/media/`、`core/log/` | 跨平台领域模型与七平台链接口令解析（`LiveModels`）、统一提取器与并发注册表（`LivePlatformExtractor`）、零重复拉流共享分流契约（`LiveStreamTap`）、共享 RFC 8216 HLS 解析器（`HlsPlaylistParser`）、共享宽松 JSON 与文本/颜色/过期解析基座（`FlexJson`、`LiveTextUtils`、`PlatformCookieUtils`）、零依赖零拷贝 Protobuf 线格式编解码（`ProtoWireCodec`）、可取消协程请求与预分配限长读流/双栈 TLS（`OkHttpCoroutines`、`NetworkClientFactory`）、3MB 双段零分配懒快照日志与全平台凭证脱敏（`RollingFileLogger`、`LogSanitizer`、`DiagnosticHttpInterceptor`）。 | `core/log/`、`core/proto/`、`core/platform/` |
| `platform/bilibili/` | WBI / `w_webid` 签名、按 `deliveredQn` 过滤真 4K/原画PRO、P2P 节点（`.szbdyd.com`/裸 IP/`mcdn`）降权、游客回退、16B Brotli/Zlib WebSocket 弹幕接收。 | `platform/bilibili/` |
| `platform/huya/` | 纯 Kotlin JCE/Tars 编解码、HTTPS WUP 并发令牌与 `$0..$3` 动态模板、匿名 WUP 防 125s 断流、`-imgplus` 剥离原画、官方 UDB 扫码、回放 HLS、Tars 双指令弹幕接收。 | `platform/huya/` |
| `platform/douyu/` | 零 JS 白盒密钥 MD5 链、Cookie 卫生与 3 段 JWT 过期校验、`scdn*` P2P 自动驱逐、游客高码率回退、原生 TCP 小端 STT 弹幕接收。 | `platform/douyu/` |
| `platform/douyin/` | 零 JS 国密 SM3 + 降序乘法 RC4 `ABogusV2`（`dhzx`）、`ttwid` 自举、`web/enter` + 零 Cookie H5 `reflow` 双通道解析、虚标原画去重、40 行纯算法 WebSocket Protobuf 弹幕与 `login.douyin.com` P-256 官方纯 HTTP 扫码登录。 | `platform/douyin/` |
| `platform/kuaishou/` | 平衡括号 `__INITIAL_STATE__` 解析、防频控单次访问 30 分钟访客 `did` 会话与 1.2s SSR 节流、最高 8M H.264 多 CDN + 网宿 HLS `sidc` 修复、WebSocket Protobuf（含 AES-128-CBC）+ 移动增量 Feed 双引擎弹幕、`id.kuaishou.com` 4s 长轮询官方扫码登录。 | `platform/kuaishou/` |
| `platform/twitch/` | 100% 免登录双公开 `Client-Id` Raw GraphQL、`popout` 零前贴片播放令牌、`usher/v2` `av1,h265,h264` 不封顶多编码（4K/2K/1080p60）HLS 原画解析与匿名 `justinfan` IRCv3 WebSocket 弹幕。 | `platform/twitch/` |
| `platform/kick/` | 100% 免登录双通道发现、`search.kick.com` 聚合搜索、AWS IVS `chunked` 无损 Source 原画不封顶 HLS 解析与 2026 `realtime/connection` 动态密钥协商 Pusher WebSocket 弹幕。 | `platform/kick/` |
| `player/` | Media3 `StreamPlayerController`（实现 `LiveStreamTapProvider` 零阻塞流复用、2s 双模卡顿自愈、通话 `AudioFocus` 暂挂与挂断追直播边沿、HLS/FLV `1.04x` 锁音高无感追帧）、`HlsStreamTapHub` + `TeeingHlsDataSource`（`#EXT-X-MAP` 内存缓存与完整 EOF 分片零阻塞分流）、`LiveVideoSurface`（`SurfaceView` HWC 零拷贝叠加层 + `COVER` `TextureView` 回退）、`LivePlaybackService`（Android 16/17 `mediaPlayback` 前台服务）、`SeamlessFlvRenewalDataSource` + `FlvTagSplicer`（首段 Tag 对齐、引导头无锁快照与带内 `SPS/PPS` 拼接）。 | `player/` |
| `danmaku/` | `DanmakuSpriteCache`（4MB 字节上限预烘焙 `ImageBitmap` 精灵缓存）、`DanmakuLaneAllocator`（纯 Kotlin 对象池、满轨 O(1) 短路与刷屏合并）、`DanmakuStage`（单次 Quad Blit、固定弹幕零 VSYNC 空转与空闲 0% CPU 挂起）。 | `danmaku/` |
| `recorder/` | `LiveStreamRecorder`、`FlvRecordingMuxer` 与 `SharedStreamTapQueues`（零额外连接复用播放器单流落盘、中途 `0 ms` 关键帧重基、有界背压队列、停止/来电无缝独立桥接续录及 HLS TS/fMP4/LL-HLS `#EXT-X-PART` 单调去重整片落盘）。 | `recorder/` |
| `data/`、`updater/` | DataStore 偏好、登录健康度 CAS 持久化与用户库（`AppPreferencesRepository`、`UserLibraryRepository`）、SAF JSON 备份（`BackupManager`）、公私仓通用应用内更新器（`GithubReleaseUpdater`）。 | `data/`、`updater/` |
| `ui/`、`di/`、`MainActivity.kt`、`PureStreamApp.kt` | Material 3 Expressive 自适应界面、独立 `:login` 进程 WebView 登录隔离与即焚回收（`WebViewLoginActivity`、`IsolatedProcessLifecycle`）、五平台零轮询会话巡检与原地热升级协调器（`PlatformSessionCoordinator`、`RealStreamUiBridge`）、有界列表与分类 TTL 单飞缓存协调器（`UiFeedCacheCoordinator`）、`movableContentOf` 无损全屏/PiP 迁移、画中画停止与开始播放（`PiPPlaybackAction`）、`BoundLiveChatPanel` 批处理零重组隔离、3 态无闪烁 LTPO 动态帧率、Coil 3 紧凑缓存与 `onTrimMemory` 显存回收。 | `ui/`、`di/` |

---

## 3. 项目强制工程红线 (Mandatory Project Guardrails)

1. **分支生命周期红线（合流即删，零僵尸分支）**：
   - 严格遵循 [`docs/BRANCH_MANAGEMENT.md`](docs/BRANCH_MANAGEMENT.md)：`main` 是仓库唯一长期常驻分支，历史版本仅通过 `vX.Y.Z` Git Tag 留存。
   - 所有短生命周期分支（含手动分支与 Swarm/Subagent 隔离工作树分支）**默认不推送远端**；一旦合并入 `main` 并通过验证，**必须在当前任务内立即删除已合并分支并清理失效工作树**（执行 `git branch -d <branch>` 或一键运行 `./scripts/local-ci.sh prune-branches`），严禁将已合并分支遗留在本地或 `origin`。
2. **100% 本机 CI 与本机签名发版红线**：
   - 云端 GitHub Actions 已永久停用，**严禁创建、恢复或启用 `.github/workflows/`**。
   - 所有 Android Lint 静态审查（`lintRelease`）、单元测试（含七大平台协议测试与国内五大平台实网探测）、R8 混淆编译、V3 正式密钥签名（读取本地未跟踪的 `keystore.properties`）及 GitHub Release 上传均在本机通过 `./scripts/local-ci.sh` 完成，且产物须通过 `zipalign -c -P 16 -v 4`（Android 17 16KB 页对齐）校验。
3. **性能优先与低发热设计红线**：
   - 性能优化与 RAM 占用发生权衡时，**优先保障高帧率流畅度、低直播延迟与低手机发热**（有界缓存须在退房或 `onTrimMemory` 时主动释放）。
   - 严禁向全局高频状态流（如 `LiveRoomUiState`）直接塞入逐条弹幕等高频突变字段导致全屏播放器重组或高频跨进程 Binder IPC。
4. **Android 模拟器强制无头与静音运行红线**：
   - 本机启动任何 Android 虚拟机 / 模拟器（AVD）进行调试或验证时，**必须一律采用无头模式（`-no-window`）并禁用宿主机音频转发（`-no-audio`）**，例如：
     `emulator -avd PureStream_API37 -no-window -no-audio -no-boot-anim -no-metrics`
   - 严禁以桌面 GUI 窗口方式启动模拟器，或将模拟器音频转发至宿主机扬声器。
