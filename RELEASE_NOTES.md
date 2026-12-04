# v2.9.1 WebUI

发布日期：2026-12-04 · [下载本版](https://github.com/maomaoyexi/video-downloader/releases/tag/v2.9.1) · [使用说明](https://github.com/maomaoyexi/video-downloader/blob/v2.9.1/README.md)

本版修复下载进度提前显示 100%、GitHub 自动更新重定向失败和 FFmpeg 路径识别问题，并整理关于页的贡献摘要。

## 新增功能

本版为修复版，未新增功能或平台。

## 问题修复

- 分片大小估算短暂达到 100% 时继续等待实际传输结束；下载任务及子项完成前最多显示 99%。
- 自动更新支持 GitHub 官方附件下载域名，并逐次验证重定向来源，修复更新停在 0% 并提示「不可信来源」的问题。
- yt-dlp 合并音视频时直接定位配套 FFmpeg 可执行文件，避免同名目录干扰（[PR #20](https://github.com/maomaoyexi/video-downloader/pull/20)）。

## 界面与交互

- 「关于软件」更新本版说明，作者与贡献者摘要保留历史版本号和完整贡献记录入口。

## 依赖说明

- 沿用 yt-dlp 2026.11.23、FFmpeg / ffprobe 8.1.2、Deno 2.9.8、BgUtils PO Token Provider 2.0.2 及上版配套运行库，生成 v2.9.1 配套依赖清单及完整 ZIP。许可证与来源见 [NOTICE](NOTICE)。
- 同步使用教程、常见问题、错误码及 Cookie、Bilibili、Withny 指南。

## 下载与升级

Windows 绿色版由以下两份文件配套交付，无需安装 Python。

| 文件 | 用途 |
| --- | --- |
| `video-downloader-v2.9.1-GUI.exe` | 主程序 |
| `video-downloader-v2.9.1-dependencies.zip` | 下载工具、插件及配套运行依赖 |

1. 先完成或取消现有任务，通过左侧底部「退出工具」关闭旧程序。
2. 替换 EXE，并完整解压同版本依赖包，使 `dependency/` 与 EXE 位于同一目录。
3. 保留 `settings.ini`、`presets.json`、`cookies.txt`、密码表和 `download/`，升级前备份重要数据。
4. 启动 v2.9.1 后，可在「关于软件 → 依赖状态 → 更新依赖」检查配套依赖。
5. 源码升级请同步 `视频下载工具v2.9.1-GUI.py`、`video_downloader/`、`resource/` 与配套依赖，并重启后端。

如果旧版一键更新停在 0% 并提示「不可信来源」，请在本页下载两份附件并手动升级。完整安装步骤见 [README](README.md#下载安装)。旧版附件校验见 [v2.9.0 发布说明](https://github.com/maomaoyexi/video-downloader/blob/v2.9.0/RELEASE_NOTES.md)。

### SHA-256

```text
cf64063a1187bb8aa636de46c8551c0800be37345f4ad6398324a6f7dbb90366  video-downloader-v2.9.1-GUI.exe
f4b25a3424fa8a870a02131b9e3c75e3ae4aaf5139d456f27b35616328b63e7e  video-downloader-v2.9.1-dependencies.zip
```

## 已知限制

- 下载恢复适用于支持的 YouTube、Bilibili 点播。平台改用其他格式或不支持断点续传时，可能从头下载。
- YouTube 普通播放列表弹窗最多显示前 1000 项。Mix、频道、多行链接及通过外部配置或自定义参数控制列表范围的任务沿用原流程。
- 普通任务队列只保留在本次运行中。重启后可在「未完成下载」处理受支持的缓存。

## 使用注意

- 通过「退出工具」关闭应用。依赖正在安装或回滚时，请按界面提示等待完成。
- HAR、Cookie、凭据配置及密码表可能包含隐私，反馈前请脱敏。
- 使用帮助提供常见报错速查，其他报错可查 [完整手册](docs/错误码.txt)。

## 本次贡献者

| 贡献者 | 本版贡献 |
| --- | --- |
| [maomaoyexi（@maomaoyexi）](https://github.com/maomaoyexi) | 下载进度、自动更新、贡献摘要及版本维护 |
| [ErgouTree（@ergou10086）](https://github.com/ergou10086) | PR #20，修复 yt-dlp 的 FFmpeg 可执行文件定位 |

历史作者与上游贡献见 [CREDITS.txt](CREDITS.txt) 和 [版本更新记录](CHANGELOG.md)。
