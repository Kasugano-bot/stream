# 更新日志 (Changelog)

本项目所有重要版本变更均记录于此文档。

日志格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 规范，版本号遵循 [语义化版本 2.0.0 (Semantic Versioning)](https://semver.org/lang/zh-CN/)。

---

## [1.5.0] - 2026-12-31 — 新增 Apple Silicon Mac 版，手机与电视同步发行

### 下载安装

| 设备 | 选择文件 | 升级说明 |
| --- | --- | --- |
| Apple Silicon Mac，macOS 14 及以上 | `PureStream-v1.5.0-macos-arm64.zip` | 解压后将 PureStream.app 拖入「应用程序」。仅含 arm64 |
| Android 9 及以上手机、平板 | `PureStream-v1.5.0-universal-release.apk` | 覆盖安装原手机版，可从 1.4.11 升级 |
| Android 6 及以上电视、机顶盒、投影仪 | `PureStream-v1.5.0-tv-release.apk` | 覆盖安装原电视版，可从 1.5.0-tv.2 升级，保留 32 位 ARM 支持 |

三个文件均附同名 SHA-256。Mac 版使用本地 ad hoc 签名，未进行 Apple Developer ID 签名和公证。macOS 可能阻止首次打开。安装与从源码构建方法见 [Mac 使用指南](https://github.com/Kasugano-bot/stream/blob/v1.5.0/docs/MACOS.md)。

### Mac 版

- 原生 Swift 应用保留手机的「发现、关注、分区、我的」顺序。宽窗用侧栏，窄窗用底栏。支持七平台直播间、搜索与链接直达、跨平台关注分组、分区收藏、历史、主题和弹幕屏蔽。
- 支持画质与线路切换、系统画中画、全屏、只听、后台播放、定时停止、触控板缩放、直播录像和人声或左右声道回放。播放和录像共用下载数据，保留源视频编码。
- 按 ⌘K 搜索、空格停止或恢复、F 全屏、P 画中画、D 弹幕、C 聊天、A 只听、R 录像、⌘/ 查看快捷键。
- 在手机的「我的」中导出 JSON，传到 Mac 后从「我的 → 恢复备份」合并或覆盖。登录凭据和录像文件不随备份迁移。
- 不同平台、房间和账号的画质及弹幕可用性不同。抖音、快手的访客搜索可能仅能匹配热门房间或分区，结果页会标出范围并提供官方搜索入口。部分抖音直播间的访客弹幕可能为空。

### Android 与发布

- 手机和电视继续使用原有包名与正式签名，版本码统一为 153。电视保留遥控器导航、1080p 性能档和兼容输出。详见[电视使用指南](https://github.com/Kasugano-bot/stream/blob/v1.5.0/docs/ANDROID_TV.md)。
- 三端共用一个稳定版标签。手机更新器只选手机通用 APK，Mac 更新器只选 Apple Silicon ZIP。电视通过同签名电视 APK 覆盖升级。
- 本机 CI 同时检查两个 Android 版本、Swift 应用、跨端备份与安装包。发布前后按资产 ID 下载核对全部安装包和校验文件。

---

## [1.5.0-tv.2] - 2026-12-29 — 电视与投影仪 1080p 性能档

### 新增

- 在「设置 → 默认画质」加入「性能 · 1080p」，优先选择全高清直播，保留原有设置和新安装时的「均衡」默认值。遥控器可在播放中手动切换清晰度。
- 按实际尺寸、明确的分辨率标签和可用档位选流。同档优先选择 AVC 和常规帧率。支持读取抖音和快手提供的逐档视频信息。

### 播放兼容性

- 处理平台返回更高画质、原档位下架和地址续期的情况。播放器发现视频实际超过全高清时，最多尝试一次自动降档。若无合适档位，可重试或手动选择。
- 性能档检测到软件解码连续严重丢帧时会尝试一次更低画质。在「清晰度」重新确认当前档可锁定本次选择，不会重新连接。
- 延续 Android 6.0 至 13 目标范围、四种 CPU 架构和单一电视安装包。手机版的画质选项及版本号保持不变。

## [1.5.0-tv.1] - 2026-12-29 — 电视与投影仪预览版

### 新增

- 独立的「流光直播 TV」安装包，最低支持 Android 6.0，目标系统为 Android 13，适用于电视、机顶盒和投影仪，同时支持电视桌面和普通应用列表。可与手机版共存。
- 大屏首页提供七平台发现、分区、关注、历史、搜索和设置。方向键、确定和返回可完成主要操作，数字键可输入房号。全屏播放支持换台、选画质和线路、切换画面和解码方式、开关弹幕、关注及定时停止。
- 新增「节点」面板，可查看实际连接 IP，在确认后通过国内 IP9 接口查询属地和运营商。
- 支持平台扫码登录、退出帐号及预览后合并手机备份。使用方法见仓库中的 `docs/ANDROID_TV.md`。

### 性能与兼容性

- 同一 APK 支持 32 位 ARMv7、ARM64、x86 和 x86_64。根据设备实际提供的解码器播放，遇到不支持的格式时尝试平台提供的 AVC 后备线路，断线重连和卡顿恢复时保留兼容选择。
- 电视默认均衡画质、硬解优先，关闭弹幕、后台播放和高刷请求。选档兼顾码率和可用的尺寸、帧率与编码信息，手动选择仍保留原画。低内存设备限制弹幕缓存和同屏条数。
- 默认使用系统视频输出。在设置或直播间「画面」中可切换兼容显示，处理部分设备有声音但无画面的问题，保留原有解码方式。未开启窗口硬件加速的设备会自动保留系统输出，并使用可在软件画布绘制的封面。
- 每屏加载 6 或 8 张封面，限制解码并发和内存缓存。画中画资源、手机界面和离线 IP 属地库仅随手机包分发。电视端无需通知或安装其他应用的权限。
- 首页和弹窗分别按可用窗口尺寸缩放，适配高密度小屏投影仪。扫码、备份确认和清空历史弹窗支持方向键操作，屏幕键盘删除时保留完整字符。
- 本机脚本新增 `--tv`，独立校验电视包名、启动入口、横幅、触屏依赖、系统版本、架构、离线索引、V1 / V2 / V3 签名和页对齐。手机更新器跳过电视标签与安装包。

---

## [1.4.11] - 2026-12-29 — 精简关注页、改善切回直播和断网续播

### 关注和界面

- 关注页可切换封面网格和头像列表，先显示主播名。去掉重复的关注标记和人数统计。主播状态相同时，页头只显示一次状态，自动收起筛选栏。
- 点页头切换分组，右上角「⋯」可管理分组和刷新状态。下拉仍可刷新，长按主播可置顶、分组、复制链接或取消关注。
- 修复编辑分组时刷新主播房间号可能丢失分组的问题。勾选一个分组不再改动其他分组。
- 精简发现、搜索、分区、我的和播放菜单。合并重复入口，保留错误重试、删除确认和日志上传范围提示。

### 播放与录制

- 开启后台播放时，亮屏切到其他应用后保留视频解码 12 秒，减少短暂离开后重新拉流的等待。锁屏仍按 5 秒处理。画中画可见、正在录制或手动听播时保持原有行为。
- FLV 重新连接时优先尝试同一播放源最近成功的有效线路。连续遇到非法 TLS 主机名时暂时降低该入口的自动选择优先级。保留手动选择和备用线路，换网后重新判断。
- 修复 FLV 断流重连后，部分直播把缺失的几秒也计入播放时间、引起音画跳变的问题。录像仍保留缺段提示。
- 长时间观看中接连卡顿时，播放器可提前更新旧的备用地址。原流恢复后取消切换，录制或续接时跳过提前换线。手动换线和录制续接按实际使用的线路检查有效期。
- 修复切到后台后系统拒绝启动播放服务时可能出现的异常。未录制时暂停并释放空闲播放器，回到前台按原播放意愿恢复。
- 修复后台断网时，播放服务在续流完成前被提前停止的问题。联网后优先等系统验证通过再续播，验证迟迟没有返回时也会尝试恢复。主动暂停和退房会取消等待。

### 热门和搜索

- 全平台热门和搜索先显示已返回的结果，再补齐其余平台。进房时停止未完成的搜索，返回时保留关键词和筛选。
- Twitch 连续连接失败后逐步延长自动查询间隔。切换网络或手动进房时可立即重试。封面图片使用独立请求队列和超时，减少慢图长时间占用连接。

### 诊断和隐私

- 在线分享默认只上传播放摘要。需要发送最近日志时可单次开启，导出文件仍保留完整诊断记录。分享链接、用户标识和旧版录像文件名增加遮盖，四段式浏览器版本不再显示为 IP。
- 摘要按版本汇总播放时长和未收尾场次，补入较新的采样，列出最近一次至少 2 秒且有结束记录的等待。补充画面恢复耗时、音频输出错误类别、后台服务状态和退出线索。未收尾次数不等于崩溃次数。

## [1.4.10] - 2026-12-28 — 后台听播、弹幕流畅度和录像稳定性

### 播放与功耗

- 开启后台播放后，有声音和画面的直播在后台连续播放 5 秒，会暂时停用视频解码。回到前台或进入可见小窗时自动恢复画面。正在录像、没有可用音轨或手动开启「只听声音」时，保持原有设置。原线路仍可能传输视频数据。
- 开启卡顿自动恢复后，前台 FLV 在取得线路列表的前 20 秒内连续缓冲，前两次各持续至少 1 秒，第三次持续 1.2 秒就会尝试切换到同编码备用 FLV 线路。录制或续接时保留原有等待时间。
- 修复恢复画面后只有声音却一直不出画时无法自动刷新的问题。开启卡顿自动恢复后，回到可见窗口并确认音视频都在播放时，最多等待 8 秒出画再尝试恢复。
- 锁屏后设备深睡跨过定时关闭时间，重新联网或通话结束时不会自动续播。主动按播放键仍可重新收听。
- 减少高码率 FLV 播放时的大块内存复制和反复分配。重置数据源或收到内存回收通知时释放多余缓冲。
- 弹幕拥挤时先测文字宽度，确认不会追上前一条再生成图片。固定弹幕等待到期或新消息，滚动弹幕继续跟随屏幕刷新。
- 全屏观看时保留最近 200 条聊天，打开聊天面板时再更新列表。直播和录像标记改为常亮。录像计时只更新对应控件，定时关闭的倒计时仅在面板可见时刷新。

### 录像稳定性

- 修复暂停后恢复播放时，录像过早关闭独立续录连接，导致声音或画面缺失的问题。原连接仍能连续录制时沿用原流。独立连接接管视频后，等到共享线路送来关键帧再切回，停止时写完已接收的完整数据。
- 修复存储写入变慢时，录像丢帧后可能出现花屏的问题。保留缺口前可用的画面，缺口后从下一个可用关键帧继续，音频独立处理。
- 播放器长时间缓冲时，FLV 共享录像连续 12 秒没有收到音视频会尝试独立续录。无法续录时尽量保存已有片段并提示。减少 HLS 等待下一分片时的重复检查。
- 修复显示保存结果后立即再录可能没有响应的问题。录完及时释放会话，延迟到达的停止操作仍按原录像处理。

---

## [1.4.9] - 2026-12-27 — 录像声音与人声回放、缩放手感和断流恢复

### 录像声音

- 在「我的 → 直播录像」点「人声回放」，可切换人声增强和原声。立体声录像还可单听左、右声道。增强只在本机回放时生效，不修改文件。原来的「播放」仍可用 mpv 等外部播放器。
- 修复中途开录时可能错过 AAC 解码配置，以及音轨较晚出现时部分播放器读不到声音的问题。保存 FLV 前会按实际写入的媒体检查轨道标记。旧录像若标记有误，内置回放会尝试在读取时修正。
- 换线、暂停和恢复观看时，录像跟随实际启用的线路。切换 H.264 和 H.265 时，FLV 录像尽量沿用原编码续录。无法接续时保留已录片段并提示。
- 减少独立续录与播放器交接时重复写入的声音和画面。修复从 FLV 回退到 HLS 后，续录可能误将 FLV 地址当成播放列表的问题。
- 修复部分 HLS 分片 MP4 录像从直播间已开播的时长开始计时、回放进度超过录像总时长的问题。开头画面缺少参考帧时，保留同期声音。针对 mpv 可能跳过这段声音的问题，支持的录像会短暂定格首个可解码画面，随后按原时间播放。

人声增强会同时影响相近频率的背景音，无法还原直播源中缺失的声音。

### 观看体验

- 双指把画面拖到边缘或放大到 4 倍后，反向移动就能立即回退。先移动双指再放大时，画面跟随当前指间中心，减少跳动。
- 停止播放、主播下播或播放出错时自动关闭详细信息，清除过期的网速和帧率。用系统媒体键短暂暂停时，仍可查看连接和编码信息。
- 详细信息里的实际渲染帧率按经过的时间计算，卡顿期间更能反映屏幕上看到的流畅度。切换全屏、缩放和还原画面时减少重复绑定视频窗口。
- 优化离线 IP 属地索引，保留全部 IPv4 和 IPv6 地址段。正式安装包从约 11.5 MiB 缩小到 10 MiB。

### 播放与录像

- 刚进直播间时遇到断网或网络切换，应用会等待系统确认联网，最多等 12 秒，并自动重试一次。停止播放或退房会取消等待。
- FLV 直播续期后，详情和解码器切换会沿用实际启用的新地址与线路。多线路直播在刷新途中恢复、随后又卡住时，可更快尝试切换。
- 修复 HLS 直播短暂停播时错过地址续期，以及出错重试和到期刷新同时返回时旧结果干扰恢复的问题。
- HLS 录像遇到已从直播列表移除的分片时，尝试接上可用的新分片，并提示可能存在断档。改进分片去重和录制时长统计。
- 修复 HLS 录像中停止观看再恢复时，播放器重复下载的开头几秒可能再次写入录像、导致画面回跳和录制时长偏长的问题。
- 修复结束录像后立即退房或开始下一段录像，已保存的文件偶尔未出现在录像列表中的问题。

## [1.4.8] - 2026-12-27 — 实时播放详情、双指缩放与直播稳定性改进

### 观看体验

- 恢复全屏播放时顶部和底部操作栏的原有位置。仅在控件碰到摄像头挖孔时局部避让，系统已留出的空间不会重复计算。锁屏仍只保留解锁图标。
- 在画面上用双指向外滑动，最高可放大到 4 倍。放大后双指同向拖动画面，双指捏合缩小，或点「还原画面」回到原尺寸。按钮隐藏后轻点画面即可再次显示。弹幕、按钮和聊天区保持原尺寸。
- 轻点码率和网速，或打开「更多 → 详细信息」，查看实时网速曲线、播放地址、CDN 归属线索、连接 IP 与端口、估算属地、编码格式、实际解码器、帧率、丢帧、码率、缓冲和音频信息。HLS 会单列最近加载的媒体分片地址。
- 详细信息支持在横竖屏中上下滑动，关闭和展开按钮固定在顶部。地址默认隐藏路径和参数，点「完整地址」可展开。完整地址可能含有临时凭证，请勿公开分享。
- 使用内置 ip2region 数据估算 IPv4 和 IPv6 属地，查询在设备上完成。离线数据约占 4.6 MiB，结果可能与实际机房不同。

### 播放、弹幕和录像

- 修复拔出耳机、丢失音频焦点或通过系统暂停后，迟到的播放地址可能重新开播的问题。同步更新播放器和画中画控制状态。
- 多线路 FLV 直播缓冲较久、恢复后不到 4 秒又卡住时，第二次卡顿满 2 秒即可尝试刷新线路。首次缓冲、录像中和正在续接的直播沿用原来的等待时间。
- 限制 FLV 续期连续遇到空响应、仅文件头时的重试，减少重复预取。独立续录遇到过期地址可刷新，HLS 分片短暂下载失败可在写入前重试，跳过已标记缺失的分片并记录断档。
- FLV 录像中停止观看再恢复时，识别并跳过直播源重发的多组画面。续录遇到明显的时间断档时缩短停帧，并提示录像可能不完整。
- 已写入内容的录像遇到传输失败且系统无可用网络时，最多等待 15 秒让网络恢复，避免瞬间耗完重试次数。等待中仍可手动停止并保存。
- 同一主播重新开播时更新弹幕连接。修复部分平台断线时短时间反复连接、固定弹幕与滚动弹幕重叠，以及聊天屏蔽后未读数异常的问题。

### 数据与更新

- 处理存储空间不足、偏好读取中断、备份导出和录像索引保存失败，避免把写入失败当成保存成功。
- 改进批量刷新关注状态和从后台返回后的列表重试。保留缩略图需要的地址参数。
- 下载遇到本地写入错误时停止重复下载。发版前增加包名、版本及签名配置校验。

## [1.4.7] - 2026-12-27 — 画中画播放控制、锁屏精简与挖孔屏适配

### 观看体验

- 轻点画中画小窗可选择「停止播放」，保留小窗和线路。再次选择「开始播放」即可回到直播进度。关闭小窗仍会退出直播间。
- 浅色主题下，双栏直播间的状态栏和聊天区的系统导航图标改用深色，避免浅底白字。
- 锁定后立即收起操作栏，移除长文字。轻点画面或按返回键只唤出解锁图标，锁定期间不会误触恢复播放、重连或切换解码。旋转屏幕、从画中画返回时保留当前直播间的锁定状态。
- 横屏两侧的按钮、录制状态和播放设置避开摄像头挖孔与刘海，全屏视频仍可铺满整个屏幕。较窄的横屏窗口保留并排聊天区。修复全屏时钟停在进入时刻的问题。
- 滑动调节音量时仅在音量档位变化时调用系统服务。手势被中断时仍会还原原来的音量或亮度。

### 播放与弹幕

- 进入直播间、画中画或后台时取消无关的列表刷新。退到后台清理屏幕弹幕，回到前台时不再接着显示旧弹幕。
- 视频在后台连续稳定播放 8 秒后重置连续卡顿重试次数。回到前台后恢复画面冻结检测。
- 手动停止或定时关闭后，不再因房间信息返回、登录或回到前台而意外开播。关闭后台播放时，退到后台后才解析成功的直播也会等到回前台再播放。
- 停止播放后可以关闭「只听声音」，再次播放恢复画面。切换抖音、快手线路时按新线路的地址更新续期时间。
- 移除弹幕发送功能和登录发送提示，聊天区留出更多空间显示消息。保留弹幕接收、屏蔽规则、显示设置及平台登录。
- 弹幕断线重连时同步更新连接状态，修复虎牙部分弹幕颜色丢失、快手部分消息和翻页游标被忽略的问题。

### 录制与应用维护

- 修复开始录制后立即停止可能导致下次无法录制的问题。保存到应用目录时自动避开重名文件，保留已有录像。
- 写入诊断日志遇到磁盘空间不足等错误时，继续保留内存日志，稍后再尝试写盘。
- 账号保存、扫码确认和退出登录按平台分别处理，防止迟到的登录结果覆盖后续切换的账号。
- 导出备份时检查可恢复的大小限制，大文件优先使用紧凑格式。检查更新和下载不会重复写入同一文件，安装包被清理后会提示重新下载。

## [1.4.6] - 2026-12-24 — 空流状态细化、首连看门狗校准、非法 TLS 主机名拦截与诊断加固

### 播放与进房

- **区分直播无流与确认下播/轮播**　新增 `LiveStreamEmptyException`，将 B 站 `live_status == 1` 空播放地址与虎牙 `liveStatus == "ON"` 无候选流与确认下播/轮播（`RoomUnavailableException`）严格分离；进房无流时保留直播态并显示「当前直播暂无可播放地址」与 5 秒刷新冷却，不再误标为「未开播」或将未知载荷判作离线，且播放中途续期不会因此误杀在播画面与录像；同步修正虎牙轮播无地址时的提示文案。
- **解耦解析失败冷却与房间可恢复状态**　为 `LiveRoomUiState` 引入独立的 `unavailableMessage`、`resolveRetryAtMs` 与 `isResolveError` 状态，初始解析失败时停止弹幕并启用 5 秒重试冷却，同时保持 `canResumeRoom` 可用（切换线路、切换画质、登录后原地热升级及播放控制不受锁死）；解析失败时不再误显「切换软解重试」，全屏「发弹幕」入口同步对齐弹幕连接态。
- **校准首连看门狗下载进度判定**　将 6 秒首次连接看门狗升级为 1 秒周期采样：仅在近 2.5 秒内累计收到至少 16 KiB 有效媒体字节时滑动延期（上限 12 秒，同时保留 Twitch 连续重试退避），并对冷启动 HLS 清单提供单次 2 秒宽限；收到极小首包/空清单后卡死的流仍按 6 秒及时刷新。
- **全链路拦截非法 HTTPS TLS 主机名**　新增 `IllegalTlsHostnameInterceptor` 与 `ValidatingSslSocketFactory`（覆盖直连及 HTTP 3xx CDN 跳转），拒绝带下划线或不符合 STD3/RFC 1123 规则的非法 HTTPS 主机（如抖音 CDN 跳转的 `2408_….bytefcdnrd.com`），抛出 `IllegalTlsHostnameException`（`ProtocolException` / `IOException`）以触发无感换线容灾，同时完整兼容裸/方括号 IPv6 字面量、IDN 域名与普通 HTTP。

### 诊断

- **零拷贝补齐 API 响应长度与严格 SSL 分类**　`DiagnosticHttpInterceptor` 优先零拷贝读取 `networkResponse` 的 `Content-Length`（含 gzip 压缩线长）与 `Transfer-Encoding: chunked`，不缓冲或阻塞 2xx 响应体；将 `connection closed` / `connection reset` / `connection abort` / `broken pipe` 等瞬时 SSL 断开及非法 TLS 主机名拦截记为单行 WARN，证书/主机校验及安全类异常链继续保留完整 ERROR 堆栈。
- **补齐房间详情与解析失败诊断记录**　在 `PlaybackMonitor` 中新增不切入 `Phase.RECOVERING` 的 `resolveError` 接口，记录房间详情加载与流解析失败错误码（`-1001` / `-1002`）并保持既有播放/暂停相位与时长统计准确。

## [1.4.5] - 2026-12-23 — 全仓 18 项深度缺陷清零、HLS 共享分流录像与更新发版全面加固

### 录像落盘、LL-HLS 共享分流与播放稳定性（#1 / #2 / #5 / #6 / #7 / #8 / #9）

- **HLS 共享分流与独立桥接全链路防篡改与防混写**　在 `HlsStreamTapHub`、`SharedStreamTapQueues` 与 `LiveStreamRecorder` 中建立跨 Hub/队列/跟踪器三层严格单调的 `initCommitVersion` 版本序与淘汰水位线、冲突撤销广播（`onInitSegmentRevoked`）及媒体分片 `minRequiredInitCommitVersion` 下界；分离实际请求打开序（`(openStartPlaylistSeq, captureOpenOrder)`）与字节缓存生命周期，结合在途捕获令牌污染与全局淘汰水位线隔离，彻底杜绝延迟重定向、并发刷新或 LRU 淘汰导致的旧 init 覆盖。
- **容器识别与混合清单兼容性加固**　将容器类型识别（ISO BMFF / MPEG-TS `0x47` 字节独立嗅探与扩展名判定）与 `#EXT-X-MAP` 存在性解耦，支持 RFC 8216 §3.2 合法 MPEG-TS PAT/PMT 初始化段、混合容器清单兼容前缀按序保留及无扩展名冷启动有界字节探测与 1x 字节复用；严格拦截 init 与媒体跨容器冲突（0 字节混写并明确结算 `Saved(isPartial = true, warning)`），并修复停止排空阶段的因果序与待补 init 批处理。
- **HLS 重定向、字节范围、外置分轨与播放生命周期修复**　统一校验 HLS 最终响应基址、`200` 整包切片与 `206` 范围边界；将 Twitch / Kick 主清单 `#EXT-X-DEFINE`（`NAME`/`VALUE`/`QUERYPARAM`）变量展开与外置分离音轨识别全面收敛至共享 `HlsPlaylistParser`；加固 `StreamPlayerController` 暂态 EOF 有界恢复、音频焦点与录像会话隔离；录像删除改为三态存储探测，物理删除失败或不可访问时保留本地索引不静默丢记录。

### 备份恢复、多平台协议、弹幕与 UI 状态一致性（#3 / #10 / #11 / #12 / #13 / #14 / #15 / #16 / #17）

- **两阶段原子备份恢复与数据一致性**　为 `BackupManager`、`AppPreferencesRepository` 与 `UserLibraryRepository` 补齐恢复日志、双库写入屏障、原子快照导出及 B 站短号/真号别名传递合并、幂等关注与分组迁移。
- **弹幕握手、实名发弹幕与全平台分页语义**　收紧斗鱼 TCP 弹幕握手总截止时间、`loginres` 建连校验与同批错误中止，加固虎牙/斗鱼发弹幕送达未知判定与会话清理；为 Twitch 分页缓存移除魔数哨兵字符串改用强类型密封游标 `CachedPageCursor` 并消除遍历并发修改风险，统一全平台 `RoomPageResult(rooms, hasMore)` 分页与第 257 页可重试错误边界。
- **搜索、发现页与三类 UI 缓存世代隔离**　引入 `SearchSessionState` 与 `PagedRoomFeedState` 严格隔离旧搜索任务取消/已提交词恢复、刷新世代与追加分页令牌，并修复 `UiFeedCacheCoordinator` 并发提交顺序与合法空结果覆盖问题。

### 应用内更新器与本机 CI / 签名发版闭环加固（#4 / #18）

- **AOSP 对齐的 APK 兼容性与安全回退验证**　`GithubReleaseUpdater` 完整对齐 AOSP `ApkParsing.cpp`、`ParsingPackageUtils`、`DefaultSplitAssetLoader` 与 `libziparchive`：支持原生 ABI 精确校验、`minSdk`/`targetSdk`（含预览代号与 Android 14/15 最低目标 API 门禁）、纯 Kotlin `resources.arsc` 整型资源解析（含 `ResTable_config` 精确过滤、Android 11–12L vs 13+ 密度排序与 `RESOURCES_SDK_INT` 预览版本）以及 Android 11+ `resources.arsc` 未压缩、本地文件头 4 字节对齐、重复条目与 LFH 文件名一致性校验，不兼容候选自动回退至通用 APK。
- **零自动破坏的原子签名发版与双解析器一致性**　重构 `scripts/local-ci.sh` 发版流程：新增跨克隆互斥锁、标签外层 OID 与 5 层剥离校验、草稿私有创建与双资产 `node_id` / 精确字节大小 / SHA-256 绑定核验、默认停在已核验私有草稿并仅在双确认（`--publish --confirm-exclusive-writer`）时公开；统一 `python3` 与纯 `jq -Rs` 原始令牌的严格 RFC 8259 JSON 校验（一致拒绝小数、科学计数法 `size` 与 `NaN`/`Infinity`），发布后异常坚持 100% 只读诊断与人工指引。

## [1.4.4] - 2026-12-21 — 全仓架构治理、协议并发修复与 Release APK 精简加固

### 架构与代码规范治理

- **解除跨包循环依赖与沉淀公共核心基座**　将共享 RFC 8216 HLS 解析器下沉至 `core/media/HlsPlaylistParser`，彻底消除 `player` ↔ `recorder` 双向循环依赖；新增 `core/json/FlexJson`（统一宽松 JSON 与引号感知平衡括号提取）与 `core/text/LiveTextUtils`（统一 HTML 反转义、HTTPS 强制升级、观众数/颜色/CDN 过期时间解析）；从 `RealStreamUiBridge` 拆出 `UiFeedCacheCoordinator` 列表与分类单飞缓存协调器，从五大国内平台提取器拆出独立 `*SessionMaintainer` 会话维护器，并将测试桩 `PreviewStreamUiBridge` 移出生产源码包。
- **协程取消安全与预分配限长读流**　全仓统一接入重抛 `CancellationException` 的 `runCatchingCancellable` 与预分配上限校验的 `readUtf8Limited` / `readBytesLimited`，清零七大平台协议层中的裸 `runCatching` 吞取消异常与无上限 `.body.string()` / `.body.bytes()` 内存放大风险；补齐 `AppLog` 在低版本 Android 上的 `Thread.threadId()` API 守卫。
- **Android Lint 零告警强门禁**　修复全部 `12` 项 Lint 错误与 `90` 项警告（达标 `0 errors, 0 warnings`），并在 `build.gradle.kts` 与 `scripts/local-ci.sh` 中启用 `lintRelease` 强门禁校验。

### 平台协议、播放录像与 UI 发热修复

- **七大平台协议与并发缺陷修复**　修复斗鱼 TCP 弹幕 `connect()` 阻塞退房 24 秒、`DouyuDanmakuSender` 空闲协程清理及加密描述符缓存无界增长问题；修复虎牙搜索 `page > 1` 翻页重复返回首页数据的问题并补齐发弹幕备用 WUP 节点容灾；修复快手弹幕空 `streamId` 指数退避重试与 `onOpen` 竞态；启用 Kick 3 秒频道元数据复用缓存并将 HLS 编码优先级对齐为硬解友好的 `HEVC > AVC > AV1 > VP9`；为 Twitch 补齐分类单飞锁与批量状态巡检单批容错；接入全平台 `clearMemoryCaches()` 内存回收与退登即清。
- **播放器、无损拼接、录像与更新器加固**　修复 `StreamPlayerController` 网络/IO 错误判定死分支，本地 `AudioTrack` / 软硬解回退后渲染故障不再误触发无效的上游 CDN 换源重拉；`FlvTagSplicer` 升级为不可变 `@Volatile` 原子引导头快照防止跨线程 `SPS/PPS` 撕裂；`HlsStreamTapHub` 建立 `O(1)` `path+query` 哈希索引；独立 HLS 录像改为完整分片缓冲后原子落盘，杜绝停止录像产生半截损坏 TS/fMP4 分片；`AppPreferencesRepository` 与 `UserLibraryRepository` 引入 `writeMutex` 串行化写入；`GithubReleaseUpdater` 补齐取消状态复位与下载流提前截断校验。
- **消除 `120Hz` 空闲重组发热与交互体验修复**　`LiveStatusBadge`、`ExpressiveMorphChip` 与 `RecordingStatusPill` 仅在活跃态创建动画并将透明度/缩放下沉至 `graphicsLayer` 绘制阶段（空闲 `0` 次重组）；弹幕设置 6 个滑块改为拖拽本地草稿、松手一次性落盘，消除逐帧 DataStore 写风暴；`WebViewLoginActivity` 迁移至 `ComponentActivity` + `OnBackPressedCallback` 修复 Android 13–17 预测式返回手势；修复竖屏直播间顶部时钟不刷新、更新弹窗 Token 输入框光标跳尾及历史记录陈旧「直播中」角标。

### Release APK 瘦身、R8 混淆与系统安全加固

- **包体积与 DEX 方法裁剪**　剥离未使用的 Media3 容器提取器（MKV/AVI/OGG/WAV/图片/字幕，`androidx.media3.extractor` 缩减 `-45.8%`），关闭 `minSdk = 28` 无需的 V1 JAR 签名与 `dependenciesInfo` 元数据块，剔除 `17` 个冗余 `LICENSE` / `*.kotlin_builtins` 条目，并补齐内部类/协程 `baseline-prof.txt` 通配规则，安装包体积进一步缩减约 `205 KB`。
- **R8 混淆收紧与本地凭证防泄漏**　移除过宽的 `Companion` 与手写 `$$serializer` 保留规则，DEX 明文业务类由 `78` 个收敛至仅 `4` 个 Manifest 系统组件入口；移除未使用的 `FOREGROUND_SERVICE_DATA_SYNC` 权限，新增 `backup_rules.xml` / `data_extraction_rules.xml` 禁止云备份导出 `datastore/` 登录凭证与运行日志，并对所有鉴权、GitHub 更新与日志上传域名强制锁定 HTTPS。

## [1.4.3] - 2026-12-18 — 竖屏双击横屏与显式停止播放按钮

### 交互与播放控制改进

- **竖屏双击进入横屏全屏**　在竖屏直播间内双击视频区域直接切换至横屏全屏播放；横屏全屏及宽屏横屏双栏界面下双击不再触发停止或误触暂停，单点唤出/收起控制栏更干脆。
- **暂停按钮更换为「停止」按钮（仅点击按钮触发）**　将播放控制栏左侧的暂停按钮替换为停止按钮（`停止` / `播放`），且仅在显式点击按钮时触发停止；停止时立即断开拉流、清空视频画布并释放 `ExoPlayer` 与硬件解码器（保留直播间画质与线路选择，画布中央显示「已停止播放，点击恢复」），再次点击播放立即从最新直播边沿无缝恢复。

## [1.4.2] - 2026-12-18 — 移除抖音发送弹幕功能，回归纯原生四平台发弹幕

### 变更与精简

- **彻底移除抖音发送弹幕功能及相关组件**　移除了 `DouyinSilentChatService`、`DouyinSilentChatClient`、`DouyinSilentChatProtocol` 与 `DouyinIsolatedChatActivity` 以及对应的 `:login` 服务声明、预热逻辑与输入入口；抖音直播间（竖屏、平板双栏与横屏全屏）不再显示发弹幕输入栏与全屏「发弹幕」按钮，同时完整保留抖音扫码/网页登录与高码率流畅看播能力。
- **聚焦纯原生直发四平台**　继续完整支持**哔哩哔哩、虎牙、斗鱼、快手**四大平台登录后零 WebView、低内存实时发弹幕，移除全部无用的跨进程弹幕 IPC 与回调接口，代码和主进程更轻量。

## [1.4.1] - 2026-12-18 — 抖音无弹窗静默发弹幕升级

### 体验改进与架构升级

- **抖音弹幕彻底取消跳转界面，升级为后台静默无感发送**　响应观看体验反馈，移除发抖音弹幕时强制弹出 `DouyinIsolatedChatActivity` 页面的交互中断，改为在直播间内原地直接发送（竖屏、平板双栏与横屏全屏底部输入栏完全统一），视频画面全程不跳转、不暂停、不闪烁：
  - **独立 `:login` 进程无头服务（`DouyinSilentChatService` + `DouyinSilentChatClient`）**：通过轻量 `Messenger` 跨进程 IPC 在独立 `:login` 进程内托管 `1280×800`（`1.0x` 桌面密度）离屏无界面 `WebView`，主播放器进程保持 `0` 个 `WebView` 实例与零 Chromium 内存污染。
  - **极简拦截与加速水合**：全面拦截离屏页面内的音视频流（`pull-flv*` / `pull-hls*` / `pull-l*`）、图片、礼物动效（`.svga` / `.pag`）与字体资源并中和 `<video>/<audio>` 播放；针对 2026 抖音网页 `<deferred-script>` 依赖视频首帧才水合的机制，主动触发 `__pace_load_deferred_scripts()` 与 `startHydration()`，同时采用输入栏聚焦预热（仅在点击输入框准备打字时按需预热，纯看播观众零进程启动与 `0 B` 额外内存）与同房热复用（连续发送约 300 ms 级响应）。
  - **真签名防封与自动销毁回收**：由官方页面 JS SDK 完成真实 `bd-ticket-guard` + `x-tt-session-dtrait` 签名提交并监听 `/webcast/room/chat` 服务端回执，绝不裸发未签名 HTTP；退房、切房、进入小窗、切后台、内存回收、Cookie 变更或闲置 90 秒后自动解绑并销毁 `:login` 进程，100% 归还 Chromium 内存；仅在极少数触发安全滑块验证时于输入栏上方给出「去验证」手动入口，不再自动弹窗。

## [1.4.0] - 2026-12-18 — 五平台登录发弹幕与极限低内存压缩

### 新增功能

- **登录后实时发送直播弹幕（五大登录平台全覆盖）**　在直播间竖屏/平板双栏聊天底栏新增零重组独立叶组件 `BoundDanmakuInputBar`，并在全屏底栏新增「发弹幕」快捷入口（轻量 `ModalBottomSheet` 独立窗口输入，输入全程视频层零重组、零缩放闪烁），发送成功后支持本地即时回显并自动短时去重、带冷却倒计时与未登录/过期一键唤起登录热升级：
  - **哔哩哔哩**：接入 `PiliPlus` 同款 2026 WBI 签名 `POST api.live.bilibili.com/msg/send` + `bili_jct` CSRF 校验，精准识别敏感词/屏蔽词静默拦截（`f` / `k`）与频控/掉登状态。
  - **虎牙直播**：基于纯 Kotlin Tars/TUP3 编解码复用直播间现有弹幕 WebSocket 发送 `liveui.sendMessage`（`EWSCmd_WupReq` / `EWSCmd_WupRsp` 请求匹配），未连上弹幕时自动回退至 `https://wup.huya.com` WUP RPC。
  - **斗鱼直播**：新增按需自动休眠（90 秒空闲断连）的 `DouyuDanmakuSender`，仅在发言时连接 `wsproxy` 网关完成 `loginreq`（`acf_ltkid` / `acf_stk` / `vk`）与 `chatmessage` / `chatres` 闭环，支持缺失票据时自动尝试 `LTP0` 静默换票，闲置看播零额外内存。
  - **快手直播**：接入 `POST live.kuaishou.com/live_api/liveroom/sendComment` + `Kww` 请求头与 `liveStreamId` 解析，并在仅持有 `passToken` 时自动补换直播服务票据。
  - **抖音直播（路线 A · 隔离进程安全发送）**：因抖音 `/webcast/room/chat/` 强校验浏览器会话级 `bd-ticket-guard` 与 `x-tt-session-dtrait`（裸发未签名 HTTP 会触发 403 并作废整号登录态），采用独立 `:login` 进程中的官方直播页面环境（`DouyinIsolatedChatActivity`）自动注入登录 Cookie、拦截重复音视频流（零双路拉流、零抢焦点）、由官方 JS SDK 完成真签名提交并监听回执，发完即销毁独立进程彻底回收内存。
  - **Twitch / Kick**：保持 100% 免登录看播体验，不显示多余登录与发言入口。

### 极限内存（RAM）压缩

- **WebView 彻底移出主进程（`android:process=":login"`）**　将全平台网页登录（`WebViewLoginActivity`）与抖音安全发言（`DouyinIsolatedChatActivity`）统一隔离至独立 `:login` 进程并配置独立数据目录后缀，窗口退出即终止进程，彻底杜绝 Chromium/Blink/V8 40–90 MiB 常驻内存污染播放器主进程。
- **Coil 3 封面内存压低 + 磁盘换内存 + 进房主动释放**　将图片内存缓存上限压低至 `min(5% maxHeap, 8 MiB)`、后台上限降至 `0%`、磁盘缓存扩大至 `192 MiB`、开启全局不透明图 `RGB_565`（单张封面内存减半）并将并行解码缩减至 2；进入直播间时主动裁剪至 `1 MiB`，进入全屏/小窗/退后台立即清零，同时将登录二维码位图从 `512×512 ARGB_8888`（1 MiB）压缩为 `256×256 RGB_565`（128 KiB）。
- **播放器缓冲、弹幕精灵与高水位数组全链路瘦身**　Media3 `DefaultLoadControl` 收紧为 `32 KiB` 分片 `DefaultAllocator`、`maxBufferMs = 6s`、`targetBufferBytes = 10 MiB` 并接入 `onTrimMemory` 主动 `trim()`；`DanmakuSpriteCache` 上限由 `12 MiB` 压至 `4 MiB` 并接入系统内存压力回调与暂停裁剪；`FlvDemuxer`、`ZeroCopySplicedBuffer`、`HevcFlvExtractor` 新增 `> 256 KiB` 排空自动回缩机制，杜绝大关键帧后长期驻留数兆数组。
- **录像队列、日志流式导出、网络线程池与无界缓存治理**　FLV/HLS 录像共享分流队列压低至 `6 MiB / 8 MiB`（`#EXT-X-MAP` 上限 `512 KiB`）；`RollingFileLogger.exportToStream()` 改为磁盘中转逐行流式脱敏导出（导出峰值内存由 ~18 MiB 降至 ~48 KiB）；OkHttp 共享 `Dispatcher` 收紧为 `maxRequests = 16`、`ConnectionPool(4, 90s)`；默认封面采样宽度收紧至 `420px`；为 B 站/斗鱼/Kick 房间映射缓存加上 256 条上限，收紧 Twitch/快手分页缓存并移除 `BilibiliSigner` 冗余原始响应字符串。
- **内置 AOT Baseline Profile（以磁盘体积换低脏内存）**　新增 `app/src/main/baseline-prof.txt` 覆盖冷启、播放、FLV/弹幕与 UI 热路径，安装期由 ART 预编译为可回收的 `.oat` 清洁页，减少运行期 `.AppJIT` 私有脏内存与 JIT 线程唤醒。

## [1.3.4] - 2026-12-18 — HTTP-FLV 追帧修复、息屏暂停资源休眠与关注批量刷新

### 播放与延迟修复

- **修复 HTTP-FLV `1.04x` 无感追帧失效与反复重置问题**　修正 `SeamlessFlvRenewalDataSource.maybeStartProactivePrefetch` 在每次稳态读取时无条件触发 `shouldSuppressRecovery` 并重置播放倍速的缺陷，将追帧倍速复位严格限定到真实的断流续期/切线阶段，消除 20 Mbps 高码率 FLV 长时积压 8 秒以上缓冲及每 3 秒反复切速的问题。
- **后台暂停自动休眠解码器与陈旧缓冲**　直播间已暂停且退入后台（未处于后台听播前台服务、来电暂挂或录像分流状态）时，自动释放底层 `ExoPlayer`、硬件 `MediaCodec` 实例与过期多兆流缓冲，同时完整保留当前直播间、画质/线路选择与元数据；再次点击播放即无缝拉取最新流地址直达直播边沿，消除过夜驻留与锁屏偶发渲染残帧。
- **修复已暂停状态下误计入 `SUPPRESSED` 音频焦点中断**　播放器处于用户手动暂停状态时忽略系统闹钟/路由瞬时音频焦点回调，并在 `PlaybackMonitor` 状态机中优先保留 `PAUSED` 语义，避免暂停过夜日志出现虚假音频焦点抑制时长。

### 后台功耗、锁屏与网络优化

- **拦截锁屏/熄屏幽灵唤醒风暴**　新增 `ForegroundActivationGate` 状态门控，过滤闹钟或系统事件在锁屏/熄屏状态下触发的短暂 `onStart -> onStop` 抖动，避免误连弹幕 WebSocket 与反复触发多平台登录态巡检；解锁回到界面后正常恢复前台状态。
- **后台暂停诊断静默**　当房间处于后台暂停且无前台服务/录像时，锁屏亮灭与内存回收事件仅在内存内静默累计息屏暂停统计，不再唤醒 `DeviceSampler` 或刷屏输出重复诊断日志。
- **切后台即时中止非关键在途刷新**　应用切至后台（非小窗）时立即取消在途的关注状态、热门页与分区列表请求并释放底层连接，防止请求在 Android 16 进程冻结器中长时间挂起；被中断的关注刷新不会推进冷却时间戳，回到前台后可及时补刷。
- **B 站与 Twitch 关注列表批量刷新**　在 `LivePlatformExtractor` 与 `LivePlatformRegistry` 中引入可选批量状态刷新契约：B 站优先通过 `Room/get_status_info_by_uids` 单次 POST 批量查询（将多房间双请求降至 1 次），Twitch 通过单次别名 GraphQL 请求批量查询多频道开播状态；未命中或异常房间自动回退单房查询，超时不重复等待。

## [1.3.3] - 2026-12-18 — 高码率 HTTP-FLV 零拷贝切片与 GC 优化

### 性能与内存优化

- **HTTP-FLV 稳态零拷贝切片解封装**　在 `FlvDemuxer` 与 `FlvTagSplicer` 中引入可复用的单实例切片视图（`FlvTagSlice`），稳态播放、A/V 同步偏移及断流续期时间戳重基均直接原地读写并直写 `ZeroCopySplicedBuffer`，不再为每一帧视频分配独立 `ByteArray`。
- **录像分流按需拷贝（Copy-on-Retain）**　将 `SeamlessFlvRenewalDataSource` 至 `StreamPlayerController` 的 FLV 分流回调改为切片传递；未开启录像时零拷贝直接返回，仅在开启录像或保留首段探测/序列头/带内 `SPS/PPS` 帧时才同步物化独立副本，兼顾共享单流录制数据安全与常看性能。
- **高码率直播 GC 压力大幅下降**　在 Android 17 模拟器观看虎牙 2K 21 Mbps 原画直播 + 满屏弹幕 30 秒稳态实测中，ART LOS 大对象分配回收由约 1,800 个（~87 MB）降至 `0 (0 B)`，Young GC 触发频次由约每 2.6 秒一次降至 30 秒仅 1 次，进一步降低高码率直播的后台 CPU 唤醒、发热与高刷掉帧风险。

## [1.3.2] - 2026-12-17 — 后台听播、直播卡顿与弹幕连接改进

### 播放与连接

- **后台听播**　开启后台播放并由前台服务接管后，系统单独回收直播页面时可继续播放。重新打开页面会接回原会话，主动退房、关闭小窗、点击媒体停止或划掉任务仍会结束播放。系统直接结束进程时，播放仍会中断。
- **Twitch 等直播的短时卡顿**　获取新地址期间，如果原流已开始或恢复播放，播放器会取消这次缓冲刷新，减少二次加载。Twitch 首次连接仍等待 6 秒，连续重连时逐步放宽至 15 秒，连续自动刷新上限仍为 5 次。
- **弱网下的直播追赶**　Twitch 持续缓冲且即将错过最旧分片时，会尝试跳回当前线路的直播位置，可能略过部分积压内容。HLS 已落出直播窗口时优先原地重试，短时间再次失败再换线或更新地址。
- **Kick 起播**　根据普通 HLS 直播的实际播放列表预留缓冲，目标直播延迟最高 10 秒。播放列表更新较慢时可能会多落后直播几秒。低延迟 HLS 与点播保持原逻辑。
- **B 站直播间**　使用平台心跳检测弹幕连接，修复部分直播间约每 51 秒重复重连的问题。未开播和轮播暂无播放地址时分别提示，停止重复解析与弹幕连接，5 秒后可手动刷新。

### 显示与诊断

- **竖屏静看**　高刷开启时，竖屏、全屏及小窗观看普通帧率视频，控件收起且无滚动弹幕后会尝试降至 60 Hz。触摸、滚动弹幕及高帧率视频仍优先高刷。实际刷新率由设备决定。
- **播放实测摘要**　新增跨场次放电期间的整机功耗估算，与同场景软硬解对比分开显示。分别记录再缓冲和包含重新加载在内的恢复等待时长，补充刷新率请求、HLS 目标及可用的直播偏移估计、原流恢复次数、后台服务和页面状态，以及系统退出原因线索。修正切换播放源时旧 FLV 请求被计入 HLS 分片统计的问题。

## [1.3.1] - 2026-12-16 — 播放实测摘要与长播诊断

### 新增功能

- **复制播放摘要**。在「我的 → 运行日志」点「复制播放摘要」，可单独分享近期播放数据，省去整份请求日志。摘要保留设备型号、平台、版本和时间，省略房间号、请求地址、令牌及聊天内容。导出文件的开头也有摘要。数据保留在本机，沿用原有 3 MiB 滚动日志和清空操作。
- **解码与耗电**。记录实际硬解、软解和听播时长，结合电池温度、系统热状态、帧率和码率分析。未插电且持续放电时，每段稳定播放满 5 分钟后尝试估算整机功耗。同一房间内有条件接近的软硬解样本时，才给出功耗差和温升差。没有可靠读数时显示 `-`，不会自动切换解码器。
- **长播稳定性**。分别统计累计播放和最长连续播放，跨整小时时记录快照，便于核对再缓冲、自动恢复、丢帧、音频欠载、错误和内存峰值。摘要按样本展示前后各约 5 分钟的变化，采样中断会标明空档。
- **Twitch 和 Kick 连接质量**。利用真实请求区分接口、播放列表和分片，统计解析、连接、TLS、响应及完整下载耗时，分开记录慢分片、失败和取消。不会额外发起测速请求。
- **锁屏听播**。记录息屏期间的听播时长、音频输出进度、暂停及卡顿，结合前台服务、省电、Doze 和后台限制状态排查中断。上次播放未正常结束时，重开应用会尝试补记 Android 提供的进程退出原因。

### 修复

- 修正 HLS 播放列表刷新时偶发的码率偏低，分片之间沿用最近的有效媒体码率。

### 如何反馈

正常退出直播间后复制摘要即可。长播建议在同一房间连续观看 65 分钟以上。若锁屏后应用退出，先重新打开再复制。请在分享完整日志前检查内容，完整日志仍包含房间和请求记录。

## [1.3.0] - 2026-12-16 — 关注分组、弹幕屏蔽和只听声音

### 新增功能

- **跨平台关注分组**。在「关注」点文件夹，按主播、房间号或平台搜索并批量归组。长按主播卡片可以同时加入多个分组。支持查看未分组主播，叠加开播状态筛选。删除分组会保留关注。
- **弹幕屏蔽**。长按聊天消息即可按昵称或关键词添加规则，画面与聊天列表同时生效。支持按平台或全局匹配昵称，单独隐藏系统弹幕、醒目留言。直播间弹幕设置和「我的」均可管理规则，暂时关闭也会保留配置。
- **只听声音**。进入直播间「更多」，可单独控制听播与后台播放。Twitch 和 Kick 有独立音频时优先使用，混合音视频线路会停用视频解码并继续接收原流。听播时保留聊天，不自动弹出小窗。恢复画面时保留暂停状态。

### 播放与录像

- 普通 HLS 直播在反复缓冲时，会根据播放列表的刷新间隔调整本房间的播放位置，减少反复重连。正常起播和低延迟 HLS 保持原有设置。
- 修复部分 FLV 直播恢复视频轨时缺少文件头，导致画面无法恢复或触发额外重试的问题。
- 录像中切换听播会保留原始视频流。重连返回已录过的关键帧时，分别跳过音视频重叠片段，避免短时间内重复写入。使用独立音频时需恢复画面后再开始录像。

### 数据迁移

- JSON 备份新增关注分组和弹幕屏蔽规则，兼容旧版备份。导出时移除 GitHub 令牌和临时弹幕连接信息，导入旧备份也会忽略这些凭证。
- 在「我的」点「恢复备份」可先预览文件内容。默认合并关注、同名分组、收藏、历史和屏蔽规则，保留两端置顶、本机主题和播放设置。也可手动选择覆盖恢复。
- 已安装正式版的用户可直接覆盖升级。建议跨设备迁移前在「我的」导出备份，妥善保管其中的关注、观看和搜索记录。

---

## [1.2.4] - 2026-12-16 — 弱网播放、B 站 HEVC 与诊断隐私

### 播放与网络

- B 站同一画质、同一 CDN 优先使用 AVC。HEVC 专属画质新增传统与增强型 FLV 解封装，保留 4K 和原画 PRO 选项。实际可播放的分辨率仍取决于设备解码能力和平台返回的画质。
- 退房、换线时主动取消旧 FLV 建连、读流和预取。各平台请求在等待响应头及读取响应体时均能响应协程取消。
- HLS 卡顿时如果播放列表刚刚返回，最多额外等待 1 秒让媒体分片到达。换房后重置恢复次数，诊断日志新增首帧耗时和候选线路错误码。

### 诊断与隐私

- 补充遮盖 CDN 鉴权字段、设备标识、搜索词和 IP 地址。升级后，查看和导出旧记录时也按新规则处理。
- 在线分享按 UTF-8 字节数保留诊断头和最近记录，首次请求最多 144 KiB。本地导出仍保留最多 3 MiB。分享前请检查房间号和设备型号等信息。

---

## [1.2.3] - 2026-12-15 — 画中画（PiP）零弹幕纯净播放与关闭小窗即刻停播、搜索退场零残影版 (PiP Pure Video & Instant Close-to-Stop, Zero-Ghosting Search Exit Release)

### 修复与优化 (Fixed & Improved)
- **画中画（PiP）小窗模式彻底隐藏弹幕、消除冻结残影并释放精灵显存 (`RealStreamUiBridge` / `DanmakuStage`)**：
  - 修复进入 PiP 小窗时仅将 `DanmakuStage` 置为 `isPaused = true` 而未卸载画布导致在飞弹幕冻结卡在小窗画面上的问题：现进入 PiP 瞬间自动卸载 `DanmakuStage` 画布（保留 `LiveVideoSurface` 零闪烁原地复用）、清空飞行弹幕轨道池与最高 `12 MB` 预烘焙 `ImageBitmap` 精灵缓存，并同步挂起后台弹幕长连接（`0%` 弹幕 CPU/网络开销，同时顺畅触发 3.5 秒 LTPO 60Hz 降频省电）；当用户将小窗展开恢复全屏/竖屏界面时，按完整视口尺寸干净重建弹幕层并毫秒级自动重连实时弹幕。
- **关闭 PiP 小窗立即全链路停播并回收播放器、解码器与前台服务 (`PiPLifecycleTracker` / `MainActivity` / `RealStreamUiBridge` / `PureStreamRootApp`)**：
  - 新增纯 Kotlin 确定性状态机 `PiPLifecycleTracker`，完整兼容 Android 8–17 原生 AOSP（`onStop(true)` -> `onPictureInPictureModeChanged(false, CREATED)`）与 ColorOS / OxygenOS / OneUI / HyperOS 等定制系统（`onPictureInPictureModeChanged(false, STARTED)` -> `onStop(false)` 及异步标志位收敛）的双向回调时序，并借助 `PowerManager.isInteractive` 严格区分“小窗开启时按电源键锁屏”（保留后台听播配置）与“用户点击 `×` 或下滑关闭小窗”。
  - 用户关闭 PiP 小窗（或点击媒体通知栏「关闭」）时，立即同步调用 `closeLiveRoom()` -> `playerController.stop()` 停止音频输出、释放 `ExoPlayer` 与软硬件视频解码器、隐藏并解绑渲染 `Surface`、关停 `LivePlaybackService` 前台服务、复位横屏方向与系统栏，并通过 `roomDismissedEvents` 自动弹出后台直播间路由，确保下次打开应用直接回到原列表页。
- **彻底根除退出搜索页及跨页面切换时的卡片画面残留 (`PureStreamRootApp` / `PureStreamComponents` / `SearchAndDirectJumpScreen`)**：
  - 移除全局 `SharedTransitionLayout` 与 `LiveRoomCard` 的 `Modifier.sharedBounds` 根级 Overlay 图层提升机制（消除搜索结果卡片与首页/关注页共享键匹配或从搜索进出直播间后，卡片脱离 `NavHost` 退场图层以 100% 不透明度悬停在顶层造成的画面残影）；将 `NavHost` 750ms 欠阻尼长尾弹簧切换替换为 `110ms` 零拖尾有限时长 `tween` 渐隐退场动画。
  - 为 `SearchAndDirectJumpScreen` 补齐幂等退场清理（统一拦截系统返回手势与左上角返回按钮，退场前同步清除输入框焦点、收起软键盘并卸载底部弹窗，配合 `isActiveSearchDestination` / `isActiveRoomDestination` 路由栈校验杜绝快速双击返回误弹根路由）；同步为斗鱼搜索 `searchShow` 边缘网关瞬态空词缓存抖动增加时间戳穿透重试。

---

## [1.2.2] - 2026-12-15 — 真机诊断全链路调优：虎牙 WUP 71s 阻塞根治、DNS 污染秒级熔断、列表零流量秒回、50M 动态卡顿自愈与日志脱敏降噪版 (Real-Device Telemetry & Responsiveness Hardening Release)

### 修复与优化 (Fixed & Improved)
- **根治虎牙 WUP 节点 71 秒长挂阻塞起播与退房残留请求 (`OkHttpCoroutines` / `HuyaAntiCodeSigner` / `HuyaExtractor`)**：
  - 新增 `Call.awaitCancellable()` 协程可取消 HTTP 调用基座，直播间关闭或超时取消时 **`0 ms` 瞬时中断底层 TCP/TLS 套接字**并安全回收晚期响应流，彻底消灭退房后后台仍继续悬挂数十秒甚至继续串行回退备用节点的“幽灵请求”。
  - 为虎牙 WUP 并发鉴权配置 `3.5s` 独立读写超时切片与单 CDN `4.5s` 超时隔离——当某一路 WUP 节点发生黑洞挂起时，其余已完成的 3 路高速 CDN 立即起播，超时单路自动平滑降级为 Web 签名兜底，消除此前 `awaitAll()` 被单路异常拖死 71 秒导致无法出画面的问题。
- **海外平台 DNS 污染黑洞快速失败、15 秒轻量熔断与关注列表零误判下播 (`TwitchExtractor` / `KickExtractor` / `LivePlatformRegistry`)**：
  - 针对直连网络下 `gql.twitch.tv` 解析至污染黑洞 IP 导致的 `12s × 3 = 36s` 级联超时重试问题：识别传输层不可达错误（`ConnectException` / `SocketTimeoutException` / `UnknownHostException` / `NoRouteToHostException`）后**立即中止同域名备用 `Client-Id`、`embed` 与 `PersistedQuery` 无效重试**，并对发现/搜索/状态轮询开启 `15s` 轻量传输熔断（用户主动点击进入直播间 `resolvePlayableStream` 始终实时直连探测，开启代理后零等待即刻恢复）。
  - `LivePlatformRegistry.refreshRoomsStatus` 补齐单房间 `6s` 超时上限，并在网络超时或瞬时报错时**严格保留主播原在线状态与标题封面**，根治因网络抖动或未开代理将正在直播的关注主播误改写为“未开播”的问题。
- **根除退出直播间重复重下 1.1MB 列表、进房并发秒开与会话巡检 10s 兜底 (`RealStreamUiBridge` / `PlatformSessionCoordinator` / `ExploreScreen` / `CategoriesScreen`)**：
  - 新增有界内存缓存协调器 `UiFeedCacheCoordinator`（探索首屏与分类房间首屏 `90s` TTL + 并发单飞合并 + 读取时动态叠加最新关注/置顶态，分类树 `10m` TTL，`onTrimMemory` 与账号登录/登出 Epoch 自动精准失效）及 `CategoriesScreen` `rememberSaveable` 子分类状态保持——从直播间返回列表页实现 **`0 ms` 瞬时恢复与 `0` 字节重复网络消耗**（消除此前 10 秒内进出抖音直播间重复下载 3 次 `1.10 MB` JSON 的流量与发热浪费；手动下拉刷新始终穿透缓存强制拉新）。
  - 关注列表刷新支持并发请求单飞合并与 `25s` 自动刷新最小冷却间隔（消除冷启动 2 秒内双刷与每次退房必全量重刷）；`GithubReleaseUpdater` 增加 `60s` 内存缓存（消除启动阶段 11 秒内重复请求 3 次 `/releases/latest`）；B 站冷启动共享 `20s` `/x/web-interface/nav` 缓存（WBI 签名与登录态巡检合二为一，遇到 `-101` 异常即时失效）。
  - **进房并发起播加速 (`openLiveRoom`)**：携带列表卡片进入直播间时，流地址解析、弹幕连接与 `getRoomDetail` 房间详情刷新改为**三路并发执行**，首帧出画再快 `300～1000 ms`，并修复同会话快速停启弹幕的 `DanmakuClient` 竞态；`PlatformSessionCoordinator` 单平台后台验活增加 `10s` 超时上限（超时自动收敛为零误杀 `TransientError`，消除 `passport/token/beat/v2/` 44.5 秒挂起）。
- **吞吐量与渲染层感知的智能 `StallWatchdog`、50M 原画缓冲扩容、斗鱼封面降档与弹幕单次握手 (`StreamPlayerController` / `NetworkClientFactory` / `DouyuDanmakuClient`)**：
  - `StreamPlayerController` 起播缓冲提升至 `500 ms`、目标缓冲池扩容至 `32 MiB`（从容承载虎牙 `原画 · 蓝光50M` 峰值码率）；`STATE_BUFFERING` 卡顿看门狗新增实时网络吞吐感知——断流死连接保持 `2.0s` 极速自愈重连，而正在高速回填缓冲区的正常高码率流自动获得 `4.5s` 宽限期以等待下一 IDR 关键帧，消除起播 10 秒左右误杀健康连接导致的黑屏重连。
  - `frozen_frame` 冻帧看门狗新增有效渲染 `Surface` 校验与 `onSurfaceSizeChanged` 自动唤醒（消除切入后台销毁 `Surface` 瞬间误触发 `frozen_frame_2000ms` 重载，同时保障 `CONTAIN`/`COVER` 画幅切换与后台听播回前台后冻帧保护 100% 存活）。
  - `NetworkClientFactory.normalizeImageUrl` 在列表卡片宽度（`<= 720px`）下自动将斗鱼 `douyucdn.cn` 原图 `/dy1` 降档为官方中尺寸缩略图 `/dy2`（解决移动网络下 `/dy1` 高达 13 秒的封面加载延迟）；`DouyuDanmakuClient` 严格在收到 `loginres` 后发送 `joingroup` 入组确认，消除部分斗鱼弹幕代理节点进房 4 秒内断连重握两次的问题。
- **诊断日志签名全脱敏与 HLS 分片磁盘日志采样限流 (`LogSanitizer` / `DiagnosticHttpInterceptor`)**：
  - `LogSanitizer` 补齐 `wsAuth`、`dna`、`x-signature`、`Policy`、`Signature`、`Key-Pair-Id`、`hdnts`、`hyau` 流鉴权参数脱敏，并将 `>= 48` 字符的 HLS 签名路径令牌（`/playlist/<blob>.m3u8`、`/segment/<blob>.ts`）压缩为 `<前8位>...***`，杜绝长令牌泄露与单行 1.2KB 日志膨胀。
  - `DiagnosticHttpInterceptor` 对同域名正常快速（`< 1.5s`、`2xx`）的稳态 HLS `.m3u8` 轮询与 `.ts`/`.m4s` 媒体分片启用 `30s` 周期采样汇总（输出 `, +N similar suppressed`），同时对首包、`.flv` 长流、全部 API 请求、慢请求（`>= 1.5s`）及一切 HTTP/网络异常保持 100% 逐条完整记录，大幅降低长时间观看 HLS 直播的闪存写入与日志滚转覆盖。

---

## [1.2.1] - 2026-12-15 — 边看边录零重复拉流连接复用、双倍带宽消除与暂停/来电无缝兜底续录版 (Zero-Duplicate-Connection Shared-Stream Recording & Bandwidth Halving Release)

### 优化与新增 (Improved & Added)
- **边看边录零重复拉流架构：直接复用正在观看的直播流进行落盘录制 (`core/platform/LiveStreamTap.kt` / `player/` / `recorder/`)**：
  - **彻底消除第 2 条拉流连接与双倍带宽消耗**：此前边看边录会由 `LiveStreamRecorder` 额外发起第 2 条独立 HTTP 拉流连接（如观看虎牙 20M/50M 原画时总下行流量翻倍至 40M/100M，加剧弱网卡顿与手机基带/Wi-Fi 发热）。现 `StreamPlayerController` 原生实现 `LiveStreamTapProvider` 流分流契约，录制器直接零阻塞订阅播放器当前活跃连接——**边看边录期间额外拉流连接数降为 `0`（总下行网络带宽立减 `50%`），实测虎牙高码率原画边看边录净增 JVM 堆内存开销由 `+2.20 MiB` 降至仅 `+0.12 MiB`（下降 `94.5%`）**；未开启录制时保持 100% 零拷贝、零锁、零额外分配直通。
  - **HTTP-FLV 中途随时开录 `0 ms` 关键帧对齐与零拷贝时间戳重基 (`FlvTagSplicer` / `FlvRecordingMuxer`)**：
    - `FlvTagSplicer` 以 `@Volatile` 无锁快照实时缓存修正后的 13 字节 FLV 文件头（含虎牙腾讯云 `0x01 -> 0x05` 音视频轨修正）、最新 `onMetaData` 脚本帧及 `AVC/HEVC/AV1` 视频与 `AAC` 音频解码配置序列头（`attachFlvTap` 采用 Dekker 先发布监听后快照顺序，杜绝首段序列头并发漏采）。
    - 用户在观看任意时长后点击「录制」，`FlvRecordingMuxer` 无需重连即可从内存引导头补齐容器与编解码配置，自动跳过非关键 P/B 帧，在命中首个 IDR 关键帧时将文件时间轴重基至 **`00:00.000`**，并通过 11 字节栈上头部暂存区零拷贝写出原始音视频净荷（绝不原地篡改播放器共享 `FlvTag.raw` 缓冲区）。
    - **画质/线路切换与 2 秒卡顿自愈无缝单文件续接**：录制期间切换 CDN 线路、切换清晰度或触发 2 秒卡顿重连时，自动感知 `sourceGeneration` 演进并在下一关键帧处完成同纪元 GOP 重叠去重、跨纪元单调时间轴重基及变更 `SPS/PPS` 序列头与带内（In-Band）NALU 注入，全程不断录、不拆碎文件。
  - **HLS (`.m3u8` MPEG-TS / CMAF fMP4 `#EXT-X-MAP` / Apple LL-HLS `#EXT-X-PART`) 零额外请求分片复用 (`HlsStreamTapHub` / `TeeingHlsDataSource` / `HlsSegmentTracker`)**：
    - `TeeingHlsDataSource` 在 ExoPlayer 读取播放列表与 `#EXT-X-MAP` 初始化分片（`ftyp+moov`）时建立有界内存索引与初始化头缓存（最多 2 份 `<= 2 MiB`），中途开启 fMP4 HLS 录制时直接从内存写出 `init.mp4` 并按 `64 KiB` 内存页汇聚已完整到达 `RESULT_END_OF_INPUT` 的媒体分片或低延迟 `#EXT-X-PART` 子分片（自动过滤网络中断半包与 Media3 `DataSpec.subrange` 断点续传残片，严格隔离同路径不同 Query 参数分片），实现 **`0` 次额外 `.m3u8` 轮询与 `0` 次重复分片下载**。
  - **零阻塞有界背压队列与暂停 / 来电通话无缝独立兜底续录 (`SharedStreamTapQueues` / `LiveStreamRecorder` / `RealStreamUiBridge`)**：
    - 播放器 `Loader` 线程与磁盘 `Dispatchers.IO` 写入协程之间通过原子字节预算队列解耦（FLV 上限 `16 MiB` / `1024` 帧，HLS 上限 `32 MiB`；控制帧与序列头永不丢弃，极端存储卡顿溢出时绝不阻塞播放器解码并在恢复后自动重锁关键帧防花屏）。
    - 当录制途中用户手动暂停画面或接听来电触发 `AudioFocus` 暂挂导致播放器停止拉流时，录制器自动启动临时独立拉流桥接至**同一录像文件**（严格保持 FLV 时间轴与 LL-HLS 分片序号单调递增）；通话结束或恢复播放瞬间立即关闭独立连接并重放新序列头无缝切回播放器单流复用模式；退出直播间前通过 `prepareStop()` 同步置位停止意图，确保退房 `0` 误触发兜底连接并完整保存录像。

---

## [1.2.0] - 2026-12-15 — 全新接入 Twitch & Kick 免登录全功能支持、不封顶多编码最高原画解锁与 6.3MB 七合一聚合架构版 (Twitch & Kick Login-Free Full Support, Uncapped Source Quality & Seven-Platform Expansion Release)

### 新增 (Added)
- **全新接入 Twitch (`Platform.TWITCH`)，100% 免登录全功能协议栈与不封顶多编码最高原画支持 (`platform/twitch/`)**：
  - **免 `Client-Integrity` 双公开 `Client-Id` GraphQL 容错引擎 (`TwitchExtractor`)**：主选 WebTV 公开凭证并支持 Android 凭证自动回退，无需任何账号登录或 OAuth Token 即可完整畅享热门直播分页、Top 60 热门品类与分区房间、中英文无状态 `searchFor` 搜索与频道详情（区分 `LIVE` / `REPLAY` 轮播 / `OFFLINE`）。
  - **零前贴片干扰与 `usher/v2` 不封顶最高原画解析 (`TwitchHlsMasterParser`)**：采用 `playerType="popout"`（级联回退 `"embed"` 与 PersistedQuery）获取免 30 秒前贴片插播的全码率播放令牌；对接 `/api/v2/channel/hls/{login}.m3u8` 开启 `allow_source=true`、`supported_codecs=av1,h265,h264` 与 `multigroup_video=true`（兼容 CMAF fMP4 `#EXT-X-MAP` 与 MPEG-TS 双封装）；内置零硬编码分辨率上限的 RFC 8216 多轨排序器，严格按 `横屏视频轨 > 像素面积 (4K 2160p60 > 2K 1440p60 > 1080p120/60 原画 > 900p60 > 720p60...) > 帧率 > Source 原画标志 > 硬解友好编码 > 码率 > 竖屏双流 (Dual-Format) > 仅音频` 排列，首帧直锁物理最高原画且默认绝不误选竖屏轨或纯音频轨。
  - **匿名 `justinfan` IRCv3 WebSocket 实时彩色弹幕 (`TwitchDanmakuClient` / `TwitchIrcCodec`)**：免登录直连 `wss://irc-ws.chat.twitch.tv:443`，支持单帧多行拆分、IRCv3 标签反转义、`#RRGGBB` 用户名颜色、Cheer `Bits` 与 `USERNOTICE` 订阅醒目留言（`SUPER_CHAT`）及实时在线人数轮询。
- **全新接入 Kick (`Platform.KICK`)，100% 免登录 AWS IVS 无损原画与 2026 动态协商 Pusher 弹幕 (`platform/kick/`)**：
  - **全量发现、两级品类与免 Key 聚合搜索 (`KickExtractor`)**：支持 `web.kick.com/api/v1/livestreams` Base64Url 游标分页 + `/stream/livestreams/all` 双通道容错、6 大父分类与 Top 64 热门子分类组装、`search.kick.com/api/v1/search/enriched` 直播与频道聚合去重搜索（全兼容 4 类头像字段与无直播封面自动合成实时缩略图）及 `_ -> -` 频道 `slug` 404 自动回退。
  - **AWS IVS 无损 `chunked` Source 原画不封顶解析 (`KickHlsParser`)**：解析 `/api/v2/channels/{slug}` 签发的 ES384 JWT Master `.m3u8`，自动剥离 `VIDEO="audio_only"` 与 10 轨 `AUTOSELECT` AI 字幕干扰，按无上限像素面积 + 帧率 + `VIDEO=="chunked"` 排序直连最高 9Mbps+ `High@L5.1` 原始推流子播放列表（原生兼容 1080p60 / 1440p60 2K / 2160p60 4K 等任意高规格推流）。
  - **2026 动态密钥协商 Pusher WebSocket 弹幕 (`KickDanmakuClient`)**：攻克旧版硬编码 Pusher Key 4001 失效问题，对接 `POST /api/v1/realtime/connection` 动态协商并缓存活跃 `(app_key, cluster)`（遇 `4001` 密钥轮换毫秒级自动重协商自愈），支持双层 JSON 解包、`#RRGGBB` 身份色、`[emote:id:name]` 表情可读化清洗与连续刷屏折叠。
- **七大平台免登录极简分流、高对比度自适应主题与跨会话 HLS 录像加固 (`core/` / `ui/` / `player/` / `recorder/`)**：
  - **免登录平台零打扰界面精简**：因 Twitch 与 Kick 免登录即可 100% 使用全部功能与物理最高原画，`Platform` 新增 `supportsAccountLogin = false` 标识——在「我的 -> 平台账号登录」卡片、启动/前台会话巡检、搜索页与直播间内**彻底隐藏 Twitch 与 Kick 的冗余登录入口与过期提示**，保持界面极致清爽。
  - **Kick 荧光绿浅/暗双主题高对比度适配与直达生态**：新增 `adaptiveBrandColor()`（浅色主题自动切换深翠绿 `#158800` 达 4.75:1 WCAG AA 对比度，暗黑/AMOLED 保留标志性荧光绿 `#53FC18`）与 `onBrandContentColor()`（荧光绿实心按钮配深森黑文字达 13.7:1 对比度）、360dp 窄屏发现页顶栏自适应徽章、全列表大小写无关关注去重，以及 `twitch.tv/*`、`player.twitch.tv/?channel=*`、`kick.com/*`、`twitch <频道>`、`kick <频道>` 链接直达与系统 Deep-Link；**汇聚海内外七大直播平台后正式签名 Universal Release APK 体积仅 `6.32 MiB`**。
  - **跨国聚合超时隔离与 HLS 跨会话录像不断流**：`LivePlatformRegistry` 单平台聚合与搜索增加 6 秒超时隔离（任一海内外平台网络不通绝不拖慢其余平台首屏）；`NetworkClientFactory` 将 `ttvnw.net` 与 `live-video.net` 明确路由至 HTTP/2 多路复用通道；修复音画分离双轨 HLS 实时码率减半问题，并为 `LiveStreamRecorder` 新增 HLS 跨会话续期 `#EXT-X-MEDIA-SEQUENCE` 归零自动重置与 16 槽位分片路径环形去重，以及 `LogSanitizer.sanitize()` 异常栈流签名 URL 幂等脱敏。

---

## [1.1.2] - 2026-12-15 — 五大平台登录凭证自动静默续期、零误判失效检测与全链路过期提醒热升级版 (Five-Platform Session Auto-Renewal, Zero-False-Positive Expiry Detection & Hot-Upgrade Release)

### 新增 (Added)
- **五大平台官方协议级 Cookie 与登录会话自动静默续期 (`platform/*` / `PlatformSessionCoordinator`)**：
  - **哔哩哔哩 (`BilibiliExtractor` / `BilibiliCookieHelper` / `BilibiliSigner`)**：扫码与导入支持保存持久刷新令牌 `ac_time_value`（`refresh_token`）及 `SESSDATA` 本地过期时间戳预检，出站 HTTP/WebSocket 请求头 100% 自动剥离内部刷新凭证防外泄；实现官方 5 步纯 JVM **RSA-OAEP (`SHA-256` + 显式 `MGF1ParameterSpec.SHA256`) `CorrespondPath` -> `cookie/refresh` -> `confirm/refresh` 自动换发新 `SESSDATA`/`bili_jct`**，并配备 `HmacSHA256` `GenWebTicket` 自动轮换 `bili_ticket`。
  - **虎牙直播 (`HuyaExtractor` / `HuyaQrLoginClient`)**：对接 `l.huya.com` 官方 `HuyaLogin.checkLogin` 权威验活（精准识别异地踢下线与改密 `isChanged`），活跃期通过 `udblgn.huya.com/web/cookieExchange`（`uri=70015`）滚动续期 `Set-Cookie`，短期会话过期后自动凭借 `udb_cred` 调用 `web/credLogin`（`uri=70017`）静默复活重签 `udb_biztoken` 并二次复验；剔除 `AUTH_PROOF_KEYS` 中的纯昵称字段 `udb_n` 根治假阳性。
  - **斗鱼直播 (`DouyuExtractor` / `DouyuCookieSanitizer`)**：修复扫码落盘前提前裁剪导致长效 SSO 凭证 `LTP0` 与昵称丢失的问题（持久化保留全重定向链完整 Cookie，仅在 H5 拉流出口净化为 4 键请求头）；支持本地 JWT `exp` 12 小时临期预警与过期内联快速续期，自动调用 `passport.douyu.com` `safeAuth` 静默换取全新 `acf_auth` + `acf_jwt_token` 并联动刷新签名缓存，配合 `follow/specialHeadList` 识别服务端主动吊销令牌。
  - **抖音直播 (`DouyinQrLoginClient` / `DouyinCookieHelper` / `DouyinExtractor`)**：新增 `sid_guard` 明文签发时间 + TTL 本地秒级硬过期预检与持久化瞬态 `__ac_nonce` 清洗；通过 `live.douyin.com/webcast/user/me/` 在线验活并调用 ByteDance Passport 官方心跳 `passport/token/beat/v2/` 吸收滑动续期 `Set-Cookie`、按 7 天周期自动轮换老化 `ttwid`；遇 `20003` 未登录响应时执行 `beat/v2` (`401`) / `www` `account/info/v2` (`13`) 双接口交叉确认，彻底规避风控限流误判。
  - **快手直播 (`KuaishouExtractor` / `KuaishouCookieHelper` / `KuaishouDanmakuClient`)**：采用零 HTML SSR、零 `sig4`、零频控的官方 `POST /live_api/baseuser/userinfo` 校验直播会话并同步展示账号昵称；当短期 `kuaishou.live.web_st` 过期（`6001` / `109`）或内置 WebView 早关仅捕获 `passToken` 时，自动在隔离副本上通过 `id.kuaishou.com/pass/kuaishou/login/passToken` + 双跳不跟随首页的 `/rest/infra/sts` **零感换取全新 `kuaishou.live.web_st` 与 `kuaishou.live.web_ph`**，仅在主令牌返回 `100110000` 时判定彻底过期。
- **零后台轮询的四时机登录健康度巡检、事务级 CAS 防串号与零误杀机制 (`AppPreferencesRepository` / `PlatformSessionCoordinator` / `RealStreamUiBridge`)**：
  - 新增 `PlatformAuthHealth` 六态健康档案（`NOT_LOGGED_IN` / `UNVERIFIED` / `VERIFYING` / `VALID` / `EXPIRED` / `INVALID_FORMAT`）DataStore 持久化（瞬态 `VERIFYING` 仅内存展示不落盘，防止强退重启卡死；旧版升级存量 Cookie 自动纳入首轮巡检），所有自动续期回写与健康度落盘均绑定 `expectedCookie` 事务级 CAS 校验，杜绝退出登录“诈尸”或切号信息残留。
  - **零误杀保护铁律**：飞行模式、DNS 超时、HTTP 5xx 或平台风控限流统一收敛为 `TransientError`，严禁将已验证的 `VALID` 账号误降级为 `EXPIRED`。
  - **零定时器事件驱动**：仅在①冷启动延迟 2.5 秒、②切回前台（满 30 分钟冷却或距过期不足 15 分钟）、③观看/搜索/弹幕触发游客降级（单平台 60 秒防抖被动上报）及④设置页手动点击「立即检测」四个离散时机运行，0% 后台空转耗电；已确认 `EXPIRED` 的平台进房直走游客快速旁路，省去必败鉴权请求延迟。
- **全链路 Material 3 Expressive 登录状态可视化与直播间免退房原地热升级 (`ui/`)**：
  - **底栏/侧栏角标与「我的」账号中心 (`PureStreamRootApp` / `ProfileSettingsScreen`)**：任一平台凭证过期时在「我的」导航图标点亮醒目错误红点角标；「平台账号登录」卡片新增右上角 **`「立即检测」`** 一键巡检续期按钮、顶部聚合过期告警横幅，以及单平台账号昵称/UID、上次校验相对时间、**`「已自动续期」`** 标签与高亮 **`「重新登录」`** 引导（彻底告别此前仅凭非空字符串常驻显示绿字「已登录」的盲区）。
  - **直播间与清晰度面板原地重登热升级 (`LiveRoomScreen` / `LiveRoomSheets` / `SearchAndDirectJumpScreen`)**：严守全屏沉浸与画中画（PiP）**0 订阅 / 0.0 次每秒重组**与 3.5 秒 LTPO 60Hz 降频红线，仅在竖屏/双栏非全屏主播栏下方（可关闭轻提示条）及打开「切换清晰度」面板时提示“登录已过期，当前为游客画质”，支持直播间内一键拉起登录并在成功后**自动重载原画/4K 高码率流与实名弹幕**；同步修复斗鱼/虎牙/快手 WebView 登录早关判定并补齐 URL `?csrf=` / `qrcode_key` / `hexsign` 诊断日志脱敏。

---

## [1.1.1] - 2026-12-15 — 抖音手机端免扫码直登适配、防钓鱼相册扫码拦截引导与官方扫码状态机加固版 (Douyin Single-Phone Direct Login & QR State Machine Hardening Release)

### 修复与优化 (Fixed & Improved)
- **解决手机端单机登录抖音触发“该抖音二维码用于登录，为保障安全，请使用抖音扫一扫进行扫码”无法完成登录的问题 (`PlatformLoginSheet` / `RealStreamUiBridge`)**：
  - **根因对齐与交互优化**：抖音客户端与 `douyin_scan_code_login` 服务端（`error_code=2166`）强制校验物理摄像头实时取景源，严禁通过本机截屏后从相册选图识别或外部 `snssdk1128://webview` 协议拉起确认页。现手机端（`< 600dp`）打开抖音登录时默认直达**本机免扫码网页直登模式**（平板/大屏仍默认展示跨设备扫码），并在抖音「扫码登录」页提供清晰的防钓鱼限制说明卡片、**一键切换「本机免扫码 · 验证码 / 密码登录」按钮**、未扫码 60 秒过期无感自动换码以及切回前台即时轮询机制。
  - **切换抖音 7.7KB 官方独立轻量 H5 登录页与 SPA 登录态自动保存**：将抖音内置网页登录地址由重型直播首页（`live.douyin.com`）升级为官方独立轻量通行证页 `https://www.douyin.com/login_page?service=https%3A%2F%2Flive.douyin.com%2F`（`aid=6383`，零 `<video>` 后台视频流抢占解码器、零唤端遮罩，配合移动端 Android UA 原生渲染 1:1 手机比例的短信验证码 / 密码登录表单）；禁用 WebView 模式下的底部抽屉拖拽手势并向父容器声明触控独占，确保拼图滑块验证码横向拖动零冲突；新增 1.2 秒内存级 SPA Cookie 变更指纹嗅探，新会话登录成功后 **1 秒内自动提取、补齐 `ttwid` 与昵称并保存关闭**（同时保护已登录状态下的切换账号场景不被旧会话误关）。
- **加固抖音官方纯 HTTP 扫码状态机与跨 UA 搜索签名 (`DouyinQrLoginClient` / `DouyinCookieHelper` / `DouyinExtractor`)**：
  - 修复 `bd_ticket_guard_client_data` Base64 中 `/` 字符的 `%2F` 百分号编码对齐，新增服务端 `expire_time`（60 秒未扫码 TTL）精准判定（已扫码待确认阶段不被初次扫码 TTL 误中断），并对 `check_qrconnect` 轮询限流（`error_code=7` / 边缘空包）与 App 二次安全验证门（`error_code=2046` / `verify_center_decision_conf`）保持会话存活续轮询，补充 `/passport/account/info/v2/` 昵称查询回退。
  - `DouyinCookieHelper.buildWwwSearchCookieHeader` 在检测到移动端 WebView 或外部浏览器导入的 `__ac_nonce` 时，零网络开销本地重算与提取器 `DOUYIN_USER_AGENT` 严格匹配的 `__ac_signature`，确保任意渠道登录后的抖音关键词搜索 100% 畅通。

---

## [1.1.0] - 2026-12-15 — 抖音直播 & 快手直播全功能接入、五大平台三种登录方式大一统与 6.1MB 零膨胀架构版 (Douyin & Kuaishou Live Five-Platform Expansion Release)

### 新增 (Added)
- **全新接入抖音直播（`Platform.DOUYIN`），纯 Kotlin 零 JS 全协议栈支持 (`platform/douyin/`)**：
  - **纯算法 `ABogusV2` 与设备指纹自举 (`DouyinCrypto` / `DouyinCookieHelper`)**：零 QuickJS / WebView 背景开销，纯 Kotlin 实现国密 **SM3 (`GB/T 32905-2016`)**、降序 S 盒乘法 RC4 与 `bdms.js v1.0.1.19-fix.01` (`salt="dhzx"`) 签名器，配合 `ttwid.bytedance.com` 80ms 轻量匿名令牌自举与 `__ac_signature` 计算。
  - **全量发现、分区、搜索与防登录墙双通道流解析 (`DouyinExtractor`)**：支持抖音直播八大品类全部分区、热门直播分页、已登录关键词搜索及未登录房间号/分享短链直达；采用 `/webcast/room/web/enter/` 主通道 + **零 Cookie H5 `/webcast/room/reflow/info/` 自动穿透回退**（攻克部分房间网页端 `enter_mode=1` 强制登录墙及 19 位场次 ID 解析），自动识别并剔除游客模式虚标重复原画（按 `unique_id` 档位后缀升序去重），并对 AVC（FLV 低延迟优先 + HLS 备线）与 HEVC（自动路由 HLS `.m3u8` 规避 Media3 `FlvExtractor` `codecId=12` 限制）智能分流。
  - **40 行纯算法 WebSocket 签名与 Protobuf 实时弹幕 (`DouyinDanmakuClient` / `DouyinDanmakuCodec`)**：摒弃 630KB `webmssdk.js`，以 40 行双 MD5 + 单字节 RC4 生成 WebSocket `signature`，接入 2026 活跃 `webcast5/webcast3` 集群（自动剔除 TLS 失效的 `webcast100` 节点），支持 `PushFrame` GZIP 有界解压、`needAck` 毫秒级 `ack` 回执、10 秒 `hb` 心跳、`rtfContent` 富文本表情回退及 `RoomUserSeqMessage` 真实在线人数（`total` 字段）实时同步。
  - **抖音三种登录方式全覆盖 (`DouyinQrLoginClient` / `PlatformLoginSheet`)**：原生对接 `login.douyin.com` 官方纯 HTTP 扫码协议（临时 NIST P-256 `secp256r1` 票据卫士公钥 + UTC 正午 HMAC `x-tt-passport-aid-sign` + 多跳安全 Cookie 收割），同步提供桌面级内置 WebView 网页登录自动提取与手动 Cookie 导入。
- **全新接入快手直播（`Platform.KUAISHOU`），双引擎弹幕与防频控高画质解析 (`platform/kuaishou/`)**：
  - **单次访问防频控访客会话与平衡括号 SSR 解析 (`KuaishouExtractor` / `KuaishouInitialStateParser`)**：公开目录/分区/主播搜索全程免 Cookie 零配额损耗；进入直播间单次请求同步完成流解析与 30 分钟访客 `did` 会话缓存（附 1.2 秒 SSR 请求节流器，彻底杜绝并发刷新触发 `errorType=2`「请求过快」频控）；内置引号感知平衡括号词法器精准提取 `window.__INITIAL_STATE__`（仅在字符串外部替换裸 `undefined`，保留含分号标题与 URL），并支持 `gameboard` 与 `non-gameboard`（`cursor` 游标无重复翻页）全部分区及 `search/author` + 已登录 `search/liveStream` 并发检索。
  - **最高 8Mbps「蓝光 质臻」H.264 多 CDN 选路与网宿 HLS 修复**：解析腾讯、阿里、华为、网宿、百度多 CDN H.264 FLV 线路及 HLS 备用线路（自动过滤非标 `codecId=12` HEVC FLV，自动剥离快手 SSR 拼接在 `&sidc=` 尾部的畸形 `tsc=origin` 参数根治网宿 HLS HTTP 403，并过滤网宿 `wsTime` 签发时间戳防止播放与录像误触发循环续期）。
  - **WebSocket Protobuf（含 AES-128-CBC 解密）+ 移动端增量 Feed 双引擎弹幕 (`KuaishouDanmakuClient` / `KuaishouDanmakuCodec`)**：已登录态优先连接快手 WebSocket 二进制通道（完整支持 `NONE`、`GZIP` 及 2026 线上 `AES-128-CBC` `compressionType=3` 载荷解密与 `SC_FEED_PUSH` / `SC_WEB_COMMENT_FEED`）；未登录访客或风控环境下**零感知自动回退至移动端增量 HTTP Feed (`livev.m.chenzhongtech.com` / `m.gifshow.com`)**，支持三层嵌套 JSON 字符串解包与 256 槽位环形去重，确保免登录同样畅享实时弹幕与在线人数。
  - **快手三种登录方式全覆盖 (`KuaishouQrLoginClient` / `PlatformLoginSheet`)**：原生实现 `id.kuaishou.com` 官方扫码登录（内置 4 秒独立长轮询超时切片将服务端阻塞优雅映射为等待扫码/待确认状态，确认后自动完成 `qr/callback` 与双跳 `/rest/infra/sts` 跨站凭证签发），同步提供桌面级内置 WebView 网页登录自动提取与手动 Cookie 导入。
- **零第三方依赖二进制 Protobuf 编解码器与五平台直达生态 (`ProtoWireCodec` / `LiveModels` / `ui/`)**：
  - 新增 `core/proto/ProtoWireCodec`（零反射、零拷贝子切片 `readSlice()`、长度字段前置边界校验防 OOM 与 8MB GZIP 炸弹保护），在不引入任何第三方 Protobuf 运行库的前提下同时支撑抖音与快手高速弹幕解包，**新增两大完整直播平台后正式签名 Release APK 体积仅 `6.10 MiB`（较 `v1.0.5` 仅增加 `176 KB`）**。
  - `RoomInputParser`、`SearchAndDirectJumpScreen` 与 `AndroidManifest.xml` 全面支持粘贴抖音/快手 App 完整中文分享口令、短链（`v.douyin.com/*`、`v.kuaishou.com/*`、`iesdouyin.com/share/live/*`、`m.gifshow.com/fw/live/*`）及前缀快捷指令（`抖音 <房间号>`、`快手 <ID>`）一键直达，修复短链进房后屏幕旋转防重载匹配、大小写无关主播 ID 关注去重，并扩展 `LogSanitizer` 完整脱敏抖音/快手全系登录凭证与流签名参数。

---

## [1.0.5] - 2026-12-15 — 虎牙腾讯云原画无声根治、五秒均值真实码率/网速顶栏、全面屏手势防误触与竖屏弹幕回底增强版 (TX 20M Audio Fix, 5s Real Bitrate/Speed HUD & Gesture Guard Release)

### 新增 (Added)
- **顶栏 5 秒均值真实码率与实时接收网速监测 (`StreamPlayerController` / `RealStreamUiBridge` / `LiveRoomScreen`)**：
  - 在直播间顶栏（与 `时间`、`硬解`、`录像` 同一栏；竖屏/双栏自适应双行右对齐排布，不挤压 360dp 小屏房间标题）新增 **5 秒滑动平均真实码率与网速胶囊**（如 `码率 18.6 Mbps · 网速 2.35 MB/s`，首帧后 `1.5s` 快速预热，随后严格**每 5 秒刷新一次平均值**）。
  - **真实网速**：基于 HTTP-FLV Socket 底层读取钩子与 HLS `TransferListener` 统计直播流实际网络接收吞吐量（`MB/s` / `KB/s`）。
  - **真实画面码率**：结合解封装音视频净荷数据量（`FlvTelemetryCounters` 单帧净荷 / HLS `DATA_TYPE_MEDIA` 分片净荷与媒体时长）与 `VideoFrameMetadataListener` 实际渲染画面帧率及 PTS 媒体时长联合计算（`单帧净荷 × 实际渲染帧率 × 8`），既不受 CDN 首包突发预缓冲与 `1.04x` 追帧倍速虚高影响，又能在画面停帧时即时归零真实反映画质。
  - 状态流与全局 `LiveRoomUiState` 彻底解耦，仅由控制栏展开态叶子组件 `BoundStreamTelemetryPill` 按需订阅，全屏沉浸隐藏与画中画（PiP）模式下保持 **0.0 次/秒重组与零定时器唤醒**。

### 修复 (Fixed)
- **彻底根治虎牙腾讯云（`tx.flv.huya.com`）及部分火山节点原画 20M 无声音的问题 (`FlvTagSplicer` / `SeamlessFlvRenewalDataSource` / `LiveStreamRecorder`)**：
  - **根因**：虎牙腾讯云等边缘节点在直推原画 HTTP-FLV 流的 9 字节文件头第 5 字节下发 `flags = 0x01`（漏标 `0x04` 音频标志位），但紧随其后正常下发 `AAC Sequence Header`（`0xAF 0x00 0x12 0x10`）与 AAC 音频帧；Media3 原生 `FlvExtractor.readFlvHeader()` 仅凭第 5 字节未置 `0x04` 即跳过创建 `AudioTagPayloadReader` 并调用 `endTracks()`，导致后续所有音频 Tag 被永久静默丢弃（刷新、重进或暂停恢复均无效）。
  - **修复**：在 `FlvTagSplicer` 首段输出文件头前对非 `0x05` 头部执行零延迟音视频轨自适应探测（在首个网络块约前 570 字节检出 `TAG_AUDIO` 后即时将第 5 字节修正为 `0x05`，同时通过 8 帧单轨放行兜底确保纯视频监控/静音流不挂起，2MB 探测上限兼容 20M 超大 IDR 关键帧），同步保证在线播放与 `.flv` 直播录像音画完整。
- **修复全面屏下拉通知栏与上滑回桌面误触调节屏幕亮度/媒体音量的问题 (`LiveRoomScreen`)**：
  - 新增 `PlayerGestureGuard`，结合 `WindowInsets.systemBarsIgnoringVisibility` 与 `WindowInsets.systemGestures` 对初始触点（`awaitFirstDown`）划定顶部通知栏、底部回桌面手势条及左右侧滑返回安全禁区（横屏全屏顶/底 `>= 48.dp`、左右 `>= 28.dp`；竖屏内嵌顶 `28.dp`、底 `24.dp`、左右 `>= 24.dp`）。
  - 增加 `1.5x` 垂直角度主导锁定与多指触控即刻中止机制，并在系统手势接管下发 `MotionEvent.ACTION_CANCEL` 时自动将窗口亮度（含 `-1f` 系统自动亮度态）与媒体音量无损回滚至手势前原值。
- **修复竖屏/双栏聊天区手动点击回到底部及弹幕自动滚动失效的问题 (`LiveRoomScreen`)**：
  - 改用 `listState.interactionSource.collectIsDraggedAsState()` 精准区分真实手指拖拽与程序化滚底动画（消除此前点击回底触发 `isScrollInProgress` 反向将 `isPinnedToBottom` 误置回 `false` 的竞态，同时保留快速上滑浏览历史弹幕的惯性滑动）。
  - 只要离开底部（即使暂无新未读弹幕 `unreadCount == 0`）均常驻显示 `↓ 回到底部 · 自动滚动` / `↓ N 条新弹幕 · 回到底部` 悬浮胶囊，点击后跨长列表分段瞬跳 + 平滑回底并自动对齐动画期间新增弹幕，100% 恢复自动滚动。
- **修复 URL 密集型诊断日志上传 `paste.debian.net` 触发 HTTP 500 反垃圾拦截及 B 站 `gotcha104` 冷流首连挂起 (`DebianPasteUploader` / `BilibiliExtractor`)**：
  - `DebianPasteUploader` 触发反垃圾重试时同步脱敏协议头与域名点号（`hxxps://mp[.]huya[.]com/...`）并保留完整路径与查询参数，实网验证高密度 HTTP 日志一键上传成功返回 HTTP `200`。
  - `BilibiliExtractor` 微调 `d1--cn-gotcha*b` 主干镜像 FLV 评分使其优先于 `d1--cn-gotcha104` HLS TS，消除部分房间 HLS TS 冷流首连 6 秒超时才切回 FLV 的等待。

---

## [1.0.4] - 2026-12-15 — HWC 零拷贝降温、预烘焙精灵弹幕、双协议低延迟追帧、多平台真原画与 5.9MB 极致瘦身版 (Thermal, Low-Latency, Sprite Danmaku & Picture Quality Overhaul)

### 性能、画质、低延迟与手机降温深度优化 (Performance, Picture Quality, Anti-Lag & Thermal Engineering)
- **视频渲染层升级为 `SurfaceView` HWC 硬件直通叠加层 + `movableContentOf` 跨形态零黑屏迁移 (`LiveVideoSurface` / `StreamPlayerController` / `LiveRoomScreen`)**：
  - 常规比例（`CONTAIN`、`FILL`、`16:9`、`4:3`）默认切回 **`SurfaceView` 硬件合成器（HWC）零 GPU 拷贝直通扫描**，直接调用 SoC 显示引擎硬件多相缩放器提升放大锐度与色彩还原，降低 **15%–25% 持续 GPU/DDR 带宽发热**，并在息屏后台听播（`backgroundPlay = true`）时自动销毁 Surface 停止无意义的视频硬解；仅在 `COVER`（铺满裁剪）模式下无缝切换至 `TextureView(isOpaque = true)` 防止跨容器溢出，配合 `stop()` 主线程同步 `View.GONE` 消隐与首帧纯黑快门遮罩保持 **100% 退场零残影**。
  - 使用 `movableContentOf` 跨竖屏、双栏、横屏全屏与画中画（PiP，附 `sourceRectHint` 平滑几何缩放）原地复用同一视频视图与飞行弹幕舞台，切换全屏/小窗**零黑屏闪烁、零弹幕丢失**。
- **3 态无闪烁 LTPO 自适应动态刷新率控制 (`MainActivity` / `RealStreamUiBridge` / `DanmakuStage`)**：
  - 全屏沉浸观看 `<= 65fps` 直播且无控制栏交互、弹幕关闭或静止满 `3.5 秒` 时，利用 Android 12–17 无缝帧率集（`alternativeRefreshRates` / `VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS`）无黑屏闪烁地将屏幕回落至 **60Hz / 原生帧率**，显著降低 OLED 面板与显示控制器发热；一旦产生触控交互或新弹幕入场，**0 毫秒瞬时拉升回 120Hz/144Hz/165Hz** 满帧丝滑渲染。
- **`350ms` 极速首帧、`24 MiB` 有界缓冲与 HLS/FLV 双协议 `1.04x` 锁音高无感追帧 (`StreamPlayerController`)**：
  - 调优 `DefaultLoadControl`（`bufferForPlaybackMs = 350ms`、`bufferForPlaybackAfterRebufferMs = 1200ms`、`targetBufferBytes = 24 MiB`、`0ms` 回退缓冲），进房首帧提速约 450ms 且彻底避免二次缓冲与 2s 看门狗临界碰撞。
  - 同时为 **HLS**（`MediaItem.LiveConfiguration` `4.5s` 目标延迟）与 **HTTP-FLV**（3 次连续采样 `>= 6.5s` 且距上次缓冲满 `5s` 冷静期后启动 `1.04x` Sonic 锁音高无感加速，回落至 `<= 3.0s` 恢复 `1.0x`，遇 `< 2.5s` / 缓冲 / 285s 原地无缝拼接时 **0ms 瞬时复位 `1.0x`**）配备智能追直播边沿控制器，长时观看不累积延迟、音画与实时弹幕保持同步。
- **12MB 预烘焙 `ImageBitmap` 精灵纹理弹幕引擎与零分配对象池 (`DanmakuSpriteCache` / `DanmakuLaneAllocator` / `DanmakuStage`)**：
  - 以单实例 `TextPaint` 一次性将圆角对比度描边 + 填充预烘焙为不透明 `ARGB_8888` `ImageBitmap` 精灵纹理（`12 MB` 字节上限 LRU，自动限制 `<= 2048px` 最大 GPU 纹理宽度与 Emoji 代理对安全截断，杜绝同步 `recycle()` 渲染线程崩溃，退房或关闭弹幕即刻清零 **0 字节驻留**），将每帧每条弹幕的 2 次重型 Skia 矢量路径描边简化为 **1 次硬件纹理 Quad Blit**（`"666666"` 等刷屏热词 100% 共享同一 GPU 纹理，高密弹幕 CPU/GPU 负载降低 **60%–75%** 并消除半透明内描边发暗伪影）。
  - 弹幕运动学分配器引入 `192` 槽位 `ActiveBullet` 对象池、满轨 `O(1)` 免测量短路、`450ms` 高压刷屏合并去重，以及仅固定顶部/底部弹幕在屏时的零 120Hz VSYNC 空转休眠。
- **根除高密弹幕下每秒 200+ 次 Compose 重组与 50 次跨进程 Binder IPC，强化内存分级回收与 R8 瘦身 (`RealStreamUiBridge` / `PureStreamApp` / `RollingFileLogger`)**：
  - 将聊天面板消息流独立为 `110ms` 聚合批处理的 `liveChatMessages` 并下沉至仅竖屏/双栏挂载的叶子组件 `BoundLiveChatPanel`（修复满 300 条后自动滚底失效问题），横屏全屏与画中画实现 **0.0 次/秒弹幕重组**，并彻底消除 `MainActivity.setPictureInPictureParams` 的高频跨进程 IPC 风暴。
  - 为 Coil 3 补齐精确缩略图像素尺寸采样（`Precision.INEXACT` + 硬件位图 + B站 `@<w>w.webp` 按需缩图）及 `PureStreamApp.onTrimMemory` 后台显存/空闲连接池分级回收；将 `RollingFileLogger` 改造为无订阅者零 `ArrayList(400)` 分配懒快照；移除无用 `media3-ui`（及传递依赖 `recyclerview`）并精细化 Media3 R8 规则，**正式签名 Universal Release APK 体积由 `8.8 MB` 大幅降至 `5.9 MB`（缩减 32.8%）**。
- **吸纳活跃同类开源项目协议精华与避坑加固 (`BilibiliExtractor` / `HuyaExtractor` / `DouyuExtractor`)**：
  - **哔哩哔哩**：按 `deliveredQn` 精确过滤单编码流（修复 `4K 20000` / `原画PRO 25000` / `杜比 30000` HEVC 真高画质被 1080p AVC 评分反超静默降级的问题），支持登录态自动提权至 `25000 原画PRO`，将 `.szbdyd.com`、裸 IPv4/IPv6、`pcdn`、`xy*x` P2P 节点统一降权（规避误伤骨干网 `p2p_type` 参数陷阱），并支持登录 Cookie 失效/风控时自动无缝回退游客流及 `uid=0` 弹幕鉴权。
  - **虎牙**：支持 `$0..$3` 动态 `fm` 签名模板替换、登录态 WUP 失败自动回退匿名 WUP（规避 `tars_mp` 125 秒断流）、剥离 `-imgplus` 主流与未剥离备流独立匹配 WUP 令牌、去重同主机别名 CDN（如 `AL/AL13`）、剔除无转码房间的虚假码率档位、支持 `LiveStatus.REPLAY` 直播回放 HLS 播放，并将搜索接口切换至 `v=1` 秒回且修正翻页重复前缀。
  - **斗鱼**：默认命中 `scdn*` P2P 节点时自动二次重签驱逐至华为/腾讯/阿里/火山骨干云 CDN，新增 3 段式 JWT 过期校验与登录态 `getH5PlayV1` 异常时的游客高码率回退（避免直接跌落 2Mbps `wxapp` 单线），并支持 `钻粉` 档位标注、`【回放】` 状态识别与桌面端靓号重定向解析。

---

## [1.0.3] - 2026-12-14 — 通话音频焦点无感恢复、Android 16/17 前台后台播放服务与 FLV 帧对齐深度修复版 (Call Resilience, FGS MediaSession & Splicer Alignment Release)

### 新增 (Added)
- **来电/通话音频焦点智能暂挂与挂断即刻追直播边沿 (`StreamPlayerController`)**：
  - 完整接入 Media3 `onPlaybackSuppressionReasonChanged` 与 `onPlayWhenReadyChanged` 状态机：接听电话（`PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS`）期间自动保留音频焦点挂起回调并冻结卡顿看门狗（彻底杜绝通话中途看门狗误触发重连抢占通话音频）。
  - 挂断电话（或手动/后台暂停及系统 cgroup 解冻超过 `4.5 秒`）恢复播放时，自动清空通话前残留在缓冲区的旧画面（0 毫秒陈旧画面回放），直接重签追至最新实时直播边沿，并**保持用户当前选定的画质与首选 CDN 线路（不误计卡顿次数、不误切备用线路）**；拔出有线/蓝牙耳机（`AUDIO_BECOMING_NOISY`）或永久失去音频焦点时自动平稳暂停。
  - 新增 `ConnectivityManager.NetworkCallback` 断网自愈监听：通话/电梯/切网导致临时断网恢复后，若用户处于期望播放态则自动重连恢复直播。
- **Android 16 / 17 (`targetSdk = 37`) 原生 `mediaPlayback` 前台播放服务与系统媒体控制卡片 (`LivePlaybackService` & `MediaSession`)**：
  - 新增 `LivePlaybackService`、`LiveSessionForwardingPlayer` 与 `LivePlaybackServiceController`：当开启「后台持续播放」且直播间处于活跃播放态时，自动维护符合 Android 16/17 规范的 `mediaPlayback` 前台服务与系统锁屏/通知栏 `MediaSession` 直播控制卡片（展示直播间标题、平台与主播名，隐藏无效点播进度条，支持蓝牙耳机与锁屏播放/暂停/关闭），防止息屏或切后台听播被系统 `cgroup` 进程冻结器强杀；暂停、来电暂挂、退房或关闭后台播放开关时立即自动卸载服务零驻留。

### 修复 (Fixed)
- **修复 `FlvTagSplicer` 首段流半包截断导致续流/断网重连及 FLV 录像帧头永久错位卡死的问题 (`FlvTagSplicer` & `LiveStreamRecorder`)**：
  - 首段流（`!continuation`）改为严格按完整 `[11 + dataSize + 4]` FLV Tag 边界对齐输出，彻底根治此前 32KB Socket 半包直写导致切换续流时新关键帧拼入旧 Tag 半截载荷引发 `FlvExtractor.readTagData -> skipFully` 永久失步卡死及 `.flv` 录像文件损坏的缺陷。
  - 新增音视频双轨独立 Sequence Header 追踪与跨 CDN 变更 `AVCDecoderConfigurationRecord`（`SPS/PPS`）带内关键帧前置注入，修复非 AAC 音频帧首字节 `0x00` 误判丢帧、音频超前时 `ts = 0` 重基挤压音频时间戳的问题，并以 `ZeroCopySplicedBuffer` 消除高码率播放时每秒数 MB 的 `ByteArray` 临时分配；同时修复 `LiveStreamRecorder` 并发停止录制时的竞态连接泄漏。
- **修复 `SeamlessFlvRenewalDataSource` 中 `runBlocking` 清除线程中断标志位及主线程切流竞态问题**：
  - 在 `recoverOrRenewUpstream` 捕获中断异常时显式恢复 `Thread.currentThread().interrupt()` 并接入控制器会话代数 `isCancelled` 实时回调，同时修正 `.m3u8` HLS 候选地址过滤条件（`||` -> `&&`），彻底堵死退房或刷新瞬间的残余备线请求。
- **修复弹幕客户端并发竞态、协程域泄漏与后台断网报错刷屏 (`HuyaDanmakuClient` / `BilibiliDanmakuClient` / `RealStreamUiBridge`)**：
  - 修复 `HuyaDanmakuClient` 与 `BilibiliDanmakuClient` 中 `newWebSocket` 与 `activeWebSocket` 赋值的锁外竞态（防止极速 `onOpen` / 4ms `UnknownHostException` 回调丢失导致弹幕假死），并在 `disconnect()` 时销毁 `CoroutineScope` 根除切房协程泄漏。
  - 非画中画切入后台（如接听电话、息屏）时自动优雅挂起弹幕连接，切回前台时 **0ms 零退避瞬时重连**，彻底消除后台 UID 受限期间的 `Software caused connection abort` 与 `UnknownHostException` 报错。
- **消除重复网络请求、优化多平台开流延迟与诊断日志降噪**：
  - 修复已登录斗鱼在 `expire=0` 时仍每 275 秒触发不必要预续期的问题（现仅匿名斗鱼触发 285s/282s 续期）；将虎牙多 CDN WUP 令牌请求改为并发预取（进房拉流握手耗时由 `3~4 × RTT` 降至 `1 × RTT`）并消除预设非原画档位时的二次解析；修复 B 站 1～4 位短真实房间号进房弹幕重复拉取 `getRoomDetail` 的问题。
  - 移除启动时重复触发的第二次 GitHub Release 检查；将每 60 秒的关注列表状态轮询限定为「仅前台且非直播间观看态」运行；在 `DiagnosticHttpInterceptor` 中完整遍历异常因果链识别 `ClosedByInterruptException` / `CancellationException`，并将常规离线/超时网络异常降噪为单行 `W/Http` 告警。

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
