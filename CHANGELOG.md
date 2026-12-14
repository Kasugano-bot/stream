# 更新日志 (Changelog)

本项目所有重要版本变更均记录于此文档。

日志格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 规范，版本号遵循 [语义化版本 2.0.0 (Semantic Versioning)](https://semver.org/lang/zh-CN/)。

---

## [1.0.2] - 2026-12-14 — 根治虎牙 5 分钟断流、画质/线路全滚动与卡顿 2 秒自恢复版 (Anti-Cutoff & Resilience Release)

### 修复与协议深度加固 (Fixed & Anti-Cutoff Hardening)
- **彻底根治虎牙每 5 分钟（285 秒）自动断流卡住与 `al.flv.huya.com InterruptedException` 报错问题**：
  - **解除非斗鱼流 285 秒强制预切换**：修复 `SeamlessFlvRenewalDataSource` 与 `LiveStreamRecorder` 此前对所有带 `expiresAtEpochSec` 平台统一套用 `285s / 282s` 预切换阈值的缺陷，现严格仅对未登录匿名斗鱼流启用 285 秒预续期，虎牙、B 站与已登录斗鱼保持健康长连接不断流。
  - **`FlvTagSplicer` 时间戳归零 (`ts = 0`) 与跨 CDN 偏移实时重基**：针对虎牙/B站等 CDN 新建 HTTP-FLV 连接时将 FLV Tag 时间戳重置为 `0` 导致旧版 `tag.ts > lastVideoTs` 判定永久丢帧卡死的问题，新增三态关键帧放行与单调时间戳偏移重写（`segmentTsOffsetMs = (refLastTs + 33) - rawTs` + `raw[4..7]` 原地改写 + 流中重发 13 字节 FLV 头跳过），切流或断线续流在首个关键帧（`< 1s`）即可无感衔接。
  - **虎牙 2026 WUP 24 小时签名、`(ctype, t)` 强一致对齐与真 20M/30M 原画解锁**：
    - 升级 HTTPS `wup.huya.com`（含 `snmhuya.yst.aisee.tv` 容灾节点）与最新 `HYSDK (pc_exe&7100007 / trans&2.40.0.6730)` 请求头，强制锁定匹配的 `(ctype, t)` 参数对（WUP 锁定 `huya_pc_exe & t=0`，Web 回退锁定 `tars_mp & t=102`），并将短效 ~300 秒 `wsTime` 自动延展至 **24 小时 (`+86400s`)**，为每条候选线路签发独立一次性 `(seqid, wsSecret)`，手动切换虎牙线路强制重签新令牌。
    - 在具备高码率档位（`>= 4000 kbps`）的直播间请求原画时自动剥离流名末尾 `-imgplus` 并省略默认码率 `&ratio=`，直接拉取 **20M–30M 真 H.264 原画流**（避免被 CDN 静默降级至 ~2.4Mbps 兼容转码流）；自动剔除 `HY` / `HUYA` / `HYZJ` 自建限速节点并按 `iWebPriorityRate` 实时健康权重降序选路，末尾追加 HLS `.m3u8` 兜底容灾与 3 秒房间快照去重缓存。
  - **消除 `ExoPlayer:Loader` 中断误触发备线容灾与独立 `HTTP/1.1` FLV 长连接通道**：
    - 在 `SeamlessFlvRenewalDataSource` 全链路检查 `Thread.currentThread().isInterrupted`，退房或刷新中断线程时立即安全退出，不再误向备线 `al.flv.huya.com` 发起请求，并在 `DiagnosticHttpInterceptor` 中将中断取消请求归类为单行 `D/Http <-- CANCELED`。
    - 在 `NetworkClientFactory` 中为 HTTP-FLV 直播流配备独立 `HTTP/1.1` 客户端（禁用 `pingInterval` 与 HTTP/2），彻底规避 CDN 边缘节点 HTTP/2 `GOAWAY` 会话回收引发的周期性断流。
  - **斗鱼与 B 站同步防断流加固**：
    - 斗鱼：将 `DouyuEncryptionSigner.MAX_ENC_ITERATIONS` 提升至 `10,000`（修复扫码登录后服务端下发 `enc_time = 1000` 导致断线重连的问题），并在已登录时向 FLV 流请求头注入净化后的 `Cookie` 免除 5 分钟匿名断流，网宿 `ws` 节点保留未改写 `expire` 的原始地址作 403 瞬时回退。
    - B 站：为 `getRoomPlayInfo` 补齐 WBI 签名（`web_location=444.8`）、过滤 `drm == true` 加密试看流，并在 `qn=10000` 被降级时自动按 `accept_qn` 最高可用档位二次提权。
- **修复多档画质与多条 CDN 线路选择面板无法上下滚动导致低码率画质/底部线路不可选的问题 (`LiveRoomSheets.kt`)**：
  - 将 `QualitySelectorSheet` 与 `LineSelectorSheet` 升级为固定顶栏（附带总档位/线路数及滑动提示胶囊）+ 屏幕高度自适应 `LazyColumn` 纵向滚动列表（竖屏最高 `440.dp`，横屏全屏自适应 `~200–240.dp`），打开面板时自动定位至当前选中项附近，确保竖屏与横屏全屏下所有低分辨率/低码率画质及底部全部 CDN 节点均可顺滑滚动点选。

### 新增 (Added)
- **直播卡顿 2 秒双模检测与自动刷新恢复 (`StreamPlayerController` & `StallWatchdog`)**：
  - 同时覆盖播放中途缓冲停滞（`STATE_BUFFERING >= 2,000 ms`）与静默画面冻结（挂载 Media3 `VideoFrameMetadataListener`，当 `isPlaying == true` 但连续 `2,000 ms` 无新视频帧输出时自动判定上游断流卡画面），并与进程内 `SeamlessFlvRenewalDataSource` 标签级无感续流协同联动：若底层正在原地无缝拼接关键帧则优先给予宽限期免重置解码器，若遇真实卡死则在 **2 秒** 后自动重签直播流并在重复卡顿时轮换候选 CDN 线路恢复画面。
  - 暂停、退房或关闭开关时 **0% CPU 空闲开销**，直播间顶部提供柔和悬浮恢复提示胶囊，并在「我的 → 播放解码与高刷显示」中新增 **「直播卡顿 2 秒自动刷新恢复」** 开关（默认开启）。

---

## [1.0.1] - 2026-12-14 — 虎牙扫码登录、退场零残留与 3MB 诊断日志版 (Bugfix & Diagnostic Release)

### 新增 (Added)
- **虎牙官方 UDB 二维码扫码登录 (`HuyaQrLoginClient`)**：
  - 原生对接虎牙公开 Web UDB 扫码协议（`udblgn.huya.com/qrLgn/getQrId` + `getQrImg` + `tryQrLogin` + `domainUrlList` 多域 Cookie 自动播种），在「我的 → 虎牙直播 → 去登录」中默认呈现应用内**扫码登录**，并将已登录 `yyuid` / `Cookie` 注入 WUP TUP3 令牌请求解锁高码率流。
- **3MB 严格上限滚动诊断日志与双通道导出 (`core/log/` & `DiagnosticLogSheet`)**：
  - 新增双段 $O(1)$ 原子轮转持久化日志引擎（`1.5 MB × 2`，磁盘与导出总体积严格 `<= 3,145,728` 字节 / `3.00 MB`，按 UTF-8 行边界无损裁剪），自动记录启动硬件环境、HTTP 请求状态码与耗时（零缓冲流媒体响应）、软硬解码器初始化与异常降级、直播间会话生命周期及未捕获崩溃堆栈，并内置 `LogSanitizer` 自动脱敏所有 Cookie 与 Token 密钥。
  - 新增「我的 → 运行日志」实时控制台，支持级别/关键词过滤、**SAF 零权限导出为 `.log` 文件**，以及对接 `paste.debian.net` 最新 `/api/v1/paste` REST 接口**一键上传并复制分享链接**（支持超长日志自动 512 KB 尾部降级与 `multipart/form-data` 容灾）。

### 修复 (Fixed)
- **修复虎牙网页登录弹出移动端“打开 App”无法登录的问题**：将虎牙备用「网页登录」切换为桌面端 `https://www.huya.com/` 与桌面 Chrome User-Agent，开启宽视口缩放并拦截自定义 App 唤起协议。
- **修复退出直播间后仍有后台声音/视频继续解码的问题**：在顶栏返回、Android 17 侧滑返回手势（`BackHandler`）、导航栏切换及路由退栈全路径接入 `closeLiveRoom()`，并在 `StreamPlayerController.stop()` 中引入单调会话代数校验取消在途重连协程，立即 `stop()` 并 `release()` `ExoPlayer` 解码器与音轨资源。
- **修复返回退出直播间时屏幕偶现直播画面残留的问题**：将视频渲染视图由独立 `SurfaceFlinger` 打孔层 `SurfaceView` 切换为支持 100% 硬件零拷贝解码且与 Compose `RenderNode` 同帧合成的 `TextureView`，并在触发退场的第 0 帧立即卸载视频视图、关闭 `SharedTransitionLayout` 退场顶层覆层抬升，彻底消除退场残影。

---

## [1.0.0] - 2026-12-14 — Android 17 正式稳定版 (Official Android 17 Stable Release)

`v1.0.0` 是 **PureStream (`流光直播`)** 的首个正式稳定发布版本，全面适配 **Android 17 (API 37.2)** 与 **Material 3 Expressive (`1.5.0`)** 设计体系，集齐哔哩哔哩、虎牙、斗鱼三大平台 2026 最新防风控播放/弹幕协议、120Hz 高刷防碰撞弹幕、软硬解无缝切换、斗鱼 290 秒不断流无缝续期、崩溃安全直播录像以及公私仓通用应用内自更新。

### 新增 (Added)
- **Android 17 (API 37.2) & Material 3 Expressive 全面升级**：
  - 采用 `compileSdk 37.2` / `targetSdk 37` 与 Kotlin `2.5.0` (JVM 21) 构建，默认启用 `useLegacyPackaging = false` 原生兼容 **16 KB 内存页大小 (16KB Page Size)** 设备。
  - 集成 Material 3 Expressive `1.5.0` 弹性动效（`MotionScheme.expressive()`）、Android 12–17 动态取色（Dynamic Color）、靛青默认主题及 `#000000` **纯黑省电 (AMOLED)** 主题。
  - 响应式自适应布局：基于 `NavigationSuiteScaffold` 在手机端（`< 680.dp`）呈现底部导航栏，在平板、折叠屏展开态与桌面窗口（`>= 680.dp`）自动切换为侧边 `NavigationRail` 与双栏直播间视图；支持 `SharedTransitionLayout` 直播卡片共享元素过渡与预测性返回手势（Predictive Back）。
  - 深度集成 Android 17 系统级能力：动态 **120Hz / 144Hz / 165Hz LTPO 高刷率显示投票**（支持单物理模式 LTPO 屏幕一键回落 60Hz 省电）与无缝缩放 **自动画中画 (Auto-PiP)**。
- **Media3 软硬解自适应引擎与进程内 FLV 无缝续期 (`player/`)**：
  - 新增 `AdaptiveDecodeCodecSelector`：默认启用 **硬件解码优先 (`HARDWARE_DEFAULT`)** 并将现代 Codec2 软件解码器（`c2.android.avc/hevc/aac.decoder`）置于队尾自动兜底；当硬解初始化或解码异常时自动无感降级至 **兼容软件解码 (`SOFTWARE_ONLY`)** 并保留当前 `SurfaceView`，同时支持在直播间内一键手动切换软/硬解及实时查看激活解码器型号。
  - 新增 `SeamlessFlvRenewalDataSource` 与 `FlvTagSplicer`：在斗鱼流 `290s` 过期前（`t = 285s`）提前后台静默重签建立新连接，自动剥离重复 FLV 文件头、`onMetaData` 与 Sequence Header，丢弃重叠 GOP 回放帧并精准对齐至下一个超前视频关键帧（支持 AVC 与 Enhanced FLV FourCC HEVC），实现跨小时零黑屏、零转圈无缝续播。
  - 支持 5 种画面比例实时无缓冲切换（适应屏幕、铺满裁剪、拉伸全屏、`16:9`、`4:3`）、手势调节亮度/音量 HUD，以及到点自动柔和暂停的睡眠定时器。
- **120Hz 高刷零碰撞弹幕舞台 (`danmaku/`)**：
  - 新增基于 `withFrameNanos` 驱动的 `DanmakuStage` 与 `DanmakuLaneAllocator`：通过容量 256 的 LRU `TextLayoutResult` 预测量缓存与单 `Canvas` 亮度感知对比度描边绘制，稳定输出满帧 120fps 丝滑弹幕。
  - 实现数学追尾防碰撞校验 (`canFitScrollLane`) 与 `(widthDp / 360)^0.45` 横屏角速度补偿；支持实时动态调节 **显示区域（`1/4` 屏 / 半屏 / `3/4` 屏 / 全屏）**、**不透明度（`10%–100%`）**、字号、弹幕速度、描边粗细、同屏上限及滚动/顶部/底部开关。
  - 实现 **零 CPU 空闲挂起（Zero-CPU Idle Parking）**：无活跃弹幕、暂停或进入画中画时自动挂起在 `Channel.CONFLATED` 上停止 VSYNC 唤醒，后台/静音观看零额外耗电。
- **崩溃安全直播录像引擎 (`recorder/`)**：
  - 新增 `LiveStreamRecorder` 与 `HlsPlaylistParser`：支持 **HTTP-FLV**（复用 `FlvTagSplicer` 实现跨斗鱼 290s 续期不断流单文件录制）与 **HLS (`.m3u8`)**（支持 Master 最高码率选取、`#EXT-X-MAP` fMP4 `.mp4` / MPEG-TS `.ts` 及 `#EXT-X-BYTERANGE` 分片去重）。
  - 周期性 `flush()` 崩溃保护，直写系统相册 `MediaStore` (`Movies/PureStream`) 并在受限环境自动降级至应用外部视频目录；支持在「我的 -> 直播录像」中查看实时文件大小/时长及一键连带清理底层文件。
- **平台账号登录、SAF 备份恢复与应用内 GitHub 自更新 (`data/` & `updater/`)**：
  - 新增基于 ZXing 本地渲染的 **B 站 / 斗鱼官方扫码登录**，以及支持三大平台（B 站 / 虎牙 / 斗鱼）的 **内置 WebView 网页登录自动提取 Cookie** 与手动粘贴导入。
  - 新增 `BackupManager`：基于 Android SAF 免存储权限导出/导入 UTF-8 JSON 全量备份（覆盖全局设置、弹幕配置、关注与置顶列表、收藏分区及观看/搜索历史）。
  - 新增 `GithubReleaseUpdater` 与 `VersionComparator`：同时支持 **Public 公开仓库**（零配置直连）与 **Private 私有仓库**（配置只读 GitHub Token 自动走 API 资产流并跨域名安全剥离鉴权头），内置 ZIP/APK `0x504B0304` 魔数完整性校验与 `FileProvider` 一键调起安装。
  - 新增 `.github/workflows/android-release.yml` 自动化 CI/CD 流水线（JDK 21 + Android SDK 37.2 单元测试、V1/V2/V3 签名 R8 压缩打包、SHA-256 校验摘要生成及 `v*` 标签自动发布 GitHub Release）。

### 优化与变更 (Changed)
- **极致包体积瘦身**：通过纯 Kotlin 零依赖实现 Tars/TUP3、白盒 MD5 链与 STT 协议，配合 R8 代码混淆与资源压缩（`isMinifyEnabled = true`、`isShrinkResources = true`），全功能 Release APK 体积压缩至 **~8.6 MB**。
- **关注列表并发刷新提速**：`LivePlatformRegistry.refreshRoomsStatus` 采用 `Semaphore(6)` 有界并发刷新并自动按「置顶 -> 直播中 -> 轮播 -> 未开播」排序，可自定义 15–300 秒后台定时刷新周期。
- **Coil 3 内存与磁盘二级图片缓存**：在 `PureStreamApp` 中统一挂载共享 `NetworkClientFactory.apiClient` 的 Coil `3.7.0` 加载器（22% 可用内存缓存 + 96 MB 磁盘缓存 + 自动升级 HTTPS / B 站 `@480w.webp` 缩略图优化）。

### 修复与协议加固 (Fixed & Protocol Hardening)
- **Bilibili**：修复二级分区接口 `second/getList` 因 `w_webid` (`access_id`) 内嵌 JWT `buvid` 与请求 `Cookie.buvid3` 不匹配导致的 `-352` 风控拦截；彻底移除已返回 HTTP 412 的旧版 `room_init` 接口；将主干 CDN `d1--cn-gotcha*` / `cn-gotcha*` 置顶并将 P2P `mcdn` 节点排至队尾。
- **Huya**：修复网页端直连流开播 30 秒后触发 HTTP 403 断流的问题（全面切换至 TUP3 WUP `liveui.getCdnTokenInfoEx` 权威令牌签发 + `hysdk-m` 移动降级重签，且原画 `bitrate == 0` 严格省略 `&ratio=` 参数）；全链路采用 64 位 `Long` + `BigDecimal` 科学计数法解析防止 `lChannelId` / `presenterUid` 32 位截断。
- **Douyu**：通过 `DouyuCookieSanitizer` 严格剥离 `dy_auth` / `LTP0` / `PHPSESSID` 等非 H5 混杂 Cookie 解决边缘节点 HTTP 403 拒连；为 `*.edgesrv.com` 边缘 CDN 单独配置传统 RSA 兼容 TLS 套件路由；修复 STT 弹幕反转义顺序（`@S -> /` 先于 `@A -> @`）与多字节中文 UTF-8 帧长粘包拆包。

---

## [0.9.0-rc.1] - 2026-12-01 — 多平台核心协议预览版 (Core Multi-Platform Preview)

`v0.9.0-rc.1` 完成了 PureStream 跨平台统一核心契约与三大直播平台底层提取器、二进制弹幕协议栈的基础验证。

### 新增 (Added)
- **统一核心领域层 (`core/`)**：
  - 定义 `LivePlatformExtractor`、`DanmakuClient`、`QrLoginCapable`、`PlatformAuthStore` 核心接口及 `LiveRoom`、`PlayableStream`、`DanmakuMessage` 序列化数据模型。
  - 实现 `LivePlatformRegistry` 三平台热门流并发交错聚合与跨平台并行搜索，以及支持链接粘贴与房间号直达解析的 `RoomInputParser`（支持 `https://live.bilibili.com/6`、`虎牙 lpl`、`douyu:9999` 等快捷语法）。
- **三大平台基础协议栈 (`platform/`)**：
  - **哔哩哔哩 (`BilibiliExtractor` & `BilibiliDanmakuClient`)**：实现 `finger/spi` `buvid3/4` 获取、动态 WBI `img_key`/`sub_key` 64 位混淆表签名、短号转真实房间号解析、多画质多线路提取，以及 16 字节大端 WebSocket 弹幕帧（Zlib `protover=2` 与 Brotli `protover=3` 递归解包）。
  - **虎牙直播 (`HuyaExtractor` & `HuyaDanmakuClient`)**：实现纯 Kotlin 腾讯 JCE/Tars `0..13` 类型编解码器 `HuyaTarsCodec`、热门/四大品类分区/搜索解析、`m.huya.com` 靓号（如 `lpl`）`HNF_GLOBAL_INIT` 解析，以及 `wss://cdnws.api.huya.com` Tars 实时弹幕与热度订阅。
  - **斗鱼直播 (`DouyuExtractor` & `DouyuDanmakuClient`)**：实现零 JS `getEncryption` 白盒密钥迭代 MD5 签名链、单次 `getH5PlayV1` 多码率多线路解析、热门/分区/搜索（含 `万` 单位热度换算）解析，以及 `danmuproxy.douyu.com:8601..8603` 原生 TCP 小端 STT 二进制弹幕连接与 45s `mrkl` 心跳。
- **基础播放与单元测试套件**：
  - 初版 Media3 ExoPlayer HTTP-FLV / HLS 直播流播放验证与 JUnit 4 协议签名、二进制拆包及真实网络连通性回归测试集。
