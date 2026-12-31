# PureStream · 流光直播

<p align="center">
  <strong>为 Android 手机、电视与投影仪、Apple Silicon Mac 开发的轻量原生直播客户端</strong><br/>
  <sub>哔哩哔哩 (Bilibili) · 虎牙直播 (Huya) · 斗鱼直播 (Douyu) · 抖音直播 (Douyin) · 快手直播 (Kuaishou) · Twitch · Kick ｜ Kotlin · Compose ｜ Swift · SwiftUI · AppKit</sub>
</p>

<p align="center">
  <img alt="Android 17 API 37.2" src="https://img.shields.io/badge/Android_17-API_37.2-3DDC84?logo=android&logoColor=white" />
  <img alt="手机 Android 9+" src="https://img.shields.io/badge/Phone-Android_9+-4CAF50" />
  <img alt="电视与投影仪 Android 6+" src="https://img.shields.io/badge/TV-Android_6+-00796B" />
  <img alt="macOS 14+ Apple Silicon" src="https://img.shields.io/badge/macOS_14+-Apple_Silicon-333333?logo=apple" />
  <img alt="Kotlin 2.5" src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white" />
  <img alt="Compose M3 Expressive" src="https://img.shields.io/badge/Material_3_Expressive-1.5.0-0061A4?logo=jetpackcompose&logoColor=white" />
  <img alt="Media3 1.11.1" src="https://img.shields.io/badge/Media3-1.11.1-FF6F00" />
  <img alt="手机约 10 MiB，电视约 2.7 MiB" src="https://img.shields.io/badge/APK-Phone_~10_MiB_·_TV_~2.7_MiB-00BFA5" />
  <img alt="16KB Page Size" src="https://img.shields.io/badge/Page_Size-16_KB_Compliant-6200EA" />
  <a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/License-MIT-blue.svg" /></a>
</p>

---

## 项目简介

**PureStream (`流光直播`)** 是面向 Android 与 macOS 的开源多平台直播聚合播放器。手机版面向 **Android 17 (API 37.2)** 与 **Jetpack Compose Material 3 Expressive (`1.5.0`)** 规范构建，在 **零广告、零后台追踪、零臃肿原生依赖** 的前提下，将 **哔哩哔哩、虎牙直播、斗鱼直播、抖音直播、快手直播、Twitch、Kick** 海内外七大主流直播平台的实时看播、120Hz 满帧精灵弹幕、多线路无感切换、长时不断流续期与无损直播录像融于一体。

