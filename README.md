# Android 本地音乐播放器

本地离线播放，原生 View 体系（Java），深浅色主题，红色主题色。

```
minSdk 24 / targetSdk 36 · Gradle 8.11.1 / AGP 8.9.1 / JDK 17 · v1.1.1 (versionCode 9)
```

## 功能一览

- **播放**：通知栏/锁屏控制；顺序/列表循环/单曲循环/随机；播放队列可插队排序、重启原样恢复（退出时那批歌，不掺库）
- **曲库**：单曲/歌手/专辑/文件夹四分页，搜索、排序（中文拼音序）、拼音索引条
- **歌单**：新建/重命名/删除；「我喜欢的音乐」置顶专属样式；导入导出支持 JSON（全信息备份）/ M3U / M3U8 / TXT / CSV（自动识别+外来 JSON 宽松嗅探，分享与跨播放器互通）；歌曲只存元数据，文件回来自动重链；本地匹配不到时按歌名+歌手双向兜底（多候选取专辑/时长一致者）
- **播放页**：皮肤三态循环——黑胶唱片 / 方形封面 / 沉浸式（方形封面+封面雾化背景融合）；封面取色渐变背景；歌曲信息可编辑写回音频文件（设置里开启）
- **歌词页**：内嵌/同名 .lrc 双源，当前行高亮平滑滚动；可选状态栏歌词悬浮窗
- **列表页**：曲库单曲列表、歌手/专辑/文件夹组内页、歌单详情页统一卡片风格——圆角卡片满宽贴边、播放全部行卡片首行、多选批量操作
- **分屏/小窗**：播放页与列表均适配等比缩放
- **标签编辑**：支持在线匹配音乐标签；支持手动编辑
（1.1.0及以后）
- **视频播放**：本地视频 + 在线流（m3u8/HLS 带缓存）Media3 内核，全手势（缩放/长按倍速/亮度音量），倍速/音轨/字幕/画质可调，媒体通知控制（默认关闭）


## 架构
（1.0.7及以前）
前台服务 `MusicService` 持有 MediaPlayer 与队列（stableKey 持久化），Activity 仅 UI 层，配置变更不影响播放。
（1.1.0及以后）
前台服务 `MusicService`（media3 `MediaSessionService`）持有 ExoPlayer 与媒体会话，队列 stableKey 持久化；Activity 仅 UI 层（Binder 交互），配置变更不影响播放。通知为自管（出声挂前台、暂停保留、关闭即撤），会话按钮（播放方式/我喜欢）双通道适配系统媒体卡与旧版 ROM。视频播放独立 Activity（官方 PlayerView + ExoPlayer，支持 HLS/缓存/多会话通知）。

## 依赖
（1.0.7及以前）
androidx（appcompat / material / recyclerview / media / palette）+ JAudioTagger（标签读写）
（1.1.0及以后）
androidx（appcompat / material / recyclerview / palette）+ androidx.media3（exoplayer / exoplayer-hls / session / ui，播放内核与媒体控制）+ JAudioTagger（标签读写）
