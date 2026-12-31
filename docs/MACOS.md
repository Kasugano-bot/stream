# 流光直播 · Mac 使用与开发指南

支持 Apple Silicon Mac 和 macOS 14 或更高版本。下载[最新发行版](https://github.com/Kasugano-bot/stream/releases/latest)中以 `-macos-arm64.zip` 结尾的文件和对应的 `.sha256`。例如在同时存放这两个文件的目录中运行

```sh
shasum -a 256 -c PureStream-v1.5.0-macos-arm64.zip.sha256
```

摘要相符后解压，将 `PureStream.app` 拖到「应用程序」。v1.5.0 使用本地 ad hoc 签名，未经过 Apple Developer ID 签名或公证。macOS 可能阻止从网络下载的应用首次启动。文件校验用于核对下载内容，不能代替开发者身份验证。受管理的设备请遵循组织的安装要求。也可以在自己的 Mac 上[从源码构建](#从源码构建)。

## 从手机迁移

在手机的「我的」中导出 JSON，传到 Mac，在 Mac 的「我的 → 恢复备份」选择文件。预览后选择「合并」或「覆盖」。合并保留 Mac 的偏好，再按房间别名、分组和规则去重。覆盖会替换备份中列明的数据，空列表也会生效。反向迁移时在 Mac 选择「导出备份」。登录凭据、直播录像、运行日志和更新用的只读令牌不随备份迁移。

四个入口的顺序与手机相同。宽窗口用侧栏，小于 680 点时切到底栏。窗口宽度达到 850 点后聊天放到视频右侧，较窄时放在下方。切页或退房时会记住房间列表的滚动位置。右键直播卡片可以关注、置顶和分组，右键一条聊天消息可以复制或按昵称、关键词屏蔽。触控板捏合可放大视频至 4 倍，放大后可拖动。

| 入口 | 使用方法 |
| --- | --- |
| 发现 | 「精选」交错显示七个平台的直播间。点击平台名查看单站，搜索栏支持主播、房间号、平台链接和分享文字。直接输入 `bilibili:6` 或 `huya:798` 也能进入房间 |
| 关注 | 可切换卡片与紧凑列表，按直播状态筛选，管理多分组、未分组和置顶。处于前台时按设置刷新 |
| 分区 | 选择平台，再选分类，搜索分类名称或收藏常看分区 |
| 我的 | 观看历史、直播录像、平台账号、主题、解码及画质、弹幕过滤、备份、日志和更新 |

支持 `purestream://room/bilibili/6` 形式的直播间链接。在 Mac 的「我的 → 平台账号」进入各平台官方页面，按平台提示登录或扫码。五个国内平台各用独立的网站数据存储，退出登录会清理对应数据。Twitch 和 Kick 走公开频道。平台可能限制访客的搜索、画质、地区、聊天或播放。抖音、快手未提供全站结果时，应用会标出分区或热门匹配的范围，可手动打开官方搜索。未收到弹幕时可从聊天栏进入平台登录或官方直播间。

## 键盘与播放

选择「帮助 → 键盘快捷键」可随时查看。单键操作在直播间内生效。输入文字或打开设置面板时会让出这些按键。

| 按键 | 操作 |
| --- | --- |
| ⌘1 / ⌘2 / ⌘3 / ⌘4 | 发现、关注、分区、我的 |
| ⌘K / ⌘L | 打开搜索和直达输入框 |
| ⌘R | 刷新当前页或重新连接直播 |
| ⌘D / ⌘I | 关注或取消关注、查看播放详情 |
| ⌘, / ⌘/ | 打开设置、快捷键帮助 |
| 空格 / M / ↑ ↓ | 停止或回到直播进度、静音、每次调节 5% 应用音量 |
| F / P / A | 全屏、系统画中画、只听声音 |
| D / C | 显示或隐藏弹幕、聊天栏 |
| R | 开始录像或停止并保存 |
| + / − / 0 | 放大、缩小、复原 |
| L / Esc | 锁定或解锁、逐层返回 |
| ⌃⌘F / ⌘M / ⌘W | 系统全屏、最小化、关闭窗口 |
| 系统媒体键 | 播放、暂停、停止。媒体键由 macOS 分配给当前媒体应用 |

按 P 或点击画中画的返回按钮，可回到主窗口继续播放。关闭系统小窗会退出直播间，正在录制的文件会保存。打开直播间的齿轮可设置定时停止、画面比例和解码方式。点击网速查看传输、编解码、缓冲和丢帧等数据。部分长连接只在结束时报告真实对端，此时详情会把系统解析的地址单独标为 DNS 参考。属地在本机查表。展开完整播放地址时请注意其中可能含临时授权参数。

- **后台与只听**。窗口被遮挡后，在允许后台播放且音轨可用时，等待 5 秒再停送视频。支持独立音频的线路可以只接收声音。复用音视频合流时仍会下载视频字节。关闭弹幕、聊天或退房会停止相应工作。
- **录像**。录制从可解码的关键帧或完整分片开始，图标开始计时代表已写入。录制时不能手动切换线路和画质。暂停观看不会停止录像。退房或退出应用会收尾。FLV 直接封装为 MP4，HLS 按来源保存为 TS 或分段 MP4，遇到加密内容、字节范围或编码不兼容时会提示。请仅录制已获许可的内容。
- **回放**。在「我的 → 直播录像」打开、定位或管理文件。原声、人声增强、左声道和右声道仅改变回放效果。录像位于 `~/Movies/PureStream/`，资料库与滚动日志位于 `~/Library/Application Support/PureStream/`。
- **更新**。Mac 只匹配与稳定标签完全一致的 Apple Silicon ZIP，下载后比对 GitHub 返回的 SHA-256。可配置私有仓库，令牌只在当前进程使用。更新后数据目录不变。

## 为什么选 Swift

应用界面、业务和媒体管线都在本机 Swift 进程中运行，构建使用 Swift 6 语言模式。SwiftUI 负责页面，AppKit 负责窗口、键盘与聊天的增量排版，Core Animation 只在弹幕移动时驱动动画。FLV 的 AVC、HEVC 和 AAC 保持压缩状态送入系统渲染器，软件兼容模式使用 VideoToolbox。HLS 由 AVPlayer 处理，回环地址上的临时转发器只服务当前直播的播放清单和分片。播放与录制复用同一份数据，不启动常驻后台服务。应用包不包含 JVM、浏览器内核、FFmpeg 或第三方播放器。

以下结果来自一台 Apple Silicon M6 Mac mini，macOS 27.3。数字用于该应用的选型，不能推广到所有语言、设备或直播源。

| 聊天列表实现 | 平均单核 CPU | 每批 CPU 时间 p95 | 峰值 RSS |
| --- | ---: | ---: | ---: |
| AppKit 增量文本 | 3.87% | 12.47 ms | 46.7 MiB |
| SwiftUI 懒加载列表 | 6.45% | 17.21 ms | 47.2 MiB |

两个实现均在独立进程的 292 × 610 点视图中每 160 ms 插入 6 条、保留 200 条。每种运行三轮，表中取中位数。聊天高频区选用 AppKit，其他界面保留 SwiftUI 的自适应布局。

| FLV 标签扫描微基准 | 每个标签耗时 | 测试可执行文件 |
| --- | ---: | ---: |
| Swift | 4.564 ns | 53,664 B |
| C++ | 4.115 ns | 34,544 B |
| Rust | 4.511 ns | 300,848 B |

三个程序使用相同的 8,964,163 字节输入和校验输出，每次遍历 4,096 个标签，循环 4,096 次，表中取 9 次中位数。这个循环里 C++ 最快，优势约为每个标签 0.45 ns，远小于解码、排版和网络开销。测试程序大小也不能直接推算整包大小。因而客户端保留 Swift，集中优化高频界面、压缩帧提交、分片复用与有界缓存。

在优化构建的 1140 × 744 点窗口中，单次 1080p AVC 实播采样 147.7 秒，平均单核 CPU 占用约 7.9%，物理内存占用中位数 86.2 MiB。145 次采样均为播放状态，系统报告丢帧数和线路恢复次数均为 0。此轮窗口被遮挡并进入后台听播后约为 2.35% 单核 CPU。测试进程静音，使用测试资料库。CPU 统计不包含 WindowServer 和独立系统媒体进程，内存取进程的 `phys_footprint`，与上表的峰值 RSS 口径不同。

发现页的封面在后台队列缩放。快速切换房间时可复用已解码缩略图。进入直播 12 秒后释放这些缩略图，只保留一小批压缩图像，缓存成本限额为 3 MiB。一次回测中，20 张已加载封面在进房 4 秒时均可复用，15 秒时解码缓存归零。返回列表后约 79 ms 检测到至少 8 张封面就绪，2 秒后共有 12 张。收到内存压力通知时同时清理压缩图像和解码缓存。

另用 1920 × 1080、60 fps、带 B 帧的 AVC 与 48 kHz 立体声 AAC 合成流单独测量播放与录制管线。连续采样 180 秒，系统共报告 10,940 帧、0 丢帧，平均单核 CPU 5.93%，测试进程物理内存中位数 18.7 MiB。录制从播放后的首个可用关键帧起算，文件实测视频 179.75 秒、音频 179.73 秒，两轨均能完整解码，解码时间戳单调递增。此项使用本机回环网络及小窗口，不含发现页、聊天、弹幕或远端网络开销。

另用 HEVC 合成流（60 fps、48 kHz 立体声静音 AAC）各取 66 次采样。1440p、2160p 每组均报告 3,980 帧、0 丢帧。录像解码得到 3,809、3,801 个视频包，两轨解码时间戳均单调递增。视频由系统解码并缩放到测试窗口，未测量外接 4K 显示器的扫描输出。

续录回归使用同一段合成素材，每段都从零开始，依次拼接 24 段。含 B 帧的 AVC 与 HEVC 样本均检查了相邻段的解码时间、首帧和上一段末帧的显示顺序。另用 FFmpeg 完整解码，得到 9,070 帧和 8,993 帧，音视频包的解码时间均严格递增。按 AVFoundation 的轨道结束时间计算，两组音视频差值约为 87 ms 和 39 ms。真实平台发生中断时仍可能丢失断连期间的内容。

离线属地数据由手机端的同一份 IPv4、IPv6 索引构建。打包时每四块合为一页，使用系统 Compression 框架的 LZMA 编码，逐块解压核对 448 个原始数据块。资源由 3,095,719 字节缩到 2,506,596 字节。打开详情查询时按需映射文件，每页最大 128 KiB，不在启动时整库解压。

## 从源码构建

在 Apple Silicon Mac 上安装带 Swift 6 工具链的命令行工具。只编译 Mac 客户端无需 Android SDK。构建脚本会读取 `app/build.gradle.kts` 的版本号，将手机端的离线 IP 索引及其许可证打入包中。

```bash
./scripts/local-ci.sh lint --macos
./scripts/local-ci.sh test --macos
./scripts/local-ci.sh build --macos
./scripts/local-ci.sh ci --macos
```

产物为 `macos/.build/PureStream.app` 和 `dist/PureStream-vX.Y.Z-macos-arm64.zip`。脚本默认本地签名。正式 Developer ID 分发时可设置 `PURESTREAM_MAC_IDENTITY` 和预先配置好的 `PURESTREAM_NOTARY_PROFILE`，此时启用强化运行时、提交公证并验证附加票据。详见 [Apple 的 macOS 软件公证说明](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution/)。三端合并发布见[仓库发版流程](../README.md#发版流程与应用内自更新指南)。

### 复现实测

下面的实网、窗口和性能检查按需运行。先在测试机确认系统已静音，所有播放测试也会在播放器内静音。实网房间随时可能下播。替换示例房间号和合成素材路径即可。

```bash
./scripts/local-ci.sh test --macos catalog
macos/.build/Tests navigation
macos/.build/Tests ui layouts
macos/.build/Tests browse
macos/.build/Tests ui player huya:798 pip
macos/.build/Tests ui player twitch:stylishnoob4 pip-controls
macos/.build/Tests resources artwork huya:798
macos/.build/Tests resources cycles huya:798 twitch:stylishnoob4 10
macos/.build/Tests media /path/to/fixture.flv
macos/.build/Tests splice /path/to/continuous60.flv 24
macos/.build/Tests hls /path/to/test.m3u8 record 6
./scripts/local-ci.sh profile --macos huya:798 145
./scripts/local-ci.sh profile --macos --fixture /path/to/continuous60.flv --seconds 180 --flags record
PURESTREAM_TEST_VISIBLE=1 python3 macos/Tests/stream_fixture.py /path/to/continuous60.flv --seconds 25 --interrupt 9 --backup-delay 1.2
./scripts/local-ci.sh profile --macos --fixture /path/to/hevc60.flv --loop --seconds 1920 --flags record continuous
./scripts/local-ci.sh compare-ui --macos
./scripts/local-ci.sh compare --macos
```

测试进程默认将视频窗口置后。比较可见窗口的帧数时，给续录测试设置 `PURESTREAM_TEST_VISIBLE=1`，或给合成流性能测试的 `--flags` 添加 `visible`，同时避免其他窗口遮挡测试窗口。`--loop` 需要测试机上的 FFmpeg 循环封装合成素材。一场 32 分钟约 19 Mbit/s 的录像需预留 5 GB 空间。语言对照还需安装 Rust 编译器。对照程序和测试素材不随应用分发。