[从同一发行页下载三个版本及其 SHA-256 校验文件](https://github.com/Kasugano-bot/stream/releases/latest)。Mac 与手机沿用「发现、关注、分区、我的」四个入口，支持 JSON 备份互通。两个 Android 版本可以安装在同一台设备上，登录、设置和观看记录各自保存。电视版重点适配 Android 6–13，支持遥控器操作。播放时打开「节点」后，可按确定键在线查询当前直播线路的 IP 属地。

| 设备 | 安装包 | 使用方式 |
| --- | --- | --- |
| Android 电视、机顶盒、投影仪，Android 6.0 起，含 32 位 ARMv7 | `PureStream-vX.Y.Z-tv-release.apk`，约 2.7 MiB | [遥控器操作、1080p 性能档、兼容显示和手机备份导入](docs/ANDROID_TV.md) |
| Apple Silicon Mac，macOS 14 起 | `PureStream-vX.Y.Z-macos-arm64.zip`，约 3.5 MiB | [安装、签名、功能差异、快捷键与性能实测](docs/MACOS.md) |
| Android 手机，Android 9 起 | `PureStream-vX.Y.Z-universal-release.apk`，约 10 MiB | 下方的触屏使用指南。包含约 2.95 MiB 的离线 IP 属地与运营商索引 |

> 深入阅读底层协议与多媒体管线设计请参阅：[**架构设计与 2026 协议工程白皮书 (`docs/ARCHITECTURE.md`)**](docs/ARCHITECTURE.md) ｜ 版本演进记录请参阅：[**更新日志 (`CHANGELOG.md`)**](CHANGELOG.md)。

---

## 核心特性亮点

[下载三个正式版](https://github.com/Kasugano-bot/stream/releases/latest) · [Mac 使用指南](docs/MACOS.md) · [电视与投影版](docs/ANDROID_TV.md) · [同类项目调研与功能取舍](docs/FEATURE_RESEARCH.md)

### 手机使用指南

| 想做什么 | 操作 |
| --- | --- |
| 把不同平台的主播放在一起 | 在「关注」右上角点「⋯ → 新建分组」，搜索并勾选主播。点页头切换分组，长按主播可置顶或调整分组。每位主播可加入多个分组，删除分组会保留关注。 |
| 快速查看关注 | 右上角切换封面网格与头像列表，下拉刷新。出现多种直播状态时，可按状态筛选。 |
| 过滤弹幕和聊天 | 长按聊天消息即可按昵称或关键词屏蔽。也可从直播间弹幕设置或「我的」进入「弹幕屏蔽」。关键词按普通文本匹配，昵称按完整显示名匹配，可限定平台。同平台同昵称的用户会同时受影响。关闭屏蔽会保留规则。 |
| 防止观看时误触 | 点画面右侧的锁形按钮即可收起操作栏。轻点画面或按返回键会短暂显示解锁图标，点它恢复操作。 |
| 在画中画中停播或继续观看 | 轻点小窗，选择「停止播放」保留小窗。再次轻点，选择「开始播放」回到直播进度。关闭小窗会退出直播间。 |
| 放大局部画面 | 双指向外滑动放大，最高 4 倍。放大后双指同向拖动，捏合缩小。到达画面边缘或最大倍率后，反向移动即可回退。点击「还原画面」恢复尺寸，按钮消失后轻点画面可再次显示。 |
| 查看实时播放详情 | 播放时点画面上的网速或「更多 → 播放详情」。在面板内上下滑动查看连接、编码、缓冲和丢帧数据。默认只显示地址的域名和端口，展开后的完整地址可能含临时凭证，请勿分享。 |
| 录下直播和回听主播说话 | 点画面上的「录像」开始，再点计时停止。进入「我的 → 直播录像」，点「播放」可用 mpv 等外部播放器。点「人声回放」可增强语音频段、切回原声，或在立体声录像中分别听左、右声道。这些选项只影响内置回放，原文件保持不变。 |
| 锁屏听直播 | 在直播间「更多」打开「只听声音」和「后台播放」。听播时不弹出小窗，点「恢复画面」可切回视频。Twitch 和 Kick 提供「独立音频」时只拉音频流，「原线路」会停止视频解码，网络仍传输原始音视频。录制中使用原线路，可继续录下画面。 |
| 反馈卡顿、耗电或锁屏中断 | 正常退房后，在「我的 → 运行日志」点「复制播放摘要」。若应用意外退出，先重开。摘要保留设备型号、版本、平台与时间，省略房间号和请求地址。完整日志另用「导出文件」。详见[实测方法和字段说明](docs/PLAYBACK_DIAGNOSTICS.md)。 |
| 从旧设备导入 | 在「我的」点「恢复备份」并选择 JSON 文件，先预览数据数量。默认「合并」会保留本机的主题和播放设置，并合并置顶、同名分组及屏蔽规则。历史记录超出上限时优先保留本机最近的记录。选择「覆盖」后，文件中包含的列表会替换本机对应数据，空列表也会生效。 |

### 播放与界面

- **Android 17 (API 37.2) & Material 3 Expressive 1.5.0 视觉体系**
  采用 `MotionScheme.expressive()` 物理弹性过渡曲线、Android 12–17 动态壁纸取色（Dynamic Color）与 `#000000` **纯黑省电 (AMOLED)** 模式。基于 `NavigationSuiteScaffold` 自适应手机底栏（`< 680.dp`）与平板/折叠屏侧边导航双栏布局（`>= 680.dp`），支持卡片共享元素过渡（`SharedTransitionLayout`）、预测性返回手势（Predictive Back）以及无缝缩放 **自动画中画 (Auto-PiP)**。
- **约 10 MiB 的 R8 安装包**
  彻底摒弃嵌入式 JavaScript 引擎（QuickJS / V8）、重型 Protobuf 运行库与数十 MB 的第三方播放器 SDK，全套签名与二进制协议栈均由纯 Kotlin 编写，启动迅速、内存占用极低。
- **16 KB 内存页大小 & 120Hz LTPO 高刷原生支持**
  支持 **16 KB 内存页**和 **120 / 144 / 165 Hz 高刷**。开启高刷后，竖屏、全屏或小窗静看普通帧率视频时会尝试回落至 60 Hz。触摸、滚动弹幕和高帧率视频优先高刷，实际刷新率由设备决定。
- **B 站 / 虎牙 / 斗鱼 / 抖音 / 快手 / Twitch / Kick 海内外七大平台深度聚合**
  提供七平台交错「精选聚合」流（内置 6 秒单平台网络超时隔离）、全品类分区浏览、全网跨平台并发搜索、`Semaphore(6)` 有界并发关注状态刷新（置顶优先 -> 直播中 -> 轮播 -> 未开播），以及粘贴 App 分享口令短链或快捷指令一键直达直播间（如 `https://www.twitch.tv/shroud`、`https://kick.com/xqc`、`https://v.douyin.com/...`、`https://v.kuaishou.com/...`、`https://live.bilibili.com/6`、`twitch shroud`、`kick xqc`、`抖音 954422906607`、`快手 jiutianhu`、`虎牙 lpl`、`douyu:9999`）。Twitch 与 Kick 全程 **100% 免登录**直享不封顶物理最高原画（含 `usher/v2` `av1,h265,h264` 多编码原画与 AWS IVS `chunked` 无损原画）、全网搜索与实时彩色弹幕，应用内自动隐藏冗余登录入口保持界面纯净。
- **硬件解码默认优先 + 软件解码兼容回退 + HWC 零拷贝合成**
  自定义 Media3 `AdaptiveDecodeCodecSelector` 默认优先调度芯片硬件加速解码器，默认通过 `SurfaceView` HWC 硬件叠加层零拷贝直出（仅在 `COVER` 铺满裁剪模式下按需回退 `TextureView`），并在显式停止或退房时即时隐藏清屏杜绝残影；遇到特殊编码流或设备硬解异常时自动无感回退至现代 Codec2 软件解码器（`c2.android.avc/hevc.decoder`），支持直播间内一键切换软/硬解并实时显示当前激活解码器名称。
- **120fps 满帧无碰撞精灵弹幕（支持区域和透明度实时调节）**
  基于 `withFrameNanos` + 4 MiB 字节上限预烘焙 `ImageBitmap` 精灵缓存（`DanmakuSpriteCache`）+ 纯 Kotlin 对象池（`DanmakuLaneAllocator`）执行单次 Quad Blit 渲染，内置数学追尾防碰撞分配算法（`canFitScrollLane`）、横屏角速度宽度补偿与对比度描边；支持 **显示区域（`1/4` / 半屏 / `3/4` / 全屏）**、**不透明度（`10%–100%`）**、字号、速度、同屏上限实时调节；画面无弹幕或停止播放时自动进入 **0% CPU 空闲挂起** 状态。
- **多码率画质 & 多 CDN 主干线路优选切换（横竖屏自适应全滚动面板）**
  支持原画（含登录态高码率 2K/4K 与虎牙剥离 `-imgplus` 的 20M–30M 真原画）、蓝光、超清、流畅多档画质与十余条 CDN 节点顺滑上下滚动点选；自动按实时健康权重（如虎牙 `iWebPriorityRate`）与一级骨干 CDN 置顶优选，拉黑/降权高抖动 P2P 与自建限速节点（B 站 `mcdn`、虎牙 `HY`/`HYZJ`、斗鱼 `scdn*`），并在单节点故障时跨候选线路无缝热切换。
- **全平台防风控不断流协议栈 & FLV 时间戳重基无缝续流**
  为 HTTP-FLV 配备独立 `HTTP/1.1` 长连接传输通道（规避 CDN HTTP/2 `GOAWAY` 回收断连）：虎牙采用 HTTPS WUP 权威签发 + `(ctype, t)` 强一致校验 + **24 小时 `wsTime` 延展**彻底告别 30 秒/5 分钟风控断流；斗鱼支持 `enc_time <= 10,000` 扫码登录高迭代签名、已登录 `Cookie` 直连免断流及匿名 285 秒 `SeamlessFlvRenewalDataSource` + `FlvTagSplicer` 提前静默续期；`FlvTagSplicer` 原生支持重连后 **FLV 时间戳归零 (`ts = 0`) 与跨 CDN 时钟偏移首关键帧即时重基拼接**，连续观看数小时零黑屏、零死锁。
- **直播缓冲和画面卡住时自动恢复**
  默认在播放中途持续卡顿 2 秒时尝试恢复。HLS 播放列表刚到时最多再等 1 秒，已有媒体数据到达时最多等到 4.5 秒，减少弱网下的重复重连。普通 HLS 因中途缓冲重新连接时，会参考播放列表的刷新间隔为当前直播间多留余量。听播时只检测缓冲，暂停或退房时停止检测。
  前台播放 FLV 时，若刚取得线路列表就连续卡顿，前两次各缓冲至少 1 秒，第三次持续 1.2 秒时会尝试切换到同编码的备用 FLV 线路。仅在列表取得后 20 秒内、已开启自动恢复、没有录像且没有续接时生效。
- **后台播放与省电**
  开启后台播放后，普通音视频直播在画面不可见时保留音频。亮屏切应用 12 秒后、锁屏 5 秒后暂停视频解码，短暂切回可省去一次重新开流。回到前台或进入可见小窗时自动恢复画面。录像中、没有选中音轨或已手动听播时保持原行为。原线路仍可能传输视频数据。全屏时聊天只保留最近 200 条，重新打开面板时再刷新列表。
- **FLV 与 HLS 直播录像**
  边看边录时，兼容的线路直接复用播放器收到的原始音视频，避免重复下载和重编码。FLV 从关键帧开始保存，HLS 支持 MPEG-TS、CMAF fMP4 和低延迟分片。暂停观看、来电或播放端切换视频编码时，可能需要临时独立连接。能接回兼容的播放流时再恢复共享。录像默认保存到 `Movies/PureStream`，部分设备会使用应用专属目录。若网络中断或媒体不兼容，应用会尽量保留已录片段并提示。
- **录像声音**
  人声回放可在单、双声道录像中突出常见语音频段，游戏声或配乐也可能随之变响。若外部播放器中听不清讲话，可在同一处切换「原声」「人声增强」「左声道」「右声道」对比。没有录入的声音无法由增强模式还原。
- **五大平台统一三种账号登录方式 + 凭证自动静默续期与失效提醒**
  **B 站、虎牙（UDB 官方扫码）、斗鱼、抖音（`login.douyin.com` P-256 官方纯 HTTP 跨设备扫码 + `www.douyin.com/login_page` 7.7KB 官方独立 H5 免扫码验证码/密码直登自动提取）、快手（`id.kuaishou.com` 长轮询官方扫码）五大平台全部支持应用内二维码扫码登录、内置 WebView 网页登录自动嗅探保存 Cookie（拦截自定义唤起协议并防滑块手势冲突）与手动 Cookie 导入**。内置零后台轮询的**五平台官方协议级会话自动续期与零误杀失效检测协调器**（B 站 RSA-OAEP `cookie/refresh` + `bili_ticket`、虎牙 UDB `cookieExchange` + `credLogin`、斗鱼 `LTP0` `safeAuth`、抖音 `passport/token/beat/v2` 心跳续期、快手 `passToken` 双跳 STS 换票），支持底栏角标、「我的」账号中心一键检测与直播间内原地重登热升级原画/实名弹幕。
- **本地诊断与可选分享**
  运行日志支持按版本汇总播放时长、卡顿和未收尾场次。复制或手动在线分享时默认使用播放摘要，其中包含设备型号，省略房间号和请求地址。另可单次选择向 `paste.debian.net` 上传最近 144 KiB 日志，或导出最多 3 MiB 的完整文件。查看和导出时会重新遮盖已知凭证、分享标识、录像文件名、IP 和搜索参数。详细日志仍可能含房间号和主播名，请在分享前检查。
- **免权限 SAF JSON 备份与恢复**
  从「我的」通过系统文件选择器导出或恢复偏好、弹幕屏蔽规则、关注与分组、置顶、收藏分区、观看与搜索历史。兼容旧版 JSON 备份。备份不含登录 Cookie、GitHub 令牌和临时弹幕连接令牌，仍包含个人观看记录，请妥善保管。
- **内置 GitHub Releases 自更新（同时支持 Public 与 Private 仓库）**
  遵循 SemVer 语义化版本比对（自动识别正式版与 `-rc`/`-beta` 预发布版）；公开仓库免配置直连下载，私有仓库仅需填入只读 GitHub Token 即可通过 API 资产流跨域名安全重定向下载，内置 ZIP/APK `0x504B0304` 魔数校验与 `FileProvider` 一键安装。

---

## 系统架构概览

```mermaid
flowchart LR
    subgraph UI["Jetpack Compose UI (Material 3 Expressive 1.5.0)"]
        Nav["PureStreamRootApp\n手机底栏 / 平板折叠屏双栏"]
        Pages["发现 · 关注 · 分区\n全网搜索直达 · 直播间 · 我的"]
    end

    Bridge["RealStreamUiBridge\n响应式 StateFlow / SharedFlow 中枢"]

    subgraph CoreProto["统一协议与七平台并发聚合层"]
        Reg["LivePlatformRegistry"]
        Bili["BilibiliExtractor\nWBI + w_webid + Brotli WS"]
        Huya["HuyaExtractor\n纯 Kotlin Tars/TUP3 WUP 重签"]
        Douyu["DouyuExtractor\n零 JS 白盒 MD5 链 + Raw-TCP STT"]
        Douyin["DouyinExtractor\n零 JS ABogusV2 + 40行签名 Protobuf WS"]
        Kuaishou["KuaishouExtractor\n防频控 SSR + AES/HTTP 双引擎弹幕"]
        Twitch["TwitchExtractor\n免登录 GQL + usher/v2 多编码 HLS + IRCv3"]
        Kick["KickExtractor\nAWS IVS 无损原画 + 动态协商 Pusher WS"]
    end

    subgraph Engine["多媒体与持久化子系统"]
        Exo["Media3 ExoPlayer\nHWC SurfaceView + 285s FLV 关键帧拼接"]
        Stage["120Hz DanmakuStage\n4MB 预烘焙精灵 + 零 CPU 空闲挂起"]
        Rec["LiveStreamRecorder\n单连接零阻塞复用 + 停止无感桥接落盘"]
        Store["DataStore + SAF JSON 备份\n独立 :login 进程隔离 + GitHub 自更新"]
    end

    UI <--> Bridge
    Bridge --> Reg
    Reg --> Bili & Huya & Douyu & Douyin & Kuaishou & Twitch & Kick
    Bridge --> Exo & Stage & Rec & Store
```

### 2026 七大平台协议能力矩阵

| 平台 | 直播流签名与防断流机制 | CDN 选路策略 | 弹幕接收协议 | 账号模式 |
| :--- | :--- | :--- | :--- | :--- |
| **哔哩哔哩** | `finger/spi` `buvid3/4` 自举 + 动态 64 位混淆表 WBI 签名 + `w_webid` JWT `buvid` 对齐（零 `-352` 风控，按 `deliveredQn` 解锁 4K/原画PRO） | Tier-1 `d1--cn-gotcha*` / `cn-gotcha*` 置顶，P2P `mcdn`/`.szbdyd.com`/裸 IP 降权垫底 | `wss://<host>/sub` 16B 大端 Brotli/Zlib 解包 | 扫码 / `:login` WebView / Cookie |
| **虎牙直播** | 纯 Kotlin TUP3 WUP RPC (`liveui.getCdnTokenInfoEx`, `24h wsTime`) + 匿名 WUP 回退；剥离 `-imgplus` 解锁 20M–30M 原画 | 强制升级 `https://`，按 `iWebPriorityRate` 与骨干 CDN 优选，剔除 `HY/HYZJ` 限速节点 | `wss://cdnws.api.huya.com` 64 位 `lChannelId` Tars 解码 | UDB 扫码 / `:login` WebView / Cookie |
| **斗鱼直播** | 零 JS `getEncryption` 白盒密钥迭代 MD5 链（`<= 10,000` 轮）+ H5 Cookie 白名单净化 + 匿名 **285s 后台预连 & FLV 关键帧无缝拼接** | 默认优选骨干云 CDN，自动重签驱逐 `scdn*` P2P 节点；`*.edgesrv.com` 双栈兼容 RSA TLS | `danmuproxy.douyu.com:8601..8603` 原生 TCP 小端 STT 帧 | 扫码 / `:login` WebView / Cookie |
| **抖音直播** | 零 JS 国密 SM3 + 降序乘法 RC4 **`ABogusV2` (`dhzx`)** + `ttwid` 自举；`web/enter` 主通道 + **零 Cookie H5 `reflow/info` 穿透登录墙** | AVC 优选主/备 HTTP-FLV 低延迟直连 + HLS 备线；HEVC 自动路由 HLS `.m3u8` | `wss://webcast5-ws-web-*.douyin.com` **40 行纯算法 `signature`** + `PushFrame` GZIP Protobuf | `login.douyin.com` 扫码 / `:login` WebView / Cookie |
| **快手直播** | 公开目录零 Cookie 免损耗 + 单次访问 30 分钟访客 `did` 复用 + 1.2s SSR 节流；平衡括号 `__INITIAL_STATE__` 解析 | 最高 8Mbps H.264 多 CDN FLV + 修复 `sidc` 尾参的网宿 HLS 备线 | 已登录 WebSocket Protobuf（含 `AES-128-CBC`）+ 访客移动增量 Feed | `id.kuaishou.com` 扫码 / `:login` WebView / Cookie |
| **Twitch** | 双公开 `Client-Id` Raw GraphQL 容错 + `popout` 免前贴片播放令牌 + `usher/v2` `av1,h265,h264` 多编码不封顶原画 | 同分辨率帧率下优选 `HEVC > AVC > AV1` 硬解低发热档位，原生支持 `audio_only` 独立音频流 | `wss://irc-ws.chat.twitch.tv` 匿名 `justinfan` IRCv3 标签彩色实时弹幕 | 100% 免登录直享最高原画 |
| **Kick** | 双通道目录发现 + `search.kick.com` 聚合搜索 + `/api/v2/channels` AWS IVS `chunked` 无损 Source 原画 | 3s 房间快照单飞复用，同分辨率帧率优选 `HEVC > AVC > AV1` 硬解档位与独立音频流 | 2026 `realtime/connection` 动态协商 Pusher WebSocket 彩色弹幕（支持 `4001` 密钥轮换自愈） | 100% 免登录直享无损原画 |

---

## 本地构建与开发指南

### 1. 环境准备

- **JDK**：Java 21（推荐 Eclipse Temurin 或 OpenJDK 21）
- **Android SDK**：
  - `platforms;android-37.2`（Android 17 / API 37 minor 2）
  - `build-tools;37.0.0`
  - `platform-tools`
- **构建工具**：仓库自带 Gradle Wrapper（`./gradlew`，基于 AGP `9.5.3` 与 Kotlin `2.5.0`），无需手动全局安装 Gradle。

可通过 `sdkmanager` 一键安装所需 SDK 组件：

```bash
sdkmanager --install "platform-tools" "platforms;android-37.2" "build-tools;37.0.0"
```

### 2. 运行单元测试与协议验证

```bash
./scripts/local-ci.sh test
./scripts/local-ci.sh test --tv
```

实网测试需要能够连接哔哩哔哩、虎牙、斗鱼、抖音及快手。默认使用本地模拟请求验证日志提交，不向外部服务发送诊断日志。

### 3. 编译与校验 Release APK

```bash
# 只构建和校验安装包
./scripts/local-ci.sh build

# 运行测试、构建和校验安装包
./scripts/local-ci.sh ci

# 电视和投影仪使用独立的版本、包名和桌面入口
./scripts/local-ci.sh build --tv
./scripts/local-ci.sh ci --tv
```

若需使用自有正式密钥签名 Release 包，可在项目根目录创建 `keystore.properties`（已被 `.gitignore` 忽略，切勿提交密钥）或通过环境变量注入：

```properties
storeFile=/path/to/your-release-key.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

未配置签名文件时，本地测试构建可使用 Debug 签名验证 R8。指定签名文件时建议使用绝对路径，脚本会拒绝不存在或有歧义的路径。公开发布前请确认使用与已发布版本相同的正式证书。

### 4. 安装与 Deep-Link 命令行直达调试

```bash
# 手机与电视按设备选装
adb install -r app/build/outputs/apk/phone/release/app-phone-release.apk
adb install -r app/build/outputs/apk/tv/release/app-tv-release.apk

# 通过 Intent 参数直达直播间，支持 bilibili / huya / douyu / douyin / kuaishou / twitch / kick
adb shell am start -n io.github.kasuganobot.stream/.MainActivity \
  --es platform bilibili --es room_id 6

adb shell am start -n io.github.kasuganobot.stream/.MainActivity \
  --es platform douyin --es room_id 954422906607

adb shell am start -n io.github.kasuganobot.stream/.MainActivity \
  --es platform kuaishou --es room_id jiutianhu
```

---

## 发版流程与应用内自更新指南

### 1. 本机 CI、编译与发版

发布机需要 Apple Silicon、macOS 14 或更高版本、Swift 6 工具链、Android SDK、JDK 21、Python 3.9 或更高版本，以及已登录的 GitHub CLI。只开发 Android 时仍可单独运行原有命令。

| 命令 | 作用 |
| --- | --- |
| `./scripts/local-ci.sh ci` | 手机，含实网探测、单元测试、Lint、R8、APK 签名和 16 KiB 对齐验证 |
| `./scripts/local-ci.sh ci --tv` | 电视与投影仪，额外检查 API 23 / 33、桌面入口、架构、V1 和 V2 签名及资源 |
| `./scripts/local-ci.sh ci --macos` | Swift 离线测试、单一 arm64 构建、签名、压缩后重新解包并启动自检 |
| `./scripts/local-ci.sh test --suite` | 离线检查三端发版逻辑 |
| `./scripts/local-ci.sh ci --all v1.5.0` | 执行全部检查，验证 Kotlin 与 Swift 备份互通，产物保存到 `dist/` |

每次发布同步修改 `app/build.gradle.kts` 的手机和电视版本名、版本码及 `CHANGELOG.md`，Mac 自动使用同一版本。将开发分支合入本机 `main`，确认远端主干包含在本次提交内，配置 Android 正式签名并按[Mac 构建说明](docs/MACOS.md)选择签名身份。

```bash
# 完整 CI 后推送 main 和注释标签。上传三个安装包和三个同名 .sha256 并回读，默认保留草稿。
./scripts/local-ci.sh release v1.5.0

# 核对回显的草稿 ID，确认发布期间只有当前写入方后，再公开同一份草稿。
./scripts/local-ci.sh release v1.5.0 --skip-tests --resume-draft 123456 --publish --confirm-exclusive-writer
```

第一步也可以在已经通过完整三端 CI 的同一干净提交上加 `--skip-tests`。这个参数要求本地已有匹配提交、版本及所有文件摘要的 CI 记录。示例中的 `123456` 应替换为实际 ID。若上传中断，先核对仓库、标签和草稿，再使用 `--resume-draft` 只补缺失资产。发现意外资产、同名替换或摘要变化时会停止。公开后再次回读，并核对标签和最新发行页。

合流后按[分支管理规范](docs/BRANCH_MANAGEMENT.md)清理本次已合并分支。

### 2. 手机应用内自更新配置（支持 Public 公开仓与 Private 私有仓）

电视版通过同签名的电视 APK 覆盖升级。自 1.5.0 起三端共用稳定版标签。手机更新器选择通用 APK，Mac 更新器只接受当前标签对应的 arm64 ZIP。详见[电视发行与验证](docs/ANDROID_TV.md)。

打开应用进入 **「我的 -> 应用更新 / GitHub 仓库设置」**：

- **场景 A：Public 公开仓库（默认零配置）**
  - 默认指向 `BuildConfig.GITHUB_OWNER` (`Kasugano-bot`) 与 `BuildConfig.GITHUB_REPO` (`stream`)；若你是 Fork 自建公开仓库，只需修改 `Owner` 与 `Repo` 名称，**Token 留空**即可直接检测并高速下载最新 Release APK。
- **场景 B：Private 私有仓库自用分发**
  1. 前往 GitHub `Settings -> Developer settings -> Personal access tokens -> Fine-grained tokens` 创建令牌。
  2. **Repository access** 仅勾选你的私有仓库，**Repository permissions** 仅授予 **`Contents: Read-only`** 最小只读权限。
  3. 在应用更新设置中填入 `Owner`、`Repo` 以及该只读 `GitHub Token`。
  4. 点击「检查更新」，`GithubReleaseUpdater` 将通过带 `Bearer` 鉴权的 GitHub API 获取版本信息与 `apiAssetUrl` 二进制资产流，在跨域名 302 跳转至云存储时自动安全剥离鉴权头，校验 APK 魔数（`0x50 0x4B 0x03 0x04`）无误后一键调起系统安装器完成升级。

---

## 项目目录结构

```text
.
├── macos/                           # Swift 客户端、测试与性能对照
├── scripts/
│   └── local-ci.sh                  # 本机全量 CI 实网测试、Release 签名编译与 GitHub 发版脚本
├── app/
│   ├── build.gradle.kts             # API 37.2 / Kotlin 2.5 / R8 / 16KB Page Size 构建配置
│   ├── proguard-rules.pro           # R8 / ProGuard 序列化与网络混淆保留规则
│   └── src/
│       ├── main/java/io/github/kasuganobot/stream/
│       │   ├── core/                # 统一模型、解析契约、RFC 8216 HLS 解析、共享 JSON/文本基座、零依赖 Protobuf 与智能 TLS 客户端
│       │   ├── platform/
│       │   │   ├── bilibili/        # B 站 WBI / w_webid 签名器、骨干选路、扫码、Brotli 弹幕
│       │   │   ├── huya/            # 虎牙零依赖 JCE/Tars 引擎、HTTPS WUP 防断流重签、UDB 扫码、双指令弹幕
│       │   │   ├── douyu/           # 斗鱼零 JS 白盒密钥 MD5 链、Cookie 净化、扫码、原生 TCP STT 弹幕
│       │   │   ├── douyin/          # 抖音零 JS SM3 ABogusV2、H5 reflow 双通道、40 行签名 Protobuf 弹幕与官方扫码
│       │   │   ├── kuaishou/        # 快手平衡括号 SSR、防频控访客会话、AES/HTTP 双引擎弹幕、长轮询扫码
│       │   │   ├── twitch/          # Twitch 免登录双 Client-Id GraphQL、usher/v2 多编码 HLS 原画与 IRCv3 弹幕
│       │   │   └── kick/            # Kick 双通道发现、AWS IVS chunked 无损原画与动态协商 Pusher 弹幕
│       │   ├── player/              # Media3 精简渲染控制器、软硬解选择器、285s 无缝续期数据源与 FLV 拼接器
│       │   ├── danmaku/             # 120Hz 4MB 精灵缓存弹幕舞台、防碰撞对象池轨道分配与空闲零 CPU 挂起
│       │   ├── recorder/            # 单流零阻塞复用 HTTP-FLV 拼接与 HLS (MPEG-TS / fMP4 / LL-HLS) 崩溃安全录像器
│       │   ├── data/                # DataStore 串行事务持久化与 Android SAF JSON 备份恢复管理器
│       │   ├── updater/             # SemVer 版本比较器与公私仓通用 GitHub Releases 应用内更新器
│       │   ├── ui/                  # 共用状态接口、二维码生成和图片请求
│       │   ├── di/                  # RealStreamUiBridge、PlatformSessionCoordinator 与 UiFeedCacheCoordinator
│       │   └── PureStreamApp.kt     # Application 多进程隔离守卫与 Coil 3 紧凑缓存初始化
│       ├── phone/                   # 手机界面、画中画、WebView 登录和离线 IP 属地库
│       ├── tv/                      # 大屏入口、遥控器导航、播放器与节点查询
│       ├── testPhone/               # 手机端 UI、路由、画中画和交互测试
│       ├── testTv/                  # 遥控器按键、焦点、节点查询与分页测试
│       └── test/                    # 共享 JUnit 单元测试与七大平台协议验证套件
├── docs/
│   ├── ANDROID_TV.md                # 电视与投影仪安装、遥控器使用和构建验证
│   ├── ARCHITECTURE.md              # 架构设计与 2026 协议工程深度白皮书
│   └── BRANCH_MANAGEMENT.md         # Git 主干唯一常驻、合流即删与 Swarm 工作流规范
├── AGENTS.md                        # 项目智能体工程索引、Swarm 包所有权边界与工程红线
├── CHANGELOG.md                     # Keep-a-Changelog 版本演进历史
├── LICENSE                          # MIT 开源许可证
└── README.md                        # 项目主文档
```

---

## 免责声明 (Legal & Educational Disclaimer)

1. **仅供技术研究与学习交流**：本项目（PureStream / `流光直播`）仅作为 Android 17 现代客户端架构、Jetpack Compose Material 3 Expressive 界面设计、Media3 音视频解码管线及网络二进制协议学习的开源教学示例，**严禁用于任何商业用途或非法牟利**。
2. **数据与版权归属**：应用本身不存储、不托管、不转播任何音视频流媒体或弹幕内容；所有直播画面、封面图像、主播信息与弹幕数据的著作权及商标权均归对应原平台（哔哩哔哩、虎牙直播、斗鱼直播、抖音直播、快手直播、Twitch、Kick）及内容创作者所有。
3. **合规使用责任**：直播录像功能仅限个人在获得合法授权或合理使用（Fair Use）范围内用于个人离线时移观看，请勿在未经权利人许可的情况下二次分发、盗播或上传录制内容。使用者因违反所在地区法律法规或原平台服务条款所产生的一切后果由使用者自行承担，项目作者与贡献者不承担任何连带责任。

---

## 开源许可

本项目基于 [MIT License](LICENSE) 开源发布。

手机版和 Mac 版的 IP 属地索引由 [ip2region 的 IPv4 和 IPv6 数据](https://github.com/lionsoul2014/ip2region/tree/6a53f6acfca7c3a5bdaa953cd1745fc7dc6b920f/data) 转换而来，随包保留[原作者与 MIT 许可声明](app/src/phone/assets/ip2region-LICENSE.txt)。离线索引的生成方式见[播放实测与反馈](docs/PLAYBACK_DIAGNOSTICS.md)。

电视版不打包离线索引。手动查询节点属地时使用 [IP9 免费 IP 查询接口](https://www.ip9.com.cn/)，仅提交当前媒体节点的公网 IP。接口服务方也能看到请求的出口 IP。
