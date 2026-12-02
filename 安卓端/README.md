# 多平台视频下载工具 · 安卓端

![Version](https://img.shields.io/badge/Android-v1.4.0-purple) ![Platform](https://img.shields.io/badge/platform-Android%2010%2B%20ARM64-blue) ![License](https://img.shields.io/badge/license-MIT-green)

面向 Android 10 及以上 ARM64 设备的下载工具。可下载哔哩哔哩和 YouTube 视频、Twitter/X 帖子视频、图片和 GIF，并支持批量队列和 FANBOX 公开单帖归档。

**[下载安卓 APK](https://github.com/maomaoyexi/video-downloader/releases/download/android-v1.4.0/video-downloader-android-1.4.0-arm64-v8a.apk)** · **[安卓发布说明与校验](https://github.com/maomaoyexi/video-downloader/releases/tag/android-v1.4.0)** · **[Windows 版](https://github.com/maomaoyexi/video-downloader#readme)**

[下载安装](#下载安装) · [支持平台](#支持平台) · [功能与使用](#功能与使用) · [源码构建](#源码构建) · [使用注意](#使用注意) · [文档](#文档) · [作者与贡献者](#作者与贡献者)

## 下载安装

| 文件 | 用途 |
| --- | --- |
| [video-downloader-android-1.4.0-arm64-v8a.apk](https://github.com/maomaoyexi/video-downloader/releases/download/android-v1.4.0/video-downloader-android-1.4.0-arm64-v8a.apk) | ARM64 正式安装包 |
| [video-downloader-android-1.4.0-arm64-v8a-corresponding-source.zip](https://github.com/maomaoyexi/video-downloader/releases/download/android-v1.4.0/video-downloader-android-1.4.0-arm64-v8a-corresponding-source.zip) | 正式 APK 对应源码 |
| [SHA256SUMS.txt](https://github.com/maomaoyexi/video-downloader/releases/download/android-v1.4.0/SHA256SUMS.txt) | 发布附件校验值 |

1. 从发布页下载 APK，用系统安装器安装。
2. 首次打开时，把「使用与免责协议」滑到底，点「我已阅读并确认」。
3. 在首页粘贴链接，按需展开「下载选项」，再点「开始下载」。

首次确认协议后，可按「允许后台下载」提示打开系统电池设置，也可选「暂不设置」。使用小米设备时，可在应用电池设置中选择「无限制」。

### 老用户升级

应用启动时会在后台检查 GitHub 上的安卓正式版。在新版提示中点「取消」会跳过该版本，发布更高版本后会再次提示。也可在「设置 → 关于软件」主动检查更新。

从 1.3.0 起可在应用内下载更新。使用 1.2.1 或更早版本时，可先从发布页下载本版 APK 覆盖安装。

1. 点「下载更新」查看进度和已下载大小。点「后台下载」后，可从通知或「设置 → 关于软件 → 查看更新下载」回到进度窗口。
2. 文件校验完成后点「安装更新」，在系统安装器中确认。若系统要求授权，允许当前应用安装更新，返回应用后再点「安装更新」。
3. 下载失败时可「重试」，或点「手动下载」打开对应版本的 GitHub 发布页。「停止下载」仅结束本次传输，仍可重试。

应用内下载的 APK 保存在应用专用存储中。升级后再次打开应用时会自动清理，手动从浏览器下载的 APK 可在系统下载目录删除。

使用新版正式 APK 覆盖安装可保留历史和设置。试用版与正式版可以同时安装，各自保存 Cookie、历史和预设。

## 支持平台

| 平台 | 已接入能力 | 使用要点 |
| --- | --- | --- |
| 哔哩哔哩 | 点播、多 P | 支持 `b23.tv`、`bili2233.cn` 分享短链；带明确 P 号的视频直链可直接下载对应分集 |
| YouTube | 点播、播放列表、可播放的直播回放 | 已结束且可播放的回放可用 `/live/` 链接 |
| Twitter/X | 帖子视频、原图、GIF | 支持 `x.com` 和 `twitter.com` 帖子链接，也可用含 `/photo/N` 或 `/video/N` 的链接指定附件 |
| FANBOX | 公开单帖预览与 ZIP 归档 | 位于「设置 → 专项归档」，可保存正文、图片和附件 |

频道批量下载、正在直播的录制、Twitter/X Spaces、FANBOX 创作者批量扫描和 Withny 暂未接入安卓端。使用 `t.co` 短链时，先在浏览器打开短链，再复制完整的帖子链接。

## 功能与使用

### 下载与批量任务

- 每行一个链接，一次最多 20 条，哔哩哔哩、YouTube 和 Twitter/X 可混合提交。也可用「导入 TXT」填入链接，支持 UTF-8 和带 BOM 的 UTF-16。
- 单独提交多 P 视频或 YouTube 播放列表，可浏览前 100 项，每批最多勾选 20 项。B 站分 P 列表会显示可取得的分集标题。
- 队列按顺序下载，支持跳过当前条或停止队列。单条失败后继续下一条。展开「队列详情」可看各条链接状态。

### 下载中断后继续

- 有续传缓存时，展开下载页的「未完成下载」，点「继续下载」。应用重新解析 B 站或 YouTube 点播链接后，若能匹配原视频和格式，会尝试从已下载的位置继续。点「删除缓存」可清理该项缓存。
- 在「设置 → 下载与存储」可填写并保存「未完成缓存上限」。填 `0` 关闭自动清理，或设置 1–10240 GiB。应用进程下次启动时会按保存的上限清理较早的未完成缓存，保留最新一条。

### 音画输出、字幕与封面

| 音画输出 | 保存结果 |
| --- | --- |
| 带声音的视频（默认） | 有声 MP4 |
| 只输出音频 | 一个独立音频文件 |
| 带声音的视频 + 独立音频 | 有声 MP4 和独立音频 |
| 无声视频 + 独立音频 | 无声 MP4 和独立音频 |

- 在「下载选项」选择画质。「更多选项」提供编码偏好、音频格式、字幕和封面。独立音频可选 M4A（默认）、MP3、FLAC、Opus 或 WAV。
- 在「下载选项 → 更多选项」展开「字幕」或「封面」，选择「关闭」「随任务下载」或「仅下载」。字幕随任务下载时，单条链接可按语言选人工、自动生成或自动翻译字幕，也可跳过。批量任务保存可用的人工字幕。只输出音频时也可保存 SRT 字幕。封面以图片保存。
- 在「封面」选「仅下载」，再点「开始下载封面」。多 P 视频可选分集，Twitter/X 多视频帖可勾选对应视频。
- 在「字幕」选「仅下载」，再点「开始下载字幕」，可从单条 B 站或 YouTube 视频选取多条字幕并保存为 SRT。B 站多 P 视频先选一个分集，再选字幕。
- 如果提示 B 站要求登录才能读取字幕，请先在浏览器登录并确认播放器能打开 CC 字幕，再到「设置 → 平台 Cookie」获取或导入 B 站 Cookie 并开启 B 站开关。已开启仍提示登录时，请重新登录并更新 B 站 Cookie。
- 「仅下载」一次只保存一种附件，画质、音画输出等选项会暂时隐藏。把当前「仅下载」改为「关闭」或「随任务下载」即可恢复普通下载选项。单独保存的封面和字幕沿用当前下载目录及分类方式，可在历史中定位和删除。
- Twitter/X 帖子可随任务保存视频封面，暂未接入字幕下载和断点续传。
- 下载时，「停止下载」会替换「开始下载」，批量任务显示「停止队列」。按钮正下方的下载卡片始终显示，下载中可直接查看当前阶段、进度、速度和预计剩余时间。单条任务同时输出视频、独立音频和字幕时，按「1/3 · 视频」「2/3 · 独立音频」「3/3 · 字幕」提示。封面另计一项。完成后可在卡片中播放或打开文件位置。

### Twitter/X 附件

- 单独提交一条含多个常规附件的帖子链接时，可按帖子顺序勾选视频、图片和 GIF，也可全选后加入下载队列。帖子卡片内的媒体暂不支持逐项选择。带 `/photo/N` 或 `/video/N` 的链接会直接下载指定附件。
- 批量提交帖子链接时，每帖保存可用的图片和 GIF，以及第一段普通视频。要批量下载指定视频，可提交各自的 `/video/N` 链接。
- 在「下载选项 → X 下载设置」可提前设置「图片画质」和「GIF 画质」，粘贴链接前也能调整。点「开始下载」后读取帖子附件。
- 图片选原图（默认）保留原始尺寸。选标准或轻量时按比例缩小，长边分别最多为 1280 和 720 像素。小图保留原始尺寸。
- GIF 从左到右是高清（长边最多 720 像素、15 fps）、标准（480 像素、10 fps，默认）和轻量（360 像素、8 fps）。三档都保留完整时长，保存为 `.gif` 动图。
- 混合帖子中的图片和 GIF 各用所选档位，普通视频按「音画输出」处理。图片和 GIF 使用当前保存位置与分类方式。

### 历史与文件位置

- 默认保存到「下载 / 多平台下载」，按平台和作者分文件夹。可在「设置 → 下载与存储」自选保存位置、调整分类方式或打开当前下载目录。
- 「打开下载目录」可从列表选择文件管理器。选择「MT 管理器（手动定位）」后，请按窗口显示的目录路径查找。点「选择目录」时，在 Android 系统文件选择器里选定目录并授权写入。
- 首页「历史」保留最近 200 条记录，可按平台、作者和标题筛选。完成卡及历史记录可播放媒体、查看首张图片或 GIF，也可打开文件位置查看同组文件。
- 支持单条和批量删除。开启「删除记录时同时删除本地文件」后，确认框会列出关联的视频、音频、图片、GIF、封面和字幕。旧记录未关联的封面和字幕可在原目录手动清理。
- 自选目录需要支持文件重命名。下载记录无法核验自选目录内的文件身份时，应用会保留该文件，可关闭同时删除文件再移除记录。

### 设置与使用帮助

在「设置」按分类打开配置。标题右侧的「配置预设」可保存、加载和恢复下载参数。在「关于软件」可查看应用版本和内置 yt-dlp 版本，在「使用帮助」可查看手机端操作说明。

### FANBOX 内容归档

进入「设置 → 专项归档」，粘贴公开单帖链接，点「预览帖子」再点「保存 ZIP」。预览和保存均使用「网络与代理」的当前设置。默认存到「下载 / 多平台下载 / FANBOX」。每篇最多收录 60 个文件，单文件上限 128 MiB，每帖合计上限 256 MiB。

<a name="构建"></a>

## 源码构建

构建环境为 Node.js 24、Python 3、JDK 17、Gradle 9.3、Android SDK Platform 35 和 Build Tools 36.0.0。设置 `JAVA_HOME` 和 `ANDROID_HOME`，在安卓源码目录执行。

1. 运行 `node prepare-core.cjs`，准备锁定版本的 yt-dlp。
2. 按 [ARM64 运行库构建说明](native-runtime/README.md) 准备 `.build/native-runtime/` 下的两个 AAR 和校验清单。
3. 运行 `gradle :app:assembleDebug`。试用包位于 `app/build/outputs/apk/debug/app-debug.apk`。

依赖已缓存时，可配置 `GRADLE_USER_HOME` 并加上 `--offline`。下载引擎锁定为 yt-dlp 2026.11.23，安卓封装采用 youtubedl-android 0.18.1 的 Java 接口。[第三方组件与源码](THIRD_PARTY_NOTICES.md)

也可以在浏览器打开 [本地预览页面](app/src/main/assets/index.html)，用示例链接体验模拟下载。

### 构建与签名正式包

运行 `gradle :app:assembleRelease`，未签名包位于 `app/build/outputs/apk/release/app-release-unsigned.apk`。正式应用 ID 为 `io.github.maomaoyexi.videodownloader`，当前源码默认构建 `1.4.0`（`versionCode 11`）。试用版使用 ID `io.github.maomaoyexi.videodownloader.prototype`，显示版本为 `0.1.3`。

正式升级包沿用正式版签名证书，并递增 `versionCode`。使用 Build Tools 的 `apksigner` 签名和校验，在本机交互式输入口令。

```powershell
apksigner sign --ks '签名库路径' --ks-key-alias '签名别名' --out '签名后.apk' '未签名.apk'
apksigner verify --verbose --print-certs '签名后.apk'
Get-FileHash -Algorithm SHA256 -LiteralPath '签名后.apk'
```

检查更新按 `android-vX.Y.Z` 标签识别正式发布，APK 附件名为 `video-downloader-android-X.Y.Z-arm64-v8a.apk`。

### 验证

先运行 `npm --prefix tests ci`，再运行 `npm --prefix tests test`。正式包的 16 KiB 静态对齐和 ARM64 实体设备验收范围见对应版本的发布说明。

## 使用注意

- 可在「设置 → 平台 Cookie」按平台手动导入 Netscape 格式的 `cookies.txt`，导入后开启对应平台的开关。请妥善保管 Cookie。账号权限和可用画质由平台决定。
- 哔哩哔哩、YouTube 和 Twitter/X 可在「设置 → 平台 Cookie → 配对浏览器」配对扩展，之后在对应平台点「获取 Cookie」。获取 Twitter/X Cookie 需要扩展 1.0.0 或更新版本。请在扩展里授权 Twitter/X，并用同一浏览器登录 `x.com`。从试用版切换到正式版时，请用正式应用显示的配对码重新配对。[浏览器扩展安装和配对](experiments/cookie-bridge/README.md)
- 手动 HTTP 或 SOCKS5 代理默认关闭。使用手机 VPN 时通常保持关闭。电脑上的代理应填写手机能访问的电脑地址和端口。
- 在「设置 → 网络与代理 → 下载传输」配置限速和分片并发，关闭代理时也有效。限速单位为 KiB/s，`0` 表示不限速。分片并发范围为 1–16，只在支持分片的流上生效。
- 若息屏后下载暂停，可在手机的应用电池设置中检查省电策略。
- 仅下载或归档拥有权利或已获授权的内容，并遵守平台规则及适用法律。

## 文档

| 文档 | 内容 |
| --- | --- |
| [安卓 1.4.0 发布页](https://github.com/maomaoyexi/video-downloader/releases/tag/android-v1.4.0) | APK、对应源码、校验文件与版本说明 |
| [ARM64 运行库构建](native-runtime/README.md) | 构建环境、输入和校验流程 |
| [第三方组件声明](THIRD_PARTY_NOTICES.md) | 组件版本、对应源码与许可证 |

## 作者与贡献者

| 贡献者 | 主要贡献 |
| --- | --- |
| [猫猫葉汐A_spy（@maomaoyexi）](https://github.com/maomaoyexi) | 安卓端移植、开发与维护 |

## 许可证

项目源码采用 MIT 许可证。第三方组件遵循各自的许可证。[MIT License](LICENSE) · [第三方组件声明](THIRD_PARTY_NOTICES.md)
