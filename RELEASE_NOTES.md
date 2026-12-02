# v2.9.0 WebUI

发布日期：2026-12-01 · [下载本版](https://github.com/maomaoyexi/video-downloader/releases/tag/v2.9.0) · [使用说明](https://github.com/maomaoyexi/video-downloader/blob/v2.9.0/README.md)

本版新增 Windows 普通视频下载的断点恢复及缓存管理，并为 YouTube 播放列表增加勾选弹窗。

## 新增功能

### 未完成下载与缓存管理

- 支持的 YouTube、Bilibili 点播发生中断后，可在「下载任务 → 未完成下载」查看缓存大小，选择继续下载、稍后处理或删除缓存。
- 「下载设置 → 任务与并发」可设置未完成缓存上限，默认关闭。启用后在下次启动时从最旧的缓存开始清理，保留最新一条可处理的缓存。

### YouTube 播放列表勾选

- 单独提交普通播放列表、带列表参数的观看链接或短链接时，可弹窗选择想下载的条目。确认后按视频 ID 创建批次。

## 问题修复

- 改善 Windows 下载取消时的子进程回收，避免阻塞停止请求。通用临时文件清理保留未完成下载缓存及归档、日志目录。
- 手动更新 yt-dlp 遇到 GitHub API 限流时，回退到官方稳定版本标签，并沿用代理设置（[PR #19](https://github.com/maomaoyexi/video-downloader/pull/19)）。

## 界面与交互

- YouTube 勾选弹窗沿用 B 站分 P 样式，支持全选、清空、取消。显示不可用的条目无法勾选，读取失败后可重试。

## 依赖说明

- yt-dlp 更新至 2026.11.23，FFmpeg 与 ffprobe 更新至 8.1.2，Deno 更新至 2.9.8，BgUtils PO Token Provider 更新至 2.0.2。
- FANBOX 运行库更新 curl_cffi 至 0.17.0、Pillow 至 13.0.0。许可证与来源见 [NOTICE](NOTICE)。
- 同步 README、使用教程、常见问题及错误手册。

## 下载与升级

Windows 绿色版由以下两份文件配套交付，无需安装 Python。

| 文件 | 用途 |
| --- | --- |
| `video-downloader-v2.9.0-GUI.exe` | 主程序 |
| `video-downloader-v2.9.0-dependencies.zip` | 下载工具、插件及运行依赖 |

1. 先完成或取消现有任务，通过左侧底部「退出工具」关闭旧程序。
2. 替换 EXE，并完整解压同版本依赖包，使 `dependency/` 与 EXE 位于同一目录。
3. 保留 `settings.ini`、`presets.json`、`cookies.txt`、密码表和 `download/`，升级前备份重要数据。
4. 启动 v2.9.0 后，可在「关于软件 → 依赖状态 → 更新依赖」检查配套依赖。
5. 升级源码时，同步 `视频下载工具v2.9.0-GUI.py`、`video_downloader/`、`resource/` 与配套依赖，并重启后端。

完整安装步骤见 [README](README.md#下载安装)。历史附件及校验值见 [v2.8.3 发布说明](https://github.com/maomaoyexi/video-downloader/blob/v2.8.3/RELEASE_NOTES.md)。

### SHA-256

```text
bd41c8128d515fcc0a978b90570a3e859fae45d2e371af4b8b0330f05f883a66  video-downloader-v2.9.0-GUI.exe
f4b25a3424fa8a870a02131b9e3c75e3ae4aaf5139d456f27b35616328b63e7e  video-downloader-v2.9.0-dependencies.zip
```

## 已知限制

- 下载恢复适用于支持的 YouTube、Bilibili 点播。站点改用其他格式或不支持断点续传时，可能从头下载。直播录制、旧版本遗留缓存及使用外部 yt-dlp 配置的下载沿用原流程。
- YouTube 普通播放列表弹窗最多显示前 1000 项。Mix、频道和多行链接，以及已通过外部配置或自定义参数控制列表范围的任务沿用原流程。
- 普通任务队列只保留在本次运行中。重启后可在「未完成下载」处理受支持的缓存。

## 使用注意

- 通过「退出工具」关闭应用。依赖正在安装或回滚时，按界面提示等待完成。
- HAR、Cookie、凭据配置及密码表可能包含隐私，反馈前请脱敏。
- 使用帮助提供常见报错速查，其他报错可查 [完整手册](docs/错误码.txt)。

## 本次贡献者

| 贡献者 | 本版贡献 |
| --- | --- |
| [maomaoyexi（@maomaoyexi）](https://github.com/maomaoyexi) | 未完成下载恢复、缓存管理、YouTube 播放列表勾选、任务收尾与版本维护 |
| [ErgouTree（@ergou10086）](https://github.com/ergou10086) | PR #19，yt-dlp 更新的限流回退及代理兼容 |

历史作者与上游贡献见 [CREDITS.txt](CREDITS.txt) 和 [版本更新记录](CHANGELOG.md)。
