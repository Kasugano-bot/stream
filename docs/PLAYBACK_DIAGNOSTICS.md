# 播放实测与反馈

从 v1.3.1 开始，进入直播间就会在本机记录播放情况。正常退房后打开 **我的 → 运行日志 → 复制播放摘要**，直接粘贴给协助排查的人即可。如果应用意外退出，请先重开一次，让系统有机会补记退出原因。

摘要保留设备型号、Android 和应用版本、时间、平台、网络类型以及播放和电池统计。它省略房间号、直播地址、聊天、账号、IP 和请求头。运行日志按原来的 3 MiB 上限滚动保存。建议在问题发生后及时复制，清空日志也会清空可生成的历史摘要。没有新增自动上传。

需要逐分钟排查时可用 **导出为文件**。文件开头有同一份摘要，后面是详细事件与请求记录，仍可能包含房间号、搜索词和访问时间。请先检查再分享，避免公开粘贴整份日志。

## 怎么测

| 关心的问题 | 建议操作 | 先看哪些字段 |
| --- | --- | --- |
| 日常硬解发热、耗电 | 拔掉充电线，保持同一画质，亮屏正常播放 10 分钟以上。无需切换解码方式。 | `hwMs`、`hwTempMs`、`hwRiseDcPer5Min`、`hwMeasuredMs`、`hwDeviceMw`、`thermalMax` |
| 经常换房时的整体耗电 | 未插电时照常使用，至少两场，总计超过 5 分钟。 | `WatchMixed`、`windowMs`、`runs`、`usedUah`、`deviceMw` |
| 看一小时后还稳不稳 | 在同一个直播间连续观看 65 分钟以上。尽量减少手动暂停和切画质。 | `playMs`、`longestPlayMs`、`rebuffer`、`rebufferMs`、`refresh`、`dropped`、`gaps` |
| Twitch 和 Kick 线路 | 在常用网络下各找一个正在直播的频道，看几分钟。如遇故障，可一并说明是开播慢、卡住还是完全连不上。 | `firstFrameMs`、`listMs`、`segMs`、`slowSeg`、`api{…}`、`cdn{…}` |
| 画中画停止后能否重新播放 | 轻点小窗，选择「停止播放」，确认小窗仍在。再选「开始播放」，检查画面和声音是否恢复。最后关闭小窗，确认播放结束。 | 同一 `run` 的 `WatchEvent`、`view=PIP`、`state` 和 `endReason` |
| 锁屏后听播中断 | 在直播间「更多」打开「只听声音」和「后台播放」。保留日常省电设置，锁屏听 10 分钟以上，解锁后再退房。若听到中断，记下大致时间。 | `offListenMs`、`offAudioAdvanced`、`offAudioFlat`、`offPauseMs`、`offBufferMs`、`offSuppressedMs`、`WatchExit` |

不用特意进行跑分或关掉系统省电功能。记录来自实际播放，网络统计也只读取已有请求。没有观看某个平台时，不会额外连接该平台做诊断。

## 如何看摘要

每次进房对应一个 `run`。摘要优先选择长播、息屏、能耗、异常退出、Twitch 和 Kick，以及近期会话，最多 10 次，总长约 2.8 万字符。每次收录最近一条汇总、可用的网络和功耗记录，以及最近的视频、息屏和当前样本。详细事件在完整日志中按时间排列。

