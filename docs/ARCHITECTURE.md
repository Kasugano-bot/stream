# PureStream (`流光直播`) 架构设计与 2026 协议工程白皮书

本文档深入阐述 **PureStream (`流光直播`)** 的整体分层架构、统一跨平台抽象契约、2026 年海内外七大直播平台（哔哩哔哩、虎牙、斗鱼、抖音、快手、Twitch、Kick）核心协议突破、Media3 软硬解自适应与 FLV 标签级无缝续期管线、120Hz LTPO 高刷零 CPU 空闲休眠精灵弹幕引擎，以及崩溃安全直播录像与公私仓通用自更新机制。

---

## 1. 总体分层与模块化架构

### macOS 原生客户端

`macos/Sources` 与 Android 共享 JSON 备份协议、直播间地址、离线 IP 资源和版本号。Swift 进程内的 `Core` 保存资料和偏好，`Network` 负责平台目录、房间、登录和更新，`Player` 处理播放和录像，`Chat` 负责接收、过滤和渲染。AppKit 管理窗口、菜单和原生视频图层，SwiftUI 承载页面。高频聊天室和弹幕动画分别使用增量文本存储和 Core Animation，不向页面分发逐帧通知。详细约束和测试方法见 [Mac 使用与开发指南](MACOS.md)。

### Android 设备发行版

同一 `app` 模块用 `device` 产品维度生成 `phone` 和 `tv`。二者共用平台协议、播放器、弹幕、数据模型与 `StreamUiBridge`。各自的 `MainActivity` 放在对应源集，电视包追加 `.tv`，两个应用各自持有沙箱和版本码。手机版最低 API 28、目标 API 37，电视版最低 API 23、目标 API 33。仅手机清单声明文件分享、网页登录、录像回放和前台播放服务。

电视端不依赖系统把设备识别成 Android TV。清单同时声明普通和 Leanback 桌面入口，触屏和 Leanback 均为可选功能。界面按窗口尺寸适配 4∶3 与宽屏。旧系统使用分层图标，标准和 URL 安全的 Base64 编解码用 Kotlin 标准库，Android 6 结合连接广播与网络回调读取默认网络，避免副网络变化误触发恢复。电视版使用兼容 API 23 的 Compose Foundation、Coil 和 DataStore，手机版保留 Material 3 Expressive、Navigation 和原依赖版本。

- `TvBrowser` 保存当前平台、分区或搜索词、当前结果页及返回目标。网络请求绑定递增序号。平台返回的大页按 6 或 8 张卡片分屏显示，进入播放器时卸载网格，保留当前列表作为换台顺序。
- `TvTarget` 和 `TvFocus` 协作管理焦点。设置对话框独立持有焦点，订阅列表重排时按房间身份恢复。`TvPlayerFocus` 将物理按键映射为控制栏和选项面板的操作，按选项 ID 应用选择，保留换台前的红外按键去重记录。
- `rankedVideoQuality` 按平台提供的码率为电视预选视频档位。虎牙直播使用已有房间快照，轮播等待实际清晰度列表。B 站优先按 QN 解析，手动选择清晰度绕过预选。手机版沿用原有档位顺序。
- 电视默认关闭弹幕。关闭时移除弹幕舞台且不订阅聊天室消息。开启时根据房间、播放意图、可见性和错误状态建立或停止连接。封面在固定尺寸下串行解码，Coil 内存预算为 2–4 MiB，磁盘上限 64 MiB。进入直播间、转入后台或收到低内存信号时释放缓存。

