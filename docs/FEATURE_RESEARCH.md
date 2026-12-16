# v1.3.0 直播体验调研

2026 年 12 月 16 日对照了多平台直播客户端、B 站客户端和 Twitch 客户端。选样参考 GitHub 公开的 Star 数和指定版本 APK 资产的累计下载次数。下载数包含不同架构、重复下载和更新，不能据此推算活跃用户。表内数字按调研当天取整。

| 项目 | GitHub 公开数据 | 核对的操作 | 流光 v1.2.4 的缺口 |
| --- | --- | --- | --- |
| [Simple Live](https://github.com/xiaoyaocz/dart_simple_live) | 约 1.63 万 Star | 管理[关注标签](https://github.com/xiaoyaocz/dart_simple_live/blob/ba828e6783b176ea5709fcd09f0eb01dfaceeb51/simple_live_app/lib/modules/follow_user/follow_user_page.dart#L274)，设置[弹幕关键词或正则表达式](https://github.com/xiaoyaocz/dart_simple_live/blob/ba828e6783b176ea5709fcd09f0eb01dfaceeb51/simple_live_app/lib/modules/settings/danmu_shield/danmu_shield_page.dart#L23) | 关注只支持置顶和开播状态筛选。弹幕只能调整显示效果 |
| [PiliPlus](https://github.com/bggRGjQaUbCoE/PiliPlus) | 约 2.22 万 Star，[2.2.1](https://github.com/bggRGjQaUbCoE/PiliPlus/releases/tag/2.2.1) APK 合计约 10.76 万次下载 | 在直播间[管理弹幕屏蔽规则](https://github.com/bggRGjQaUbCoE/PiliPlus/pull/2821) | 看到一条不想看的内容时，缺少从当前消息直接设置规则的入口 |
| [Xtra](https://github.com/crackededed/Xtra) | 约 2,400 Star，[12 月 1 日构建](https://github.com/crackededed/Xtra/releases/tag/latest) APK 合计约 7,700 次下载 | [仅音频](https://github.com/crackededed/Xtra/blob/aceb1efb021ccba6514122a1a6bc45063e8e83e0/app/src/main/res/values/strings.xml#L45)、[后台切换音频轨道](https://github.com/crackededed/Xtra/blob/aceb1efb021ccba6514122a1a6bc45063e8e83e0/app/src/main/res/values/strings.xml#L326)，另有[音频模式下进入小窗的用户反馈](https://github.com/crackededed/Xtra/issues/635) | 已能后台播放，但用户难以判断是否仍在解码、下载视频 |
| [Twire](https://github.com/twireapp/Twire) | 约 1,300 Star，[v2.12.3](https://github.com/twireapp/Twire/releases/tag/v2.12.3) APK 合计约 1.39 万次下载 | [只听声音、只看聊天](https://github.com/twireapp/Twire/blob/76a18e27ad73f4f75c41fc77562b86b70fc7d867/app/src/main/res/values/strings.xml#L52) | Twitch 已能列出部分独立音频流，其他平台缺少统一听播入口 |

## 本次选择

- **关注分组**放在关注页。可以把不同平台的主播放进同一组，一个主播也可以出现在多组。分组仅在本地筛选，不额外查询开播状态。
- **弹幕屏蔽**在画面和聊天列表共用一套规则。关键词匹配普通文本，昵称按平台或全局匹配完整显示名。限制规则数量、长度，避免用户输入的复杂正则表达式影响高频弹幕处理。
- **只听声音**放进直播间原有的更多面板。存在独立音频且播放条件允许时才切换源，其他情况仅关闭视频解码。听播时保留聊天和手动恢复画面，关闭自动小窗。后台播放依然由用户单独控制。

流光已有画中画、睡眠定时、直播录像和跨平台搜索。这次优先补全日常操作。仅聊天、多路同播和依赖后台轮询的开播通知未纳入本版。