- `-` 代表缺少可靠读数，`0` 代表计数或测量值为零。时长单位为毫秒，`Dc` 的单位为 0.1°C，`Mw` 的单位为 mW。例子中 `riseDc=5` 表示电池温度上升了 0.5°C。
- `WatchSample` 记录播放状态、实际编解码器、显示与电池信息。播放过程中约每分钟采一次，切到后台、亮灭屏或省电状态改变时也会采样。帧率 `renderFps` 和媒体码率 `mediaKbps` 按相邻有效读数之间的时段计算。格式中的 `fmt60` 表示媒体声明帧率，`label60` 来自画质名称，`?` 表示未知。
- v1.3.2 起，`refreshPolicy` 代表应用选择的显示策略。高刷偏好为 `HIGH_120HZ`，静看时自动降频为 `ADAPTIVE_VIDEO_60HZ`，主动关闭高刷为 `SAVER_60HZ`。`viewIdle=1` 表示界面符合静看条件，`movingChat=1` 表示有弹幕动画。判断是否生效时看亮屏前台样本中的 `hz`，它是系统报告的刷新率。息屏时没有可见窗口，保留的策略值无法说明屏幕实际功耗。
- `WatchEvent` 在完整日志中标记准备、播放、暂停、焦点受抑制、缓冲、网络变化和服务事件。配合事件发生时间判断操作先后。
- `WatchSession` 给出同一房间的累计情况。首播、约每 5 分钟、跨整小时、屏幕状态变化、播放器报错和退房时会更新。重复报错的即时快照间隔至少 30 秒。异常中断时最近的分钟样本也保留部分累计值。
- `WatchTrend` 在累计播放至少 12 分钟、有足够连续样本时，比较前段和最近各约 5 分钟。时间相对进房时刻，播放、再缓冲、视频输出、丢帧和音频输出均为**该时段增量**。堆内存和电池温度按起点到终点展示。采样条件出现变化时标 `mixed`。日志轮转后可能只剩最近一段。短期内存升降不能单独证明存在泄漏。

### 硬件解码、发热与耗电

`HW` 和 `SW` 根据实际初始化的解码器判断，识别不了时记为 `VIDEO_UNKNOWN`。独立音频流为 `AUDIO_ONLY`，在原音视频流上停用视频轨为 `VIDEO_DISABLED`。这两种听播时间都分开统计，避免混入硬解数据。