电视端的「节点」面板仅在可见时订阅播放器诊断数据。节点身份取自实际连接，HLS 以媒体分片为准。只有用户确认时才通过独立的 HTTPS 客户端调用 [IP9](https://www.ip9.com.cn/)，不携带平台凭证，不跟随重定向，限制响应为 4 KiB，单次调用超时 6 秒，含证书兼容处理的总时限 8 秒。相邻操作至少间隔 1.1 秒，回显地址必须与请求相符。换源、离开面板或转入后台即取消请求。离线地址库和授权文件放在 `src/phone/assets`。

旧版 Android 可能缺少 [ISRG Root X1](https://letsencrypt.org/docs/certificate-compatibility/)。API 23–25 先按系统信任库校验证书，只有证书握手错误才尝试仅信任该根的独立客户端。主机名、完整证书链仍须通过标准校验。此兼容逻辑只用于固定的 IP9 主机。在发出 HTTP 请求前，兼容客户端遇到无底层原因的握手中断时可使用相同校验规则重试一次。两套信任库共用本次确认的发送标记，网络拦截器拒绝重复提交，收到 503 响应也不会自动重发。电视包中的 `isrg_root_x1.der` 取自 [Let's Encrypt 根证书列表](https://letsencrypt.org/certificates/)，SHA-256 为 `96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6`。变更信任根前需复核发布方和测试中的指纹。Android 6 的共享客户端另在初始请求和重定向的各次交换中检查仅允许 HTTPS 的域，测试对照 `network_security_config.xml` 中的域名列表。

操作说明和验证命令见[电视与投影仪指南](ANDROID_TV.md)。

### 电视硬件适配

安装、解码和画面输出分别取决于系统 ABI、固件注册的解码器与显示通道。以下资料用于设计兼容路径，不能据此认定具体商品机型通过测试。

| 公开架构示例 | 应用的处理方式 |
| --- | --- |
| [Android 32 位与 64 位 ABI](https://developer.android.com/ndk/guides/abis) | 同一 APK 保留 ARMv7、ARM64、x86 和 x86_64。按系统 ABI 安装，不根据 CPU 名称推测系统位数。构建时对每个原生库核对四种 ABI |
| [联发科 S900](https://www.mediatek.com/products/pentonic/s900)、[瑞芯微 RK3566](https://www.rock-chips.com/uploads/pdf/2022.8.26/191/RK3566%20Brief%20Datasheet.pdf) | 芯片可以同时提供 GPU、NPU 和独立视频解码能力。由 Media3 枚举设备实际注册的 MediaCodec，硬解优先，保留未知厂商的解码器 |
| [全志 H736 投影方案](https://www.allwinnertech.com/index.php?a=index&c=product&id=153&solveid=42)、[晶晨多媒体架构](https://www.amlogic.com/technology/)、[海思智慧大屏](https://www.hisilicon.com/cn/products/smart-media/TV) | 视频解码、梯形校正和画质增强随芯片、厂商与固件而异。默认把图像交给系统显示层，避免把解码帧回读到应用做二次处理 |

- **视频输出**首选 [SurfaceView](https://developer.android.com/media/media3/ui/surface)，为系统的 [Hardware Composer](https://source.android.com/docs/core/graphics/hwc) 保留直接合成的机会。实际裁切或用户选择兼容显示时切到 TextureView。电视裁切以窗口尺寸创建视图，在几何尺寸发生变化时更新矩阵，避免以全屏宽度创建数倍屏幕高度的竖屏视图。切换兼容显示保留解码配置。若窗口未启用硬件加速，[TextureView 无法显示画面](https://developer.android.com/reference/android/view/TextureView)。此时隐藏兼容显示与铺满裁剪，已有裁剪偏好临时按适应屏幕呈现，不覆盖原设置。封面请求也检查窗口加速状态，软件画布使用普通位图，避免绘制硬件位图时抛错。使用系统哪条画质链路由固件决定。Android 的 [NNAPI](https://developer.android.com/ndk/guides/neuralnetworks/migration-guide) 面向机器学习推理，无法用它通用地开关厂商视频后处理。
- **选档与恢复**以平台给出的变体和系统解码器为准。[Android 10 起提供的硬件能力信息](https://developer.android.com/media/optimize/performance/codec) 可能缺失，不能要求所有设备上报。Twitch、Kick 的 HLS 变体保留宽高、帧率与编码，电视的均衡和流畅档在码率预算内优先选择 720p 和 480p 以内的变体，同档优先 AVC 与常规帧率。遇到明确的格式不支持错误，或者 READY 后仍有视频轨而全部不受支持且未被选中，最多触发一次切换，尝试后续候选中的 AVC 线路。此后本次播放在刷新地址、断线重连、卡顿恢复和解码器重建时继续优先使用 AVC，避免轮转回已知不支持的编码。新列表缺少 AVC 时可试用编码未知的线路。用户主动发起新播放时恢复完整列表。没有视频轨、只听声音、正在切换或已经选中的视频均不会因这个检查而被打断。
- **资源限制**依据低内存标记、可见物理内存和应用堆预算。系统报告低内存或可见内存不超过 1 GiB 时，封面缓存减到 2 MiB。上述设备以及堆上限不超过 128 MiB 的电视，弹幕图像缓存上限 2 MiB，每帧最多新增 2 条，同屏最多 12 条。较小的用户设置仍然生效，不覆写已保存的偏好。

#### 电视性能档的选流与回退

电视版在原有四个画质选项后追加 `性能 · 1080p`，保存值为 4。手机版沿用原来的顺序。进入直播间时，`TvFullHdSession` 先看每档视频的宽高，再识别明确的分辨率标签。限制按长边 1920、短边 1080 计算，排除纯音频。抖音读取对应档位的 SDK 参数，快手仅采用同档各线路一致的信息。B 站先请求 QN400，虎牙先从房间提供的档位预选。没有尺寸提示时用画质名称和码率估计，码率本身不能推断分辨率。

若平台撤掉已请求的档位，解析与续签会核对实际返回值，并根据最新列表尝试替代档位。Media3 报告轨道或视频尺寸变化时，按当前房间、播放源和播放器实例复核视频格式。实际超限时每轮自动播放只纠正一次，手动换画质或线路会结束本轮自动选择。没有合适的档位时，保留选项以便使用遥控器重试或手动指定。该策略不进行转码或超分。

性能档复用播放器现有的约 5 秒采样。仅对前台正在播放、短边大于 480 像素的软件解码视频检查 Media3 解码计数器。连续两个区间的输出均不超过 12 帧/秒，合计 9 至 20 秒，且满足以下任一条件时，尝试一次较低档位。

- 持续丢帧。两个区间各 4 至 8 秒，每段丢帧至少 40 帧且不少于输出帧数的两倍。
- 集中上报。解码器跳到关键帧时可能短暂进入缓冲，一次上报之前的丢帧。允许每段 4 至 12 秒，合计丢帧至少 180 帧且不少于输出帧数的四倍。

暂停、换源、换档、尺寸变化和计数器回退会重新计时。回包须匹配播放源、请求档位和尺寸限制，失败时继续使用原视频。使用遥控器确认当前档会取消自动降档，不重启播放器。

### 共享模块

PureStream 使用 **Android 17 (API 37.2)** SDK 编译，采用 **纯 Kotlin + Jetpack Compose (Material 3 Expressive 1.5.0) + Media3 (1.11.1) + OkHttp (5.5.1)** 单模块清晰分包（Clean Package Boundaries）架构。全工程摒弃反射式依赖注入框架、笨重的嵌入式 JS 引擎（QuickJS / V8）、重型 Protobuf 运行库与 FFmpeg 原生动态库，将 WebView 登录严格隔离于按需即焚的独立 `:login` 进程，使开启 R8 资源压缩与代码混淆后的手机 APK 体积控制在 **约 10 MiB**（含离线 IP 数据），并原生满足 Android 17 **16 KB 内存页对齐 (`useLegacyPackaging = false`)** 规范。

```mermaid
flowchart TD
    subgraph UI["手机界面 (phone/ + ui/)"]
        Root["PureStreamRootApp\nNavigationSuiteScaffold + SharedTransitionLayout"]
        Screens["Explore / Favorites / Categories\nSearchAndDirectJump / LiveRoom / ProfileSettings"]
        Sheets["画质线路 / 弹幕设置 / 扫码与WebView登录 / GitHub更新"]
    end

    subgraph Bridge["状态编排与轻量 DI 层 (di/)"]
        UiBridge["StreamUiBridge (契约接口)\nRealStreamUiBridge (响应式状态中枢)"]
    end

    subgraph Core["核心领域与网络基础设施 (core/)"]
        Registry["LivePlatformRegistry\n并发聚合 / 全网搜索 / Semaphore(6) 状态刷新"]
        Contracts["LivePlatformExtractor / QrLoginCapable\nDanmakuClient / PlatformAuthStore"]
        Proto["ProtoWireCodec\n零依赖零拷贝二进制 Protobuf 编解码"]
        Net["NetworkClientFactory\napiClient + flvStreamClient (HTTP/1.1)"]
    end

    subgraph Platforms["2026 七大直播平台协议层 (platform/)"]
        Bili["bilibili/\nWBI + w_webid 令牌绑定\n16B Brotli/Zlib WS 弹幕"]
        Huya["huya/\n纯 Kotlin Tars/TUP3 编解码\nHTTPS WUP 重签 + UDB 扫码 + Tars 弹幕"]
        Douyu["douyu/\n零 JS 白盒密钥 MD5 链 + Cookie 净化\nRaw-TCP STT 弹幕"]
        Douyin["douyin/\n零 JS 国密 SM3 ABogusV2 + H5 reflow\n40行签名 Protobuf WS + P-256 扫码"]
        Kuaishou["kuaishou/\n平衡括号 SSR + 防频控访客会话\nAES/HTTP 双引擎弹幕"]
        Twitch["twitch/\n免登录双 Client-Id GraphQL\nusher/v2 多编码 HLS + IRCv3 弹幕"]
        Kick["kick/\n双通道发现 + AWS IVS 无损原画\n动态协商 Pusher WS 弹幕"]
    end

    subgraph Media["多媒体播放、120Hz 弹幕与录像引擎"]
        Player["player/\nStreamPlayerController + AdaptiveDecodeCodecSelector\nSeamlessFlvRenewalDataSource + FlvTagSplicer"]
        Danmaku["danmaku/\n120Hz DanmakuStage (withFrameNanos)\nDanmakuLaneAllocator + 空闲零 CPU 挂起"]
        Recorder["recorder/\nLiveStreamRecorder + HlsPlaylistParser\nFLV 跨续期无缝拼接 / HLS fMP4 录制"]
    end

    subgraph DataUpdater["持久化、SAF 备份与自更新 (data/ & updater/)"]
        Repo["AppPreferencesRepository + UserLibraryRepository\nJetpack DataStore"]
        Backup["BackupManager\nAndroid SAF 免权限 JSON 备份/恢复"]
        Updater["GithubReleaseUpdater + VersionComparator\nPublic / Private 仓库 Release 自更新"]
    end

    Root --> Screens
    Screens --> Sheets
    Television["电视与投影仪 (tv/)\nTvApp / TvBrowser / TvPlayer"] <-->|"StateFlow / 遥控器操作"| UiBridge
    UI <-->|"StateFlow / SharedFlow"| UiBridge
    UiBridge --> Registry
    UiBridge --> Player
    UiBridge --> Danmaku
    UiBridge --> Recorder
    UiBridge --> Repo
    UiBridge --> Backup
    UiBridge --> Updater
    Registry --> Contracts
    Contracts <|.. Bili
    Contracts <|.. Huya
    Contracts <|.. Douyu
    Contracts <|.. Douyin
    Contracts <|.. Kuaishou
    Contracts <|.. Twitch
    Contracts <|.. Kick
    Douyin --> Proto
    Kuaishou --> Proto
    Bili --> Net
    Huya --> Net
    Douyu --> Net
    Douyin --> Net
    Kuaishou --> Net
    Player --> Net
    Recorder --> Net
    Updater --> Net
```

### 包职责边界

| 包路径 | 核心职责 |
| :--- | :--- |
| `core.model` / `core.platform` / `core.proto` / `core.network` / `core.json` / `core.text` / `core.media` | 平台无关领域模型与七平台短链口令解析器 (`LiveModels`)、统一提取器与弹幕接收接口、共享 RFC 8216 HLS 解析器 (`HlsPlaylistParser`)、共享宽松 JSON 与文本/颜色/过期解析基座 (`FlexJson`、`LiveTextUtils`、`PlatformCookieUtils`)、`ProtoWireCodec` 零依赖二进制 Protobuf 编解码器、`LivePlatformRegistry` 并发编排器、可取消预分配限长读流与双栈 TLS 路由 (`OkHttpCoroutines`、`NetworkClientFactory`)。 |
| `platform.bilibili` | B 站 `buvid3/4` 自举、动态 WBI 签名、`w_webid` JWT `buvid` 对齐、骨干 CDN 优选、Web 扫码登录、16 字节大端 Brotli/Zlib WebSocket 弹幕客户端。 |
| `platform.huya` | 零依赖纯 Kotlin JCE/Tars 全类型编解码器、TUP3 WUP `getCdnTokenInfoEx` 24h 权威流令牌签发、UDB 官方扫码登录、64 位 `lChannelId` Tars WebSocket 弹幕。 |
| `platform.douyu` | 零 JS 2026 白盒密钥迭代 MD5 签名链、H5 Cookie 严格卫生隔离、单请求多码率解析与 `scdn*` P2P 驱逐、原生 TCP `danmuproxy` 小端 STT 弹幕引擎。 |
| `platform.douyin` | 零 JS 国密 SM3 + 降序乘法 RC4 `ABogusV2` (`dhzx`)、`ttwid` 自举、`web/enter` + 零 Cookie H5 `reflow/info` 双通道解析、虚标画质去重、40 行纯算法签名 Protobuf WebSocket 弹幕与 `login.douyin.com` P-256 官方纯 HTTP 扫码登录。 |
| `platform.kuaishou` | 引号感知平衡括号 `__INITIAL_STATE__` 词法器、防频控单次访问 30 分钟访客 `did` 复用与 1.2s SSR 节流、最高 8M H.264 多 CDN + 网宿 HLS `sidc` 修复、WebSocket Protobuf（含 AES-128-CBC）+ 移动增量 Feed 双引擎弹幕与 `id.kuaishou.com` 4s 长轮询官方扫码登录。 |
| `platform.twitch` | 100% 免登录双公开 `Client-Id` Raw GraphQL 容错、`popout` 免前贴片播放令牌、`usher/v2` `av1,h265,h264` + `multigroup_video` 不封顶多编码（4K/2K/1080p60 CMAF fMP4 & TS）最高原画解析与匿名 `justinfan` IRCv3 WebSocket 实时彩色弹幕。 |
| `platform.kick` | 100% 免登录双通道发现与 `search.kick.com` 聚合搜索、`/api/v2/channels` ES384 JWT 签名 AWS IVS `chunked` 无损 Source 原画不封顶解析、2026 `realtime/connection` 动态协商（含 `4001` 轮换自愈）Pusher WebSocket 实时彩色弹幕。 |
| `player` | Media3 `StreamPlayerController`、软硬解动态选择器 `AdaptiveDecodeCodecSelector`、进程内 FLV 关键帧拼接续期数据源 `SeamlessFlvRenewalDataSource` + `FlvTagSplicer`、`LiveVideoSurface`。 |
| `danmaku` | 120Hz `withFrameNanos` 高刷渲染层 `DanmakuStage`、LRU 字形测量缓存、追尾防碰撞运动学分配器 `DanmakuLaneAllocator`、空闲零 CPU 挂起唤醒通道。 |
| `recorder` | 支持 HTTP-FLV 跨 290s 续期无缝拼接与 HLS (`.m3u8` MPEG-TS / `#EXT-X-MAP` fMP4) 的崩溃安全录像器 `LiveStreamRecorder`。 |
| `data` / `updater` | DataStore 首帧预热持久化、关注置顶与历史记录库、SAF JSON 导入导出 `BackupManager`、支持公有/私有仓库的 `GithubReleaseUpdater`。 |
| `ui` / `di` | Material 3 Expressive 自适应导航（手机底栏 / 平板折叠屏侧栏双栏）、共享元素过渡、纯黑 AMOLED 主题，以及连接底层引擎的 `RealStreamUiBridge`。 |

---

## 2. 统一直播抽象契约：`LivePlatformExtractor` 与 `DanmakuClient`

`LivePlatformExtractor` 负责查询房间、解析播放地址和创建弹幕客户端。`DanmakuClient` 将连接状态、热度和收到的消息交给上层。七个平台的弹幕均为只读，保留聊天列表、屏幕弹幕和屏蔽规则。登录仍可用于获取平台允许的画质和观看信息。

```kotlin
interface LivePlatformExtractor {
    val platform: Platform
    suspend fun getPopularRooms(page: Int = 1): Result<List<LiveRoom>>
    suspend fun getCategories(): Result<List<LiveCategoryGroup>>
    suspend fun getCategoryRooms(category: LiveCategory, page: Int = 1): Result<List<LiveRoom>>
    suspend fun searchRooms(keyword: String, page: Int = 1): Result<List<LiveRoom>>
    suspend fun getRoomDetail(roomId: String): Result<LiveRoom>
    suspend fun refreshRoomsStatusBatch(rooms: List<LiveRoom>): Map<String, LiveRoom>? = null
    suspend fun resolvePlayableStream(
        roomId: String,
        preferredQualityId: String? = null,
        preferredLineId: String? = null
    ): Result<PlayableStream>
    fun createDanmakuClient(room: LiveRoom): DanmakuClient
    suspend fun enrichSavedCookie(rawCookie: String): String = rawCookie.trim()
    suspend fun inspectAndRenewSession(rawCookie: String, allowRenewal: Boolean = true): PlatformSessionCheckResult
    fun clearMemoryCaches() {}
}

interface DanmakuClient {
    val events: Flow<DanmakuEvent> // Connected | Disconnected | Popularity | Message | Error
    fun connect()
    fun disconnect()
}
```

### 核心工程设计要点

1. **多线路与多候选地址一等公民建模 (`PlayableStream`)**：
   每次调用 `resolvePlayableStream` 不仅返回当前选中的主播放地址 `url`、画质列表 `qualities` 与线路列表 `lines`，同时产出按骨干网优先级排好序的 `candidateUrls: List<StreamCandidateUrl>` 以及平台专属请求头 `headers`（`Referer`、`Origin`、`User-Agent`、`Cookie`）和流过期时间戳 `expiresAtEpochSec`。这使底层 `SeamlessFlvRenewalDataSource` 和 `LiveStreamRecorder` 无需感知具体平台即可实现 **毫秒级跨 CDN 自动故障转移** 与 **预过期无缝续期**。
2. **`LivePlatformRegistry` 高并发聚合编排**：
   - 全平台热门和搜索经 `queryPlatformsBounded` 并行查询，在调用方协程依次处理已完成结果。首屏可提前显示非空预览。预览不写缓存、不推进页码，最终结果仍按平台顺序合并。共享热门首屏的订阅者可看到同一份预览。离开搜索进房时取消未完成请求，返回后按保留的关键词和筛选继续。
   - Coil 的图片请求使用独立的 OkHttp 队列与连接池。最多 6 个并发请求，每个主机最多 3 个。建连、读取和单次调用超时分别为 4、5 和 8 秒，直播长连接不采用这组参数。
   - **精选聚合交错流 (`getAggregatedPopularRooms`)**：使用 `coroutineScope` 并行拉取全部七大注册平台热门页（单平台受 6 秒 `CROSS_PLATFORM_QUERY_TIMEOUT_MS` 超时隔离保护），按 `0 until maxLen` 轮询交错合并（Round-Robin Interleaving）并按 `uniqueKey` 去重，保证首页信息流七平台均匀呈现且单个受限网络平台绝不拖慢整体首屏。
   - **有界并发关注状态刷新 (`refreshRoomsStatus`)**：通过 `Semaphore(concurrency = 6)` 并行刷新所有关注房间开播状态，相比传统串行轮询提速近 10 倍，同时避免瞬间突发连接触发平台 WAF 限流；刷新结果交由 `UserLibraryRepository.updateRefreshedRooms` 自动保持 `isPinned` 置顶标记并按 **置顶优先 -> 直播中 (`LIVE`) -> 轮播 (`REPLAY`) -> 未开播 (`OFFLINE`)** 稳定排序。
3. **智能双栈 TLS 路由 (`NetworkClientFactory.streamCallFactory`)**：
   斗鱼部分边缘 CDN 节点（`*.edgesrv.com`）仍依赖传统 RSA TLS 密码套件，在 Android 默认严格 `MODERN_TLS` 下会握手失败。`streamCallFactory` 根据请求域名动态分流：仅对 `*.edgesrv.com` 启用兼容 RSA 套件的 `legacyCdnStreamClient`，其余所有 API 与主流 CDN 均强制走现代 TLS 1.3/1.2 `apiClient`。

---

## 3. 2026 七大直播平台协议工程深度解析

### 3.1 哔哩哔哩 (`platform.bilibili`)：WBI / `w_webid` 令牌绑定与 16 字节 Brotli 子包遍历

#### (1) `buvid3/buvid4` 自举与实名弹幕 UID 注入 (`BilibiliCookieHelper`)
- 未登录或首次启动时自动请求 `https://api.bilibili.com/x/frontend/finger/spi` 获取合法设备指纹 `buvid3` 与 `buvid4`（内存缓存并与 `PlatformAuthStore` 中的登录 Cookie 合并）。
- 已扫码或导入 Cookie 登录时，自动解析 `DedeUserID` 作为 `uid` 注入 WebSocket 进房鉴权包（`op=7`），避免匿名连接（`uid=0`）导致的弹幕发送者昵称 `***` 掩码脱敏，并解锁高码率原画/2K/4K 档位。

#### (2) 动态 WBI 签名与 `w_webid` JWT `buvid` 一致性对齐 (`BilibiliSigner`)
- **动态 WBI 签名**：从 `x/web-interface/nav` 提取 `img_url` 与 `sub_url` 文件名作为原始密钥，经 64 项置换表 `MIXIN_KEY_ENC_TAB` 重排截取前 32 位生成 `mixinKey`（缓存 30 分钟，鉴权失败时自动刷新）。参数按字典序排列后剔除 `!'()*` 字符，采用**大写十六进制 RFC-3986 百分号编码**（空格编码为 `%20`），附加秒级时间戳 `wts` 计算 `w_rid = MD5(query + mixinKey)`。
- **`w_webid` 防 `-352` 风控绑定**：2026 年 B 站二级分区房间列表接口 `xlive/web-interface/v1/second/getList` 校验 `w_webid`（页面 SSR `access_id`）。由于 `access_id` 本质是内嵌了签发时 `buvid` 声明的 JWT 令牌，若请求头 `Cookie` 中的 `buvid3` 与 JWT Payload 内的 `buvid` 不一致，服务端会立即拒绝并返回 `-352`。`BilibiliSigner` 直接解码 `access_id` JWT 段提取绑定的 `boundBuvid3`，在分区请求中临时覆盖对齐 Cookie，实现零 `-352` 报错（同时保留 `room/v3/area/getRoomList` 兜底）。
- **彻底弃用封禁端点**：完全移除 2026 年触发 HTTP 412 封禁的 `/room/v1/Room/room_init`，改用 `room/v1/Room/get_info` 配合 WBI 签名的 `xlive/web-room/v1/index/getInfoByRoom` 解析短房间号（如短号 `6` -> 真实房间号 `7734200`）。
- **至多 2 次请求的极速选路**：调用 `xlive/web-room/v2/index/getRoomPlayInfo` 一次性获取 `accept_qn` 画质表与多协议多编码（FLV / HLS fMP4，AVC / HEVC）地址；仅当用户指定画质与默认返回 `current_qn` 不同时补充 1 次定向请求（严格 `<= 2` 次 HTTP 调用，绝无 N+1 查询）。对所有 `url_info` 节点按骨干网质量打分：**Tier-1 主干节点 `d1--cn-gotcha*` / `cn-gotcha*` / `bilivideo` 排首位**，将裸 IPv4/IPv6、`.szbdyd.com`、`mcdn`、`pcdn`、`p2p` 及 `xy*x` 边缘 P2P 节点强制降权至末尾。

#### (3) 16 字节大端二进制帧与 Brotli/Zlib 递归子包步进器 (`BilibiliDanmakuCodec`)
通过 WBI 签名的 `getDanmuInfo` 获取 `token` 与 `host_list` 后，连接 `wss://<host>/sub`。每个二进制帧遵循 16 字节 Big-Endian 头部布局：

| 字节偏移 | 类型 | 字段含义 | 取值说明 |
| :--- | :--- | :--- | :--- |
| `0..3` | `uint32 BE` | `packetLength` | 当前帧总字节长度（`16 + body.size`） |
| `4..5` | `uint16 BE` | `headerLength` | 固定帧头长度 `16` |
| `6..7` | `uint16 BE` | `protocolVersion` | `0`=明文 JSON，`1`=控制/人气值，`2`=Zlib 压缩容器，`3`=Brotli 压缩容器 |
| `8..11` | `uint32 BE` | `operation` | `2`=客户端心跳(30s)，`3`=人气回复，`5`=业务通知，`7`=进房鉴权，`8`=进房回执 |
| `12..15` | `uint32 BE` | `sequenceId` | 序列号（默认 `1`） |

`BilibiliDanmakuCodec.walkPackets` 摒弃极易在 JSON 嵌套括号上崩溃的正则表达式切分，严格依据每个解压后子包的 `[0..3] packetLength` 与 `[4..5] headerLength` 进行 **O(N) 精确字节步进递归解包**（同时支持 `java.util.zip.Inflater` 与 `org.brotli.dec.BrotliInputStream`，带 8 MB 解压上限保护），精准解析 `DANMU_MSG*`（滚动/顶部/底部模式与 24 位 RGB 颜色）及 `SUPER_CHAT_MESSAGE` 醒目留言。

B 站弹幕连接使用平台每 30 秒一次的业务心跳，单独关闭此 WebSocket 客户端的定时 Ping，避免服务端有业务回包但未回复 Pong 时误重连。心跳时检查最后一条入站消息的单调时间，连续 60 秒未收到消息则重新连接。其他平台的传输层 Ping 配置不变。

直播详情明确为未开播，或播放接口明确返回 `live_status=0` 且没有可播放地址时，停止本次解析与弹幕连接。轮播（`live_status=2`）保留有地址时的播放能力，兜底解析后仍无地址则单独提示。两种状态都允许用户在 5 秒后手动刷新，切回前台不会自动重连。接口异常和缺失字段单独处理。

---

### 3.2 虎牙直播 (`platform.huya`)：零依赖 Tars/TUP3 编解码与 WUP 防断流重签

#### (1) 纯 Kotlin 零依赖腾讯 JCE / Tars 引擎 (`HuyaTarsCodec`)
虎牙核心流控 RPC 与弹幕通道均基于腾讯私有二进制协议 **JCE / Tars** 及 **TUP3 (Tars UniPacket v3)**。`HuyaTarsCodec` 以不到 850 行纯 Kotlin 代码完整实现：
- **全类型覆盖 (`0..13`)**：`BYTE(0)`、`SHORT(1)`、`INT(2)`、64 位 `LONG(3)`、`FLOAT(4)`、`DOUBLE(5)`、`STRING1(6)`、`STRING4(7)`、`MAP(8)`、`LIST(9)`、`STRUCT_BEGIN(10)`、`STRUCT_END(11)`、`ZERO_TAG(12)` 及字节数组 `SIMPLE_LIST(13)`，支持 `0..14` 单字节紧凑头与 `15..255` 双字节扩展 Tag。
- **结构体边界严格隔离 (`readStruct`)**：进入嵌套结构体（如弹幕中的 `HYSender`）时精准消费至配对的 `STRUCT_END`，确保内部未读取的未知 Tag 绝不会泄漏污染外层结构体 Tag 匹配。
- **全链路 64 位 ID 防溢出 (`parseFlexLong`)**：虎牙部分 Web/JSON 接口会将 64 位 `lChannelId` / `presenterUid` 序列化为科学计数法浮点数（如 `2.367547387e+09`）或 `{"value":"..."}` 包装对象。`parseFlexLong` 通过 `BigDecimal` 无损还原 64 位 `Long`，彻底杜绝 32 位整型截断导致的签名校验失败与弹幕订阅读不到消息。

#### (2) WUP `getCdnTokenInfoEx` 权威签发与防 30 秒 403 断流架构 (`HuyaAntiCodeSigner`)
2026 年直接拼接虎牙网页端 `sFlvAntiCode` 会在开播约 30 秒后被 CDN 边缘节点以 HTTP 403 强制掐断。PureStream 采用双层权威重签机制：
1. **首选 HTTPS WUP TUP3 RPC 签发**：构造 `servant="liveui"`, `func="getCdnTokenInfoEx"` (`iAppId=66`, `sHuYaUA="pc_exe&7100007&official"`) 的 TUP3 二进制请求发送至 `POST https://wup.huya.com`（含 `https://snmhuya.yst.aisee.tv` 容灾备站），提取服务端实时签发的 `sFlvToken` 与过期时间。
2. **Web `tars_mp` 与动态模板自动降级重签**：当网络环境阻断 WUP 时，自动提取快照中的 Base64 `fm`（含 `$0..$3` 动态占位符解析），刷新 `wsTime` 并以 `ctype=tars_mp`、`t=102` 重新合成合法令牌。
3. **签名核心运算**：
   - `seqId = presenterUid + nowMs`
   - `secretHash = MD5("$seqId|$ctype|$platformId")`
   - `convertUid = rotl32By8(presenterUid)`（**仅对低 32 位做循环左移 8 位，保留高 32 位不变**；当 `t == 103` WAP 模式时 `calcUid = presenterUid`，否则 `calcUid = convertUid`）
   - 解码 Base64 `fm` 取前缀模板，计算 `wsSecret`（对 `fm` 仅做单次 URL 编码，杜绝 `%253D` 二次编码 Bug）。
4. **原画 `&ratio=` 省略铁律与请求头强绑定**：
   - 将所有流地址升级为 `https://`，优先按实时 **`iWebPriorityRate` 降序**再按 **`TX > HW > AL > HS`** 骨干优先级排序，剔除 `HY`/`HYZJ` 自建限速节点。
   - **关键防断流规则**：当画质为**原画 (`bitrate == 0`) 时必须完全省略 `&ratio=` 参数**（附加 `&ratio=0` 会触发虎牙 CDN 403/404 断流），仅在转码画质（`bitrate > 0`）时追加 `&ratio=<bitrate>`。
   - WUP 令牌流强制绑定 `HYSDK(Windows,30000002)...` `User-Agent`，降级流与对应签名 UA 严格对齐，同步写入 `PlayableStream.headers` 与每个 `StreamCandidateUrl.headers`。

#### (3) 双注册指令 Tars WebSocket 弹幕 (`HuyaDanmakuClient`)
连接 `wss://cdnws.api.huya.com` 后，使用 64 位 `lChannelId` 连续发送 `WSUserInfo` (`cmdType=1`) 与 Topic Group 注册包 (`cmdType=16`，同时订阅 `live:<lChannelId>` 与 `chat:<lChannelId>`)，实时解码 `cmdType=7` / `cmdType=22` 推送帧中的 `uri == 1400L`（弹幕正文、发送者昵称与 `HYBulletFormat.fontColor` 颜色）和 `uri == 8006L`（实时热度），每 60 秒发送 `onlineui.OnUserHeartBeat` Tars 心跳帧保活。

---

### 3.3 斗鱼直播 (`platform.douyu`)：零 JS 白盒密钥 MD5 链、Cookie 净化与原生 TCP STT 弹幕

#### (1) 零 JS 2026 白盒密钥 MD5 链签名器 (`DouyuEncryptionSigner`)
传统第三方客户端依赖抓包提取混淆 JS 并在本地启动 QuickJS / WebView 执行 `ub98484234` 签名，不仅包体积膨胀数 MB，且每次斗鱼更换前端混淆模板即大面积失效。PureStream 采用斗鱼 2026 WebSec 白盒密钥协议，纯 Kotlin 零 JS 计算 `auth`：
1. 请求 `GET https://www.douyu.com/wgapi/livenc/liveweb/websec/getEncryption?did=<did>` 获取加密描述符：`key`、`rand_str`、`enc_time`（迭代轮数 `0..10,000`，支持扫码登录态高迭代校验）、`enc_data`、`is_special`、`expire_at`。
2. 在协程 `Mutex` 保护下按 `(did, authFingerprint)` 有界缓存描述符 5 分钟（预留 30 秒 `expire_at` 过期安全边界）。
3. 确定性迭代 MD5 链计算：
   ```kotlin
   var secret = randStr
   repeat(encTime) {
       secret = md5Hex(secret + key)
   }
   val suffix = if (isSpecial == 1) "" else "$realRoomId$tsEpochSec"
   val auth = md5Hex(secret + key + suffix)
   ```
4. 单次 `POST https://www.douyu.com/lapi/live/getH5PlayV1/$realRoomId` 即可同时解析全部 `multirates` 画质与 CDN 线路（若首次因密钥轮换失败，自动 `forceRefresh = true` 重试 1 次，并内置微信小程序 `wxapp.douyucdn.cn` 高码率流兜底）。默认优先请求一级骨干网线路，自动重签驱逐 P2P `scdn*` 节点，并对匿名流标记 `expiresAtEpochSec = nowEpochSec + 300` 供底层无缝续期器提前静默接管。

#### (2) 严格 H5 Cookie 卫生隔离 (`DouyuCookieSanitizer`)
斗鱼账号体系同时存在 Web 端会话 Cookie（`dy_auth`、`PHPSESSID`）、通行证续期 Cookie（`LTP0`）与 H5 播放会话对（`acf_auth` + `acf_jwt_token`）。实测表明：**在 `getEncryption` / `getH5PlayV1` 请求中混入 `dy_auth`、`LTP0` 或只携带不成对的单个 `acf_*` 字段，会直接触发斗鱼边缘节点返回 HTTP 403**。`DouyuCookieSanitizer` 在每次请求前对用户保存的 Cookie 执行白名单净化：仅当 `acf_auth` 与 `acf_jwt_token` 同时成对存在时予以保留，并附上统一的 `dy_did` 与 `acf_did`，其余杂项字段一律剥离。

#### (3) 原生 TCP 小端 STT 弹幕引擎 (`DouyuSttCodec` & `DouyuDanmakuClient`)
斗鱼弹幕采用自研 **STT (Serialization-Text-Transport)** 键值对序列化协议。`DouyuDanmakuClient` 在 `Dispatchers.IO` 上通过原生 `java.net.Socket` 直连 `danmuproxy.douyu.com:8601..8603`（若防火墙封禁非标 TCP 端口则自动回退 `wss://danmuproxy.douyu.com:8506/`），且**强制使用解析后的真实数字房间号 `realRoomId`**（绝不使用靓号别名或主播 UID）：
- **小端二进制帧结构**：
  `[0..3] uint32 LE (packetLen = utf8Body.size + 9)` + `[4..7] uint32 LE (重复 packetLen)` + `[8..9] uint16 LE (msgType: 689 客户端 / 690 服务端)` + `[10] encrypt(0)` + `[11] reserved(0)` + `[12..N-2] UTF-8 字节串` + `[N-1] 0x00`。帧长严格按 **UTF-8 字节长度**而非 `String.length` 计算，支持含中文昵称/载荷的 TCP 粘包与任意字节切片流式拆包。
- **反转义顺序不变量**：编码时先 `@ -> @A` 再 `/ -> @S`；解码时**必须先执行 `@S -> /` 再执行 `@A -> @`**，确保字面量 `@S`（编码为 `@AS`）正确还原为 `@S` 而非被误切分为 `/`。
- **双心跳保活与 7 色调色盘**：进房发送 `type@=loginreq/roomid@=$realRoomId/` 与 `type@=joingroup/rid@=$realRoomId/gid@=-9999/`（海量弹幕组）；维持 45 秒周期 `type@=mrkl/` 定时心跳，并在收到服务端 `pingreq` 时立即同步回复 `mrkl`；将 `col=1..7` 精确映射为斗鱼官方 7 色 RGB，未指定或 `0` 默认映射为纯白 `#FFFFFF`。

---

### 3.4 抖音直播 (`platform.douyin`)：零 JS 国密 SM3 `ABogusV2`、H5 登录墙穿透与 40 行纯算法 Protobuf 弹幕

#### (1) 零 JS `ABogusV2` (`bdms.js v1.0.1.19-fix.01`, `salt="dhzx"`) 与 `ttwid` 自举 (`DouyinCrypto` & `DouyinCookieHelper`)
- **轻量 `ttwid` 自举**：弃用 2026 年返回 HTTP 404 的 `HEAD live.douyin.com`，改用 `POST https://ttwid.bytedance.com/ttwid/union/register/`（~80ms 返回 `Set-Cookie: ttwid=...`，内存缓存 30 分钟）。
- **纯 Kotlin `ABogusV2`**：2026 年 `/webcast/room/web/enter/` 已拒绝旧版 `v1` (`salt="cus"`) 签名并返回 0 字节空响应。`DouyinCrypto` 纯 Kotlin 零依赖实现 256 位国密 **SM3 (`GB/T 32905-2016`)**、降序 S 盒（`box[255-i] = i`）乘法 KSA 变体 RC4 与双自定义字母表 Base64，按主机画像（`live.douyin.com`/`login.douyin.com` `pageId=6241, minor=14`；`www.douyin.com` 搜索 `pageId=11881, minor=8`）打包 50 字节标量帧与 3-to-4 噪声掩码扩张，零 JS 引擎通过全站接口校验。

#### (2) `web_rid` / 19 位 `room_id` 双轨建模、H5 `reflow` 登录墙穿透与 Media3 编码守卫 (`DouyinExtractor`)
- **永久号与场次号分离**：将永久主播号 `web_rid`（8–16 位）存为 `LiveRoom.roomId`（保证关注书签跨场次永久有效），将单场直播 19 位 `id_str` 存为 `LiveRoom.realRoomId`；原生支持 `v.douyin.com/*` 短链多跳重定向解析。
- **零 Cookie H5 登录墙穿透**：当网页端 `/webcast/room/web/enter/` 触发 `enter_mode == 1` 登录墙仅返回 `user.sec_uid` 时，自动无缝回退至移动端 `GET https://webcast.amemv.com/webcast/room/reflow/info/`（无需 Cookie 与 `a_bogus`），直接提取高达 20Mbps 原画流；同时校验 `status == 2 && finish_time <= 0` 并剔除 `rtm_expr_tag=reflow_room_info` 关播垫片流。
- **游客虚标原画去重与 Media3 编码路由**：按 `unique_id` 档位后缀由低 `level` 向高 `level` 升序去重，剔除游客模式下指向同一 `_hd` 流的虚标 `origin`；针对 Media3 `FlvExtractor` 仅支持 AVC (`codecId=7`) 的特性，对 AVC 档位优先暴露主/备 HTTP-FLV 低延迟流，对 HEVC (`h265`) 档位自动仅暴露 `.m3u8` HLS 流。

#### (3) 40 行纯算法 WebSocket `signature`、Protobuf 弹幕与 `login.douyin.com` 官方扫码 (`DouyinDanmakuClient` & `DouyinQrLoginClient`)
- **40 行纯算法 WebSocket 签名**：以双次原始字节 MD5（`MD5(MD5_raw16(tpl))`）末 2 字节构造 10 字节异或校验帧，经单字节密钥标准 RC4 与 16 字符自定义 Base64 生成 `signature`，彻底替代传统客户端 630KB `webmssdk.js`；优先通过 `/webcast/im/fetch/` 动态发现节点并在 2026 活跃集群 `webcast5-ws-web-lf/hl` 与 `webcast3-ws-web-lq/lf` 间自动容灾（剔除 TLS 握手机制失效的 `webcast100`）。
- **零拷贝 `ProtoWireCodec` 解包与 `needAck` 闭环**：基于共享 `ProtoWireReader.readSlice()` 零中间数组分配解包 GZIP `PushFrame -> Response -> Message`，收到 `needAck == true` 立即回传 `ack` 帧并维持 10s `hb` (`3A 02 68 62`) 心跳；精准读取 `WebcastRoomUserSeqMessage` 字段 `3` (`total` 实时并发在线) 而非字段 `7` (`totalUser` 累计场观)，杜绝人气值 15 倍跳变。
- **纯 HTTP 官方扫码登录与手机端独立 H5 免扫码直登**：跨设备扫码对接字节跳动 Passport 源站 `https://login.douyin.com/passport/web/get_qrcode/` 与 `check_qrconnect/`，使用临时生成的 NIST P-256 (`secp256r1`) 非压缩公钥构造 `bd-ticket-guard-ree-public-key`，配合 UTC 正午 HKDF/HMAC-SHA256 `x-tt-passport-aid-sign`、`ABogusV2`、60s 未扫码自动续期及 `error_code=7/2046` 容错轮询收割跨站 `sessionid`/`sid_tt`；针对抖音官方禁止本机相册选图识别登录二维码（`error_code=2166`）的防钓鱼限制，手机端默认启用 7.7KB 官方独立轻量页 `https://www.douyin.com/login_page` 移动端 H5 验证码/密码直登，SPA 异步登录成功后 1.2s 内自动嗅探会话指纹变化、补齐 `ttwid`/昵称并本地重算跨 UA `__ac_signature`。

---

### 3.5 快手直播 (`platform.kuaishou`)：防频控 SSR 解析、双引擎弹幕与长轮询官方扫码

#### (1) 零配额损耗目录请求、单次访问访客会话与平衡括号词法器 (`KuaishouExtractor` & `KuaishouInitialStateParser`)
- **防 `errorType=2` 频控体系**：公开接口（`home/list`、`category/data`、`gameboard/list`、`non-gameboard/list`、`search/author`）全程不携带访客 Cookie；首次访问 `/u/<principalId>` 单次请求同时直接解析 `playUrls` 并缓存 `Set-Cookie`（`did=web_<32hex>` 等）30 分钟，配合 1.2s SSR 节流锁与 5s 快照复用，彻底根治传统双次请求触发的「请求过快」拦截；对 `>= 7` 位 ID 的娱乐/才艺分区（`non-gameboard/list`）自动维护跨页 `cursor` 游标实现零重叠翻页。
- **引号感知平衡括号词法器**：弃用会在含 `;` 标题处截断且会破坏 `"https://.../undefined"` URL 的正则替换，通过单遍状态机追踪引号与转义符精准切出 `window.__INITIAL_STATE__`，仅在字符串字面量外部结合标识符边界将裸 `undefined` 转为 `null`。
- **H.264 多 CDN 优选、网宿 HLS 畸形参数修复与 `wsTime` 签发时戳过滤**：严格选用标准 AVC (`codecId=7`) 的 `playUrls.h264` 多码率流（访客直达 8000kbps `蓝光 质臻`）加 `hlsPlayUrl` 备线（规避非标 `codecId=12` `playUrls.hevc` FLV）；自动剥离快手 SSR 在 `&sidc=<digits>` 后直接粘连的 `tsc=origin` 尾缀（修复网宿 HLS HTTP 403），并通过未来时间窗 `[now + 60s, now + 30d]` 过滤网宿 `wsTime` 签发时戳，杜绝播放器与录像器误判过期触发循环重连。

#### (2) WebSocket Protobuf（含 AES-128-CBC）+ 移动增量 HTTP Feed 双引擎弹幕 (`KuaishouDanmakuClient`)
- **引擎 A（已登录 WebSocket 二进制 Protobuf）**：获取 `websocketinfo` 令牌后发送 `CSWebEnterRoom (200)` 与动态周期 `CSWebHeartbeat (1)`，完整支持 `SocketMessage` 的 `NONE (1)`、`GZIP (2)` 以及 2026 线上 `AES (3)`（`AES/CBC/PKCS5Padding` 解密）三种压缩加密模式，实时消费 `SC_FEED_PUSH (310)` 与 `SC_WEB_COMMENT_FEED (111)`。
- **引擎 B（访客与风控无缝回退 —— 移动端增量 HTTP Feed）**：针对快手 2026 年对未登录访客封锁 `websocketinfo` (`result: 2`) 的限制，自动切换至 `livev.m.chenzhongtech.com/wap/live/feed`（含 `m.gifshow.com` 容灾），自动剥离多达 3 层嵌套 JSON 字符串包装并通过 256 槽位 FIFO 环形集去重，实现零登录实时弹幕与在线人数同步。

#### (3) `id.kuaishou.com` 4 秒长轮询切片官方扫码登录 (`KuaishouQrLoginClient`)
- 对接 `https://id.kuaishou.com/rest/c/infra/ks/qr/start`（免签名获取官方二维码），针对 `qr/scanResult` 与 `qr/acceptResult` 服务端挂起长轮询特性采用独立 `4s` `callTimeout/readTimeout` 客户端切片，将单次轮询超时精准映射为 `WaitingScan` / `ScannedWaitingConfirm` 状态；手机确认后自动执行 `qr/callback` 与双跳 `passToken -> /rest/infra/sts` 跨站交换，落盘完整 `kuaishou.live.web_st` / `kuaishou.live.web_ph` / `passToken` 凭证。

---

### 3.6 Twitch (`platform.twitch`)：100% 免登录双 `Client-Id` GraphQL、`usher/v2` 多编码原画与 IRCv3 弹幕
- **Twitch 请求容错**：保留主备客户端切换和有界分页游标缓存（`BoundedPageCursorCache`）。自动发现请求在同一网络反复连接失败时依次冷却 15、30、60 秒，到期放行一次探测。网络变化后重新判断，手动进房和播放可立即重试。`refreshRoomsStatusBatch` 分块查询开播状态。
- **零前贴片令牌与不封顶多编码 HLS 解析 (`TwitchHlsMasterParser`)**：通过 `player_type="popout"` 签发 `PlaybackAccessToken`，请求 `usher.ttvnw.net/api/v2/channel/hls/{login}.m3u8` 开启 `supported_codecs=av1,h265,h264` 与 `multigroup_video=true`（解锁 Enhanced Broadcasting 4K/2K/1080p60 CMAF fMP4 & TS 原画）；同分辨率与帧率下按 **`HEVC > AVC > AV1`** 优先调度硬件解码低发热流，并提取 `audio_only` 独立音频档位。
- **匿名 IRCv3 WebSocket 弹幕 (`TwitchDanmakuClient` & `TwitchIrcCodec`)**：连接 `wss://irc-ws.chat.twitch.tv:443`，开启 `CAP REQ :twitch.tv/tags twitch.tv/commands` 并以匿名 `justinfan` 账号进房，实时解析 IRCv3 标签中的发送者 `display-name`、`color` 24 位色彩与 `USERNOTICE` 订阅醒目通知。

---

### 3.7 Kick (`platform.kick`)：双通道发现、AWS IVS `chunked` 无损原画与动态协商 Pusher 弹幕
- **100% 免登录双通道发现与 3 秒快照复用**：支持热门流、全部分区及 `search.kick.com` 聚合搜索；对 `/api/v2/channels/{slug}` 维护 3 秒短 TTL 有界快照缓存，消除进房时详情查询与播放流解析的重复请求。
- **AWS IVS 无损 Source 原画解析 (`KickHlsParser`)**：直接解析 `/api/v2/channels/{slug}` 返回的 ES384 JWT 签名 AWS IVS Master Playlist，保留 `chunked` 无损 Source 原画并按 **`HEVC > AVC > AV1 > VP9`** 硬解友好度打破同档平局，原生分离 `audio_only` 独立音频档位。
- **2026 动态密钥协商 Pusher WebSocket 弹幕 (`KickDanmakuClient`)**：先通过 `realtime/connection` 动态协商 Pusher App Key 与集群端点（遇到 `4001` 密钥轮换错误码时自动清缓存重协商自愈），订阅 `chatrooms.{id}.v2` 实时解析彩色弹幕消息。

---

## 4. Media3 软硬解自适应与 FLV 标签级无缝续期引擎 (`player/`)

### 4.1 `AdaptiveDecodeCodecSelector`：硬解优先与现代 Codec2 软解无感回退

Android 碎片化设备（以及模拟器 `c2.goldfish.*` 或部分高规格 HEVC 4K 直播流）偶发硬件解码器初始化失败或花屏崩溃。PureStream 通过自定义 `AdaptiveDecodeCodecSelector` 结合 `DefaultRenderersFactory.setEnableDecoderFallback(true)` 实现两级容错：

1. **`DecodeMode.HARDWARE_DEFAULT`（默认硬解优先）**：
   将芯片厂商硬件加速解码器（`c2.qti.*`、`c2.mtk.*`、`c2.exynos.*`、`c2.goldfish.*` 等）排在队列最前端，同时将系统软件解码器保留在队列尾部（按 `c2.android.*` 现代 Codec2 软解优先于旧版 `OMX.google.*` 排序）。
   - **自动异常降级**：当播放途中抛出 `ERROR_CODE_DECODER_INIT_FAILED`、`ERROR_CODE_DECODER_QUERY_FAILED` 或 `ERROR_CODE_DECODING_FAILED` 时，`StreamPlayerController` 立即在保留当前绑定 `SurfaceView` 的前提下自动切换至 `SOFTWARE_ONLY` 重建渲染管线恢复画面，零黑屏闪退。
2. **`DecodeMode.SOFTWARE_ONLY`（强制兼容软解）**：
   用户可在直播间控制面板一键实时切换至软解模式。选择器仅暴露 `c2.android.avc.decoder` / `c2.android.hevc.decoder` 等纯软件解码器（仅在遇到无任何注册软解的冷门 MIME 时兜底回退全集），并通过 `AnalyticsListener.onVideoDecoderInitialized` 实时回传底层激活的解码器组件名至 UI 状态徽章（如 `硬解 · c2.qti.avc.decoder` 或 `软解 · c2.android.avc.decoder`）。

### 4.2 `SeamlessFlvRenewalDataSource` & `FlvTagSplicer`：攻克斗鱼 290 秒断流黑屏

斗鱼 H5 直播流 URL 带有硬性约 290~300 秒 TTL，到期后 CDN 直接关闭 TCP 连接。若等 Media3 触发 `STATE_ENDED` 再重新 `prepare()`，会产生 1~3 秒黑屏转圈与音频断裂。PureStream 在 Media3 `DataSource` 层实现了对解码器完全透明的 **进程内预连接 + FLV 标签级关键帧无缝拼接** 机制：

```mermaid
sequenceDiagram
    participant Exo as Media3 ExoPlayer
    participant DS as SeamlessFlvRenewalDataSource
    participant Splicer as FlvTagSplicer & FlvTimeline
    participant CDN1 as 上游 FLV 连接 #1 (0..285s)
    participant Ext as DouyuExtractor (白盒重签)
    participant CDN2 as 续期 FLV 连接 #2 (285s+)

    Exo->>DS: open(dataSpec) & 循环 read()
    DS->>CDN1: HTTP GET (分段 #0)
    CDN1-->>DS: 原始 FLV 字节块
    DS->>Splicer: processChunk (直通输出 + FlvDemuxer 记录 lastVideoTs/lastAudioTs)
    Splicer-->>Exo: 零延迟输出首段 FLV 数据

    Note over DS,Ext: t = 285s (expiresAt - 5s) 触发后台无感预取
    DS->>Ext: async onRenewStream() 重新签名新令牌
    Ext-->>DS: PlayableStream #2 (新过期时间 +290s)
    DS->>CDN2: 后台建立 HTTP 连接 #2 就绪

    Note over DS,Splicer: 切换上游并调用 splicer.beginContinuationSegment()
    DS->>CDN1: closeQuietly() (在 CDN 硬断流前主动优雅断开)
    CDN2-->>DS: 新连接起始 FLV 头部 + Metadata + SequenceHeader + 缓存旧 GOP
    DS->>Splicer: 剥离重复 9+4B FLV 头 / ScriptTag / SequenceHeader
    DS->>Splicer: 丢弃 timestamp <= lastVideoTs 的重叠回放帧
    Note over Splicer: 命中严格超前时间轴的第一个视频 Keyframe!
    Splicer-->>Exo: 从超前关键帧起无缝拼接输出连续 FLV Tag 流
```

- **全格式增量解析 (`FlvDemuxer`)**：支持任意碎片字节块（哪怕每次 `1 byte`）增量拼包，同时兼容传统 AVC/AAC FLV Tag 与 **Enhanced RTMP/FLV FourCC 扩展头（HEVC / AV1）**，正确读取 32 位扩展时间戳（24 位低位 + 8 位高位扩展）及 24 位有符号 CTS 计算 `ptsMs = dts + cts`。
- **音视频独立单调时间轴 (`FlvTimeline`)**：分别维护 `lastVideoTs` 与 `lastAudioTs`，丢弃新连接开头的 GOP 回放缓存帧时互不误伤交错音频包；另内置可选 `FlvAvSyncNormalizer` 自动校正部分移动端推流器 B 帧导致的 `40..500ms` 固定音画偏移。
- **断流后的播放时间轴**　播放器在续接时先按源时间去掉重复数据。首个保留的媒体包比上一段音视频末尾晚超过 500 毫秒时，将播放间隔收至 33 毫秒。音视频共用累计偏移，各自保持单调。只改写交给 Media3 的 FLV 时间戳，保留帧内容和合成时间偏移。录像分流仍收到源时间，可单独记录缺段。

---

### 4.3 HEVC 解封装、退房取消和 HLS 弱网恢复

- B 站将平台返回的编码写入 `StreamLine.videoCodec`。选路先遵守实际下发画质，同 CDN 同档优先 AVC FLV。Media3 1.11.1 的默认 FLV 读取器处理 AVC，只有标记为 HEVC 的 FLV 才进入 `HevcFlvExtractor`。它读取传统 Codec ID 12 或增强型 hvc1/hev1 标签，将长度前缀转换为 Annex B 起始码，解析 AAC 音轨和有符号 CTS。录像仍复用解封装前的原始标签。同一数据源只在相同编码间续接，跨编码切换交给播放器重新准备。
- `Call.useCancellable` 覆盖等待响应头和消费响应体两个阶段。同步 FLV 加载器用每个媒体源独立的 Job 管理建连、读流和预取，退房或替换时只取消该源拥有的请求。
- 播放中途发生缓冲时，默认 2 秒触发恢复。如果 HLS 列表在截止前 1 秒内刚加载完成，截止时间最多推迟到第 3 秒，重复返回列表不会继续延长。已有媒体字节流入时沿用原有的 4.5 秒上限。切换房间会重置恢复次数。
- 已出画的前台 FLV 在同一数据源上 20 秒内出现两次至少 1 秒且已恢复的缓冲，第三次缓冲达到 1.2 秒时复核可见性、分流订阅、录像、带内续接与恢复预算。近期列表优先使用下一条不同线路、同编码且有效的 FLV。长播列表过旧时可提前查询一次，只有同房间、同画质、同编码且确实更新的合适备线才提前切换。原流恢复时取消查询，普通恢复可复用本轮查询结果。准备新源、切换解码、转后台、开始录像或暂停都会重置计数。
- FLV 连接通过本地 OkHttp 标签关联请求序号。重开同一媒体源时优先使用本网络最近实际接通的有效请求地址，保留原始线路头，不复用重定向目标。在 120 秒内两次遇到非法 TLS 主机名的入口会暂时排到健康候选之后。最多跟踪 16 项，手选保留优先级，成功和换网清理记录。所有地址过期时同源同网仅发起一次过期刷新，成功接通后重置。录制续接按当前实际线路的截止时间预取。
- 刷新请求绑定当前播放器、媒体源和本次恢复任务。若初次加载或中途缓冲期间原流已正常播放，取消尚未完成的地址刷新，保留原流及其续期计划。画面冻结时播放器仍可能报告正在播放，此时继续执行恢复。
- Twitch HLS 首次建连时，卡顿检测等待 6 秒。每连续刷新一次，重连的准备阶段再多留 3 秒，最长 15 秒。每轮仍限 5 次自动刷新。等待时长仅作用于播放器准备阶段，取新地址所需的时间另计。中途缓冲和其他平台的检测阈值不变。
- Twitch 在播放中途触发缓冲恢复时，如果当前可跳转的直播窗口中，播放点距窗口起点不超过 12 秒且比默认播放点落后至少 12 秒，先在原线路跳到默认播放点。两项都按同一窗口计量，避免依赖手机时钟。启用 HLS 录制分流时跳过这个预防性操作。若 HLS 已发生 [Media3 直播窗口过期错误](https://developer.android.com/media/media3/exoplayer/live-streaming)，先在原媒体源执行 `seekToDefaultPosition()` 和 `prepare()`。两种操作各限每房间 30 秒一次，仍未恢复则沿用原有换线和续期逻辑。
- 普通 HLS 默认目标直播偏移为 4.5 秒。持续缓冲需要换源时，依据列表的 `EXT-X-TARGETDURATION`、有效的节目时间差和 1 秒加载余量增加目标，最高 10 秒。换房恢复默认值。
- Kick 使用 `KickLiveOffsetSource` 从已加载的首个常规媒体列表读取上述数据。若目标分片时长与加载余量之和已超过默认偏移，首次起播即调整目标和默认位置，对齐可用分片边界。点播、低延迟 HLS 和已声明起始偏移的列表跳过此策略。此过程不额外下载列表，不在起播后跳转。

### 4.4 听播、后台播放与画中画

- `LiveRoomUiState.isListening` 由独立音频档位或本地停用视频轨决定。Twitch 与 Kick 正在播放且没有录像时优先使用平台提供的独立音频。Kick 的音频地址保存在 `PlayableStream.audioOnlyQuality`，不参与视频清晰度排序。解析时缺少该档位可在已有音轨上停用视频。返回画面时优先选回同一房间上次使用的视频档位，并保留暂停状态。退房后清除本次听播状态。
- 混合流通过 Media3 的 `setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)` 停用视频轨，同时卸载画面和滚动弹幕，保留前台聊天。原始音视频仍在传输，可以复用原流录像。独立音频状态下禁用视频录像。
- 画面不可见且有选中的音视频轨时，亮屏连续播放 12 秒、息屏连续播放 5 秒后暂停视频解码。屏幕状态变化只调整截止时间，不重置本轮计时。复用播放监控的系统广播和采样，避免轮询。画中画可见、正在录制、没有音频、处于焦点中断或手动听播时跳过。自动状态独立于手动听播偏好。
- 播放服务启动请求绑定房间会话。若应用已不可见，系统拒绝将服务提升为前台服务时，复用无服务时的暂停逻辑。除录像等仍需持有播放器的场景外释放闲置资源，保留回到前台时的播放意愿。迟到的拒绝不能暂停已切换到的新房间。
- 自动恢复视频后，若该流之前有画面且仍在播放，窗口可见、渲染表面可用、已选中音视频轨且用户开启了卡顿自动刷新，等待首帧 8 秒未果才触发原有恢复流程。
- 定时关闭保存单调时钟截止时间，设置或替换时重新调度一次。回前台、网络或音频焦点恢复、重新准备和重新播放时复核。主动媒体播放命令会清理已过期的旧计时器。只有可见的倒计时使用逐秒更新，录像进度由计时控件直接订阅。
- 听播期间暂停画面冻结检测，保留缓冲检测。自动小窗和手动入口共用 `canEnterPiP`。离开应用是否保持播放由原有后台播放设置决定。
- 在画中画里轻点小窗，播放或缓冲时可选「停止播放」。停止后保留小窗和当前房间，按钮切换为「开始播放」。`MainActivity` 通过 `PiPPlaybackAction` 传递明确的操作，收到指令时核对画中画状态、房间会话和当前可执行操作，忽略重复点击和旧房间的延迟指令。
- 系统回收后台 Activity 时，若后台播放已开启且播放服务仍负责播放，房间由进程内的 `RealStreamUiBridge` 保留。新页面接回原会话。用户退房、划掉任务、关闭小窗和系统媒体停止仍会关闭会话。进程退出后不会自动重启服务。
- 同一 Media3 数据源重新打开 FLV 时重新创建 `FlvTagSplicer`，让新一轮读取获得完整文件头。录制端在同源重开时比对最近关键帧的时间戳、CRC32 与视频配置，按音频和视频各自的最后时间戳跳过已录部分。只保存校验值，不缓存整组视频帧。时间线重置时按新关键帧重新计算时间偏移。

### 4.5 视频缩放与实时播放详情

- `VideoZoomState` 跟随当前房间。第二根手指按下后，播放器接管这次手势，直到最后一根手指抬起。用两指间距计算 1 至 4 倍缩放，按中点移动画面。每次更新基于上次裁剪后的画面，手指反向移动时立即响应。平移量以视口尺寸的比例存储，按当前宽高比和视频边界裁剪。锁定、只听声音、画中画和打开面板时不接受双指变换。
- `LiveVideoSurface` 仅对视频应用变换。放大或使用覆盖模式时使用 `TextureView` 和可裁剪的图层，其余模式恢复 `SurfaceView`。弹幕与操作区不跟随缩放。进入画中画时显示正常尺寸，切换画幅、停播或离开房间会清空缩放。
- `PlaybackConnectionInterceptor` 只观测带有播放标识的成功响应。每个媒体源的 `PlaybackRoutes` 最多暂存 16 条连接信息。FLV 切到预取连接时才更新地址。实际连接显示重定向后的地址，线路轮换依据原始请求地址和线路标识，原地续接成功后保留更新的候选与请求头。HLS 分开保留列表和所选媒体分片，避免列表刷新替换分片连接信息。短暂停时，已到期的主动续期任务会等待恢复。切源、停止和错误恢复都会取消旧任务。
- `playbackDetails()` 仅在面板订阅期间采样。应用线程读取 Media3 状态，连接 IP 改变时在 IO 线程分块查询离线索引。`PSI2` 索引将地址按 4096 条分块，用相邻地址差表示区间起点。地区和网络名称分别按 512 条分块存放。一次查询读取目录、一个地址块及至多两个名称块，解压后的每块上限为 128 KiB。每秒采样数据不经过全局房间状态。详细信息的展示和反馈注意事项见[播放实测与反馈](PLAYBACK_DIAGNOSTICS.md)。

## 5. 120Hz LTPO 高刷无碰撞弹幕引擎与零 CPU 休眠 (`danmaku/`)

### 5.1 LTPO 高刷策略 (`MainActivity.applyDisplayRefreshPolicy`)

`RealStreamUiBridge` 根据高刷偏好、触摸起止、控件、实际弹幕运动和视频帧率选择策略。竖屏或全屏静看时，控件收起、没有触摸和滚动弹幕、视频帧率不超过 65 fps，连续 3.5 秒后请求 60 Hz。小窗不渲染滚动弹幕。触摸、高帧率视频等条件恢复时立即取消降频。关闭高刷偏好会选择固定的 60 Hz 策略。

`MainActivity` 统一收集策略。高刷时请求同分辨率下的最高刷新率。自动回落时，仅在当前模式已满足要求或系统明确支持无缝切换时指定物理显示模式，否则仅设置 60 Hz 偏好。实际显示刷新率还取决于系统调度。

### 5.2 4MB 预烘焙精灵缓存、单次 Quad Blit 绘制与零 CPU 空闲挂起 (`DanmakuSpriteCache` & `DanmakuStage`)
- **4 MiB 字节上限预烘焙 `ImageBitmap` 精灵缓存 (`DanmakuSpriteCache`)**：每条弹幕文本在入场时预烘焙为带对比度描边的 `ImageBitmap` 精灵（由 `DanmakuByteLruCache` 严格限制总像素内存 `<= 4 MiB`，并在退房与 `onTrimMemory` 时主动释放），120fps 逐帧渲染阶段结合 `DanmakuLaneAllocator` 纯 Kotlin 对象池在单一 `Canvas` 内仅执行单次 GPU `drawImage` Quad Blit，**零帧内排版计算、零逐帧文本光栅化、零 Compose 组件树重组**。
- **空闲零 CPU 挂起（Zero-CPU Idle Parking）**：
  ```kotlin
  while (isActive) {
      if (!allocator.hasWork) {
          wakeSignal.receive() // 无弹幕时完全挂起，停止申请 VSYNC，0% CPU 占用！
      }
      var lastFrameNanos = 0L
      while (isActive && allocator.hasWork) {
          withFrameNanos { frameTimeNanos -> /* 120Hz 物理步进 */ }
      }
  }
  ```
  没有待渲染的弹幕时，动画循环等待 `Channel.CONFLATED` 唤醒信号。暂停视频时停止逐帧更新，进入画中画时卸载弹幕层。页面收到 `ON_STOP` 时清空轨道、精灵缓存和动画标记，回到前台后从新收到的消息开始显示。
  只有固定弹幕时，等待最早的消失时间或排队超时，收到新消息立即唤醒。入口拥挤时，先按相同的文本截断和描边规则测宽。每帧最多探测 16 条新宽度，队列只保留宽度，改字体或描边后重新计算。通过追尾检测后才生成位图。

  `ChatHistory` 在主线程保留最近 200 条聊天。面板有订阅者时才按 110 毫秒窗口批量发布列表，恢复订阅时立即补齐当前快照。

### 5.3 追尾防碰撞运动学与实时区域裁剪 (`DanmakuKinematics` & `DanmakuLaneAllocator`)
- **横屏角速度宽度补偿**：滚动持续时间按 `duration = (6.8 / speedFactor) * (widthDp / 360)^0.45`（上限 `1.85x`）自适应缩放，确保从竖屏小窗切换至横屏全屏或平板宽屏时，弹幕保持自然舒适的视觉角速度而非暴增两倍速。
- **实时显示区域 (`areaFraction`) 与透明度联动**：修改显示区域（如全屏 -> `1/2` 半屏 -> `1/4` 屏）时，`updateEnvironment` 立即重算轨道数 `laneCount`、实时剔除超出新轨道上限的存量弹幕，并配合 `Canvas` `clipRect` 严格限制渲染边界。
- **数学追尾防碰撞不等式 (`canFitScrollLane`)**：
  由于长文本弹幕总位移 `(W_view + W_bullet)` 更大，在相同渡越时间下其线速度 $v_{\text{new}}$ 高于前一条短弹幕 $v_{\text{prev}}$。分配轨道时同时检验**发射间距条件**与**出口不追尾条件**：
  1. 当前间距：$x_{\text{prev}} + w_{\text{prev}} + \text{gap} \le W_{\text{view}}$
  2. 出口追尾校验（当 $v_{\text{new}} > v_{\text{prev}}$ 时）：前车完全驶离左边界需时 $t_{\text{exit}} = \frac{\max(0, x_{\text{prev}} + w_{\text{prev}})}{v_{\text{prev}}}$，新弹幕在 $t_{\text{exit}}$ 时刻的左边缘位置必须满足：
     $$W_{\text{view}} - v_{\text{new}} \cdot t_{\text{exit}} \ge \text{gap}$$
  若所有轨道均不满足，则弹幕暂存有界等待队列（最长等待 `1600ms` 自动丢弃过期积压），从数学上保证同轨道 100% 零重叠、零追尾。

---

### 5.4 直播间弹幕屏蔽

`DanmakuFilters` 随偏好设置持久化，关键词和昵称各最多 100 条，每条最多 64 个字符。规则变化时按房间所属平台重建 `DanmakuFilter`，在批量聊天队列和画面弹幕分发之前匹配。昵称按全名和平台匹配，关键词按字面量匹配，支持单独隐藏系统消息与醒目留言。修改规则同时清理已保留的聊天和屏幕弹幕，无需重连。关掉屏蔽会保留配置，先前丢弃的消息不会补回。

## 6. 零重复拉流共享复用与崩溃安全直播录像引擎 (`core/platform/LiveStreamTap.kt` & `recorder/`)

`LiveStreamRecorder` 优先通过 `StreamPlayerController` 的 `LiveStreamTapProvider` 接收播放中的音视频，复用兼容线路的下载数据。播放器暂停、数据长时间停滞或线路不兼容时可以临时独立续录。

1. **HTTP-FLV 零拷贝单流分流与中途 `0 ms` 关键帧重基 (`FlvTagSplicer` + `FlvRecordingMuxer`)**：
   - `ZeroCopySplicedBuffer` 先写入 Media3 当前请求的范围，仅暂存超出的尾部。拆包与输出缓冲在同一播放流内各自最多保留 1 MiB 复用容量，重置时收缩。内存回收通知由加载线程在读取间隙处理，保留尚未解析完整的标签。
   - `FlvTagSplicer` 以 `@Volatile` 无锁快照维护修正后的 13 字节 FLV 文件头（含虎牙腾讯云 `0x01 -> 0x05` 音视频标志位修正）、`onMetaData` 脚本标签及最新音视频编解码 `Sequence Header`（`attachFlvTap` 采用 Dekker 先注册监听后读取快照顺序确保零并发漏采）。
   - 用户中途任意时刻点击录制，`FlvRecordingMuxer` 直接注入缓存引导头并在首个 IDR 关键帧处将录制文件时间轴重基至 `0 ms`，采用 11 字节头部暂存区零拷贝写出 `FlvTag.raw` 净荷；当播放端发生 285s 预取续期、切换线路/画质或 2s 卡顿重连（`sourceGeneration` 递增）时，自动完成 GOP 重叠去重、单调时间戳重基与变更 `SPS/PPS` 带内 NALU 注入。
   - 录制跟随已激活的请求地址和请求头。FLV 文件固定首段视频编码，若观看端改用另一种编码，录制器尝试独立接回原编码。实际收到的 AVC、HEVC 等视频标签与已写内容不兼容时停止追加，保存可用片段并提示。
   - 同一时钟下按关键帧与解码时间识别重复内容。跨连接的时钟改变时，`FlvHandoffHistory` 在最近 12 秒内查找唯一的匹配关键帧，并核对紧随的音频包和时间间隔。匹配后按两条轨道各自的末尾位置接续。历史最多存 16 组摘要，等待确认时最多暂存一个 1 MiB 以内的关键帧。
   - `FlvRecordingTracks` 统计实际写入的媒体帧及 AAC 配置。保存前刷新缓冲区，再按实际轨道修正可定位文件的 FLV 标志位。配置缺失或无法写入必要标记时保留文件并附警告。
2. **HLS (`.m3u8` TS / CMAF fMP4 `#EXT-X-MAP` / LL-HLS `#EXT-X-PART`) 零额外请求分片复用 (`HlsStreamTapHub` + `TeeingHlsDataSource`)**：
   - 未开启录制时媒体分片 `read()` 100% 零拷贝直通；观看期间仅在内存中轻量缓存最新子播放列表元数据与 `#EXT-X-MAP` 初始化头字节（单份上限 `<= 512 KiB`）。
   - 开启录制后直接从内存写出 `init.mp4`，并按 `64 KiB` 内存块暂存 ExoPlayer 正在读取的媒体分片或低延迟 `#EXT-X-PART` 子分片，严格仅在到达完整 `C.RESULT_END_OF_INPUT`（且过滤 `DataSpec.subrange` 断点子区间重试与网络中断残片）时投递至录制队列，由 `HlsSegmentTracker` 统一完成全分片与子分片单调去重落盘。
   - 在同一条时间线上，按媒体序号和 PART 位置识别分片，允许直播源循环使用文件名。已有媒体写入后，独立续录中的完整直播分片返回 404 或 410 时，优先恢复播放端共享。无法恢复共享且服务端未要求等待时，同一写入进度最多重载一次清单。
   - 共享与独立续录交接时，`HlsHandoffHistory` 保留最近 12 个完整分片的摘要以识别回播。首次探测失败、主动续期和出错重试共用 HLS 选路，保留候选请求头及独立音轨声明。
   - `Fmp4RecordingTimeline` 对可识别的分片 MP4，按初始化段的音视频时间单位和同一起点调整 `tfdt`，原始媒体数据保持不变。遇到缺少参考帧的开头时，仅在确认后方有独立解码帧后跳过前导视频，保留全部音频。跨分片时最多暂存 128 个位置，保存时尝试在可定位的文件中修正。为避免 mpv 从首个画面起截掉前面的声音，若确认已跳过全部不可解码的开头，且独立首帧有明确时长、布局受支持、时间差不超过 10 秒，则仅将首帧移至起点并延长其显示时长。所有音频和后续视频帧的时间保持不变。`openingHoldMs` 记录首帧的解码时间前移量。首段无法识别就整份原样保存，开始调整后若遇无法接续的时间格式，则保留已写入的片段并提示。日志中的 `adjusted` 统计处理过的轨道片段数，其中包含跳过的前导视频片段。
3. **非阻塞有界背压与停止 / 来电独立连接无缝桥接 (`SharedStreamTapQueues` + `LiveStreamRecorder`)**：
   - 共享队列的媒体预算为 FLV 6 MiB 或 512 个标签、HLS 24 MiB。FLV 先预留预算再复制，视频溢出时在生产端按到达顺序丢弃后续依赖帧，直到接收新的关键帧。音频独立参与预算，配置标签单独投递。
   - 停止观看、来电或播放线路无法共享时可临时独立续录。FLV 共享连接暂停且 1.2 秒未送达媒体，或连续 12 秒未见媒体时会尝试独立连接。重连的文件头不会重置计时。含视频的共享流恢复时，等到关键帧后关闭独立连接，排空其队列，再重放共享流的序列头并接回画面。停止录制时也先排空已入队的完整标签。
   - 独立连接拿到关键帧前只暂存最新的文件头和编码配置，保留原共享流的解码参考。此时同一来源、同一连续段没有发生重置或跳帧，原流可以直接接续。若参考已中断，需要从下一关键帧开始。
   - HLS 在共享队列等待期间由分片、断开和停止事件唤醒。在无需尝试重新共享时，独立录制直接等待下次清单刷新或停止信号。
4. **崩溃安全周期落盘与双存储后端**：
   - `PeriodicFlushCountingStream` 在写入过程中按字节阈值与时间间隔自动高频 `flush()`，并提供每秒更新的 `RecordingState.Recording(bytesWritten, durationSec)` 实时进度流。
   - 录像完成时在同一临界区释放活动会话并发布最终状态。仅保留最近 8 个已保存条目的索引结果，用于处理按会话 ID 发出的迟到停止请求。
   - 保存时，HLS 时长按实际提交的完整媒体段或 PART 累加，缺少时长数据时回退到录制耗时。除开头定格外，保留音视频轨道间的相对时间和断档，播放器显示的时长可能包含断档。文件保存成功后通过回调提交给 `RecordingIndexWriter`，手动停止和自然结束按同一会话 ID 去重。
   - **主存储（Android 10–17 免权限系统相册可见）**：通过 `MediaStore.Video.Media` 写入 `Movies/PureStream/`，录制期间标记 `IS_PENDING = 1`，停止时更新实际文件大小与时长并置 `IS_PENDING = 0`。
   - 系统媒体库不可用时，依次尝试应用专属外部影片目录和内部 `filesDir/Movies/PureStream`。通过限定路径的 FileProvider 提供只读播放入口。
5. **录像回放**
   - 「播放」通过 Android 的 `ACTION_VIEW` 调用外部播放器。「人声回放」使用未导出的 `RecordingReplayActivity`，只读取本地媒体库或应用文件。FLV 文件开头最多探测 2 MiB。对确有 AAC 配置却缺少音轨标记的文件，仅在读取缓冲区补标记。文件声明有音频而探测无法确认时，先按原声明播放，首次准备失败或超时才尝试只读视频。
   - `RecordingVoiceProcessor` 仅处理本地回放的单、双声道 16 位 PCM。原声逐字节直通，单独选择声道时将该声道送到两边。增强模式提升中央声像的语音频段并限制峰值，也可能增强同频的背景声音。直播拉流、录制文件及外部播放器均不经过这段处理。

---

## 7. 持久化、SAF 备份与公私仓通用自更新 (`data/` & `updater/`)

### 7.1 首帧预热持久化、五平台会话自动续期协调与 SAF 免权限 JSON 备份
- `AppPreferencesRepository`（实现 `PlatformAuthStore`）与 `UserLibraryRepository` 基于 Jetpack `DataStore<Preferences>` 构建，在初始化阶段通过 `Dispatchers.IO` 预热内存 `StateFlow`，确保应用冷启动首帧即准确呈现用户选定的主题（含 `#000000` AMOLED 纯黑模式）、五平台 Cookie 与 `PlatformAuthHealth` 六态健康档案（`NOT_LOGGED_IN` / `UNVERIFIED` / `VERIFYING` / `VALID` / `EXPIRED` / `INVALID_FORMAT`，瞬态 `VERIFYING` 仅驻留内存不落盘，所有自动续期回写与状态更新均采用绑定 `expectedCookie` 的事务级 CAS 校验）。
- `PlatformSessionCoordinator` 采用**零后台定时器**的离散事件驱动架构（冷启动延迟 2.5s 巡检、回前台 30 分钟冷却/15 分钟临期复核、业务请求游客降级 60s 防抖被动上报、「我的」页手动一键检测），统一编排五大平台官方静默续期与权威验活（B 站 RSA-OAEP `MGF1-SHA256` `CorrespondPath` 5 步 `cookie/refresh` + `GenWebTicket`；虎牙 `checkLogin` + UDB `cookieExchange`/`credLogin`；斗鱼全量保留 `LTP0` `safeAuth` 换新 H5 JWT + `specialHeadList`；抖音 `sid_guard` 硬过期预检 + `webcast/user/me` + `passport/token/beat/v2` 滑动续期 + 双接口失效确认；快手零 SSR `baseuser/userinfo` + `passToken` 双跳 STS 换发 `web_st`/`web_ph`），严格执行断网/5xx/风控 `TransientError` 零误杀保护，并与全屏/PiP 播放器状态彻底解耦以保持 `0.0 次/秒` 额外重组。
- `UserLibraryRepository` 在 DataStore 事务里维护关注及分组。分组只保存标识、名称和平台房间键集合，不复制房间对象。每位主播可加入多个组，取消关注同时移除成员关系。刷新和导入按短号及真实房号匹配已关注房间。组内筛选仅处理本地列表。
- `BackupManager` 使用 SAF 导入导出 UTF-8 JSON。版本 2 新增 `followGroups` 和 `preferences.danmakuFilters`，兼容版本 1，并保留旧备份中仍存在的房间的本机分组关系。登录 Cookie 不在备份中，GitHub 令牌及临时弹幕连接信息在导入和导出时均会移除。若本机已有私有更新凭证，保留它所绑定的本地仓库配置。
- 恢复时先限长读取并解析成 `BackupPreview`，预览、确认使用同一个快照。默认合并关注、同名分组、收藏、历史和屏蔽规则，保留本机主题与播放偏好。合并时保留两端置顶。观看和搜索历史分别最多保留 100 和 20 项，先保留本机最近记录。手动选择覆盖时区分缺失字段和显式空列表，未提供的列表保持不变。

### 7.2 Public / Private 双模 GitHub Releases 自更新 (`GithubReleaseUpdater`)
- **语义化版本判定 (`VersionComparator`)**：自动剥离 `v`/`V` 前缀，按数值段逐级比对，且严格遵循 SemVer 预发布优先级（如 `1.0.0 > 1.0.0-rc.1 > 0.9.0`）。
- **预发布与私有仓库智能探测**：请求 `/repos/{owner}/{repo}/releases/latest` 若返回 `404`（例如仓库仅发布了 Pre-release，或仓库为 Private），自动回退探测 `/releases?per_page=5`；若仍为 `404` 则精准提示用户检查仓库路径或配置只读 Fine-Grained PAT (`Contents: Read-only`)。
- **跨域名 302 鉴权剥离下载与 APK 魔数校验**：
  - **Public 仓库（无 Token）**：直接流式下载 `browser_download_url`（优先匹配 `arm64-v8a` 或 `universal` APK 资产）。
  - **Private 仓库（配置 Token）**：请求 GitHub API 资产端点 `apiAssetUrl`，携带 `Authorization: Bearer <token>` 与 `Accept: application/octet-stream`。OkHttp 自动跟随 GitHub 返回的 `302 Found` 重定向至 `objects.githubusercontent.com` S3 预签名地址，并在跨主机跳转时**自动剥离 `Authorization` 请求头**（避免 S3 因多重鉴权头返回 `400 Bad Request`）。
  - **完整性与安装安全**：先写入 `.part` 临时文件，下载完毕后校验 ZIP/APK 4 字节文件头魔数（`0x50 0x4B 0x03 0x04`）防止错误 HTML/JSON 网页被当作安装包；校验通过后原子重命名，检查 `canRequestPackageInstalls()` 权限并通过 `${applicationId}.fileprovider` 调起系统包安装器。

## 8. 播放实测与日志摘要

- `RealStreamUiBridge` 按直播间创建 `PlaybackMonitor`，切换画质或重建播放器沿用同一会话，退房时解除监听和系统广播。采集独立于 UI 状态，详细口径见[实测说明](PLAYBACK_DIAGNOSTICS.md)。
- `SessionHealth` 以单调时钟对播放器状态分段计时。`WatchMedia` 从 Media3 获取加载完成、解码器、输出帧、欠载和错误事件。`StreamTotals` 在读数之间复用已有计数器，播放器重置后丢弃跨代差分。没有增加逐帧回调或定时唤醒。
- `DeviceSampler` 在 IO 线程读取设备和系统状态。合并相近的事件采样请求，正常播放约每分钟采样。`PowerWindows` 在切换解码器、暂停或采样断档时重新计时。日常读数允许最多 2 秒已恢复的短缓冲，软硬解对比要求全程无再缓冲。独立音频、禁用视频轨和无法识别的解码器都单独计时。
- `PlaybackNetwork` 在打开 Twitch 或 Kick 时按 API 与 CDN 分组，OkHttp 在创建请求时绑定所属会话。连接耗时用固定分桶，HLS 完整下载由 Media3 单独统计。不新增探测请求，不保存网址或地址。
- HLS 加载监听器挂在各自的 HLS 媒体源上，回调保留所属会话的统计对象。旧 FLV 完成时不会被当成新 HLS 的分片。跨会话功耗估算由进程内 `MixedPower` 复用已有读数，供电状态变化或清空日志后重新计算。
- `RollingFileLogger` 启动时从已有日志尾部检查未结束的会话，Android 11 及以上可按本应用进程与时间查询系统退出记录。`PlaybackDigest` 在复制或导出时从两段滚动日志按字段白名单生成限长摘要。仅在生成摘要时，`PlaybackTrend` 才按分钟数据计算前段和末段增量。摘要随原日志轮转和清空，没有独立数据库或上传任务。