`WatchPower` 按未插电、持续放电、播放场景稳定且不重叠的时间段估算。每段至少 5 分钟。切换解码、暂停、亮灭屏、切网或长时间缺样会重新计时。日常读数允许同一场景下已恢复且合计不超过 2 秒的短缓冲，时长记为 `windowRebufferMs`。采样时仍在缓冲会重新计时。温度取自电池，热状态取自 [Android PowerManager](https://developer.android.com/reference/android/os/PowerManager)。这些值不能直接反映芯片结温或机身表面温度。

- 优先用 [Android BatteryManager](https://developer.android.com/reference/android/os/BatteryManager) 的剩余能量差计算平均整机功耗（`source=energy`），其次用剩余电量差和首尾平均电压估算（`charge_voltage`）。计量器不可用、恒定或跳变且无可靠替代值时保留 `unavailable`。不会按电量百分比的单次变化推算功率。
- `hwMeasuredMs` 是硬解有效功率段的总时长，`hwDeviceMw` 是这些时段的时间加权整机平均功耗。电池温度可用的硬解时长单独计为 `hwTempMs`，`hwRiseDcPer5Min` 是这些时段温度净变化折算到每 5 分钟的数值。它可能为负，长时间达到热平衡后也可能接近零。请同时看起始、结束和最高温度。
- 需要软硬解对比时，可在**同一次进房**内，保持手动亮度、网络、分辨率、帧率、弹幕和声音设置一致，关闭录制，分别稳定播放约 7–10 分钟。应用不会主动切换。两段均需实际启用对应解码器，起始电池温度差不超过 1°C，电量差不超过 10 个百分点。两段都须无再缓冲、屏幕刷新率一致、实测帧率与码率接近。媒体缺少帧率声明时，两段还需要各有至少 4 次稳定的实测帧率。
- 满足条件、两次功率读数都有效且计量方式一致时，`hwVsSwDeviceSavingPct` 记录最近一组匹配样本的 `(软解整机功耗 − 硬解整机功耗) ÷ 软解整机功耗 × 100%`。正值说明这组样本中硬解时整机用电较少，负值表示较多。`hwLessRiseDc` 为软解段温升减硬解段温升。若功耗缺测而温度有可靠读数，仍可以比较温升。没有匹配样本时不报改善百分比。屏幕、后台负载、环境和直播画面变化都会影响结果，不能据此单独归因于解码芯片或版本升级。旧版日志不能补算这些指标。

从 v1.3.2 起，摘要单独列出最近一条有效的 `WatchMixed`。它利用已有电池读数，估算连续放电期间的**整机平均功耗**。需要至少 2 个播放会话、6 个样本和 5 分钟跨度。充电、计量中断、读数回升、相邻样本相隔超过 90 秒、清空日志或进程结束会切断累计。若电量计没有可用变化，会略过该段。起止样本之间的换房、浏览、亮灭屏和其他应用耗电都计入，不能用于计算硬解改善百分比。

### 长播与网络

`wallMs` 包含开房和等待，`playMs` 只累计播放器处于播放状态的可观察时间。最长连续时长为 `longestPlayMs`，累计和连续满小时数分别用 `playHours` 和 `uninterruptedHours` 表示。主动暂停或切换画质可能中断连续计时。播放期间超过 90 秒没有状态更新的空档记入 `unobservedMs`，避免误当成连续播放。播放器处于播放状态也可能丢帧，应结合视频输出、丢帧、音频欠载、自动刷新及恢复次数一起看。内存峰值为采样时的 Java 和 Native 堆峰值。

播放报错时，`lastErrorCode` 和 `lastErrorAtMs` 给出最近一次播放器错误码及相对进房时间。`lastVideoBeforeError` 是报错前最后一次初始化的视频解码器，有些设备会先释放解码器再回调错误。它仅提供上下文，不能单独证明报错由该解码器引起。`resumedAfterError` 统计错误后重新进入播放状态的次数，`lastErrorResumeMs` 记录从最近一次错误到重新播放的时长。恢复可能包含用户操作。

从 v1.3.2 起，`recoveryWaitMs` 统计首次播放后进入缓冲或恢复状态的累计等待，包含随后的换源、重试间隔和重新准备。`maxRecoveryWaitMs` 记录最长一次可连续观测的等待，`offRecoveryWaitMs` 只计其中的息屏部分。恢复播放、暂停、音频焦点抑制或退房时结束计时。还未恢复的等待计到当前记录为止，超过 90 秒的观测空档不计入且会断开连续时长。首次起播和单独切换画质的准备时间不计入。原有 `rebufferMs` 只统计播放器处于再缓冲状态的时间，两项有重叠，不能相加。

`refresh` 统计触发的卡顿恢复，`keptSource` 统计取新地址期间原流已开始或恢复播放、因此保留原流的次数。两者都不能直接视为换源次数。Kick 普通直播会根据已加载的媒体列表调整起播目标，完整日志中的 `Kick HLS startup` 记录目标分片时长 `reloadMs` 和目标直播偏移 `targetMs`。目标偏移与开房等待时间、实测端到端延迟的含义不同。

对正在播出的 HLS，`WatchSample` 的 `hlsSegmentTargetMs` 来自播放列表声明的目标分片时长，`hlsTargetMs` 是播放器当前时间线的目标直播偏移。列表含节目时间且读数有效时，`hlsOffsetMs` 给出相对直播时间的估算偏移，受设备时钟和直播平台时间戳准确度影响。没有节目时间时保留 `-`。

`hlsEdgeSeeks` 记录 Twitch 在持续缓冲且位置接近最旧分片时主动回到默认直播位置的次数。`hlsEdgeRetries` 记录 HLS 已报错 1002、直接在原线路重新准备的次数。前者可能跳过积压画面，后者仍会计入播放器错误。两项按尝试计数，成功与否要结合后续的 `PLAYING` 事件、`resumedAfterError` 和 `lastErrorResumeMs` 判断。完整日志的对应事件为 `hlsEdgeSeek`、`hlsEdgeRetry`。

`WatchNet` 中的耗时按 **次数 / 均值 / P95 上界 / 最大值** 排列，单位为毫秒。P95 由固定区间计数近似。比如 `segMs=100/250/500/1300` 表示完成 100 个分片，平均 250 ms，至少 95 个在 500 ms 内完成，最慢 1300 ms。

- `api` 和 `cdn` 分别汇总进房期间匹配平台接口与媒体域名的 HTTP 请求，可能包含同平台的其他并发请求。区分 DNS、建连（含 TLS）、TLS 和响应头等待时间，以及取消、超时、证书握手或连接错误。复用连接可能没有新的解析或握手。
- `listMs` 和 `segMs` 来自播放器完成加载的 HLS 列表与分片，包含读取内容的时间。`slowSeg` 为下载时间达到或超过分片媒体时长的数量 / 有效时长分片数。`loadKbps` 按成功分片的数据量及累计下载耗时估算。它与媒体本身的码率、宽带上限含义不同。HTTP 和播放器计数不可相加。
- `net` 为采样时的网络类型。切换网络时请同时看 `netChanges` 和详细事件。整场统计可能覆盖多个网络环境。

### 锁屏、省电与进程退出

`offMs` 统计可观察的息屏时间，`offPlayMs` 为其间播放时长，`offListenMs` 为其中只听声音的时长。`lockedPlayMs` 单独统计系统锁屏期间的播放时长，可能与息屏时间重叠。音频输出计数在相邻的有效息屏样本间增加、持平或不可判断的次数分别记作 `offAudioAdvanced`、`offAudioFlat`、`offAudioUnknown`。输出计数能反映播放器是否继续处理音频，无法确认耳机或扬声器实际有声。

结合 `bgAllowed`（应用后台播放开关）、`fgs`（前台服务）、`save`（系统省电）、`idle`（[Doze](https://developer.android.com/training/monitoring-device-state/doze-standby)）、`bgRestricted`（系统后台限制）及 `exempt`（忽略电池优化）判断当时条件。`offBgDisabledMs` 标出息屏期间应用设置关闭后台播放的时长。Android 13 起可记录低功耗待机开关 `lowPowerStandby`，Android 14 起还可在开启时记录豁免 `standbyExempt`。`offStandbyEnabledMs` 仅统计开关开启的时间，不代表系统实际执行限制的时间。`standbyBucket` 记录[本应用的系统待机分组](https://developer.android.com/reference/android/app/usage/UsageStatsManager)。各状态时长可以重叠。应用无法直接读取全部厂商私有省电规则。

v1.3.2 在转入后台时立即写入一次汇总。结合 `host`（最近页面状态）、`serviceEvent`（最近服务事件）、`trim`（最近内存回收通知级别）和 `fgs` 查看。`host=retained` 表示页面销毁后由服务保留会话，是否持续输出音频还要看随后的样本。`mediaStop`、`taskRemoved` 等事件可帮助识别主动停止。

上次播放没有结束记录时，新进程会尝试在 Android 11 及以上通过 [ActivityManager](https://developer.android.com/reference/android/app/ActivityManager) 查询本应用上一次进程的退出记录，按进程和时间匹配，结果记为 `WatchExit`。系统没有提供原因就标为 `unknown`。缺少结束记录也可能来自强行停止、升级或日志截断，不能单凭这一点判定厂商杀后台。

v1.3.2 起，`WatchExit` 补充最后一次可识别的页面或服务等事件 `lastEvent`、最近前台服务标记 `lastFgs`、最后观察到的相对时间 `observedMs` 与距系统退出的估算间隔 `afterObservedMs`。后者受系统时钟变化影响。系统可提供退出状态 `status` 和近期内存样本 `pssKb`、`rssKb`。它们可能缺失或早于退出时刻。`exitHint` 仅保留从 [Android ApplicationExitInfo](https://developer.android.com/reference/android/app/ApplicationExitInfo) 描述中匹配的固定分类，忽略原文。系统报告 `other` 或无法识别描述时，请保留为原因未明。
