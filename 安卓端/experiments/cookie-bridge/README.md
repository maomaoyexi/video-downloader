# 安卓浏览器 Cookie 配对

首次配对后，可在安卓下载工具里点一次「获取 Cookie」，由浏览器扩展读取当前普通浏览会话中已授权平台的 Cookie，并填入对应条目。

## 安装扩展

哔哩哔哩和 YouTube 自动回填需要安卓 1.2.0 或更新版本。Twitter/X 自动回填需要安卓 1.3.0 和扩展 1.0.0，或各自的更新版本。「设置 → 平台 Cookie」内有配对入口和教程。正式版和试用版各自生成配对码。

### Firefox 安卓版

使用 Firefox 安卓版 142 或以上。

1. 在应用的「设置 → 平台 Cookie → 配对教程」点「用 Firefox 下载 XPI」，在 Firefox 中等 `.xpi` 文件下载完成。[1.0.0 签名 XPI](https://addons.mozilla.org/firefox/downloads/file/5324935/8fe31cbd6916446d9b33-1.0.0.xpi)
2. 打开 Firefox 的「设置 → 关于 Firefox」，快速连续点 Firefox 图标 5 次。
3. 返回 Firefox 设置，点「从文件安装扩展」，选择刚下载的 `.xpi` 文件，再点「添加」。[Mozilla 官方说明](https://extensionworkshop.com/documentation/publish/install-self-distributed/#install-addon-from-file-android)

### 支持本地导入扩展的其他浏览器

下载 Chromium 扩展 1.0.0，按浏览器支持的格式选 ZIP 或 CRX。两者包含同一个 Manifest V3 扩展。[GitHub 发布页](https://github.com/maomaoyexi/video-downloader/releases/tag/cookie-bridge-chromium-v1.0.0)

在浏览器的扩展管理页导入下载的文件。自动回填需要浏览器支持扩展存储、站点授权、Cookie API，以及在本机页面启动扩展后台。

从源码打包时，在安卓源码目录运行 `node experiments/cookie-bridge/build-edge.mjs`。`.build/cookie-bridge-preview/` 下会生成 `video-downloader-cookie-chromium-1.0.0.zip` 和 `video-downloader-cookie-chromium-1.0.0.crx`。更新已分发的 CRX 时，构建环境需保留原签名文件 `.build/cookie-bridge-signing/edge-preview.pem`，以沿用浏览器中的扩展 ID。

## 配对和获取

1. 在下载工具打开「设置 → 平台 Cookie → 配对浏览器」。使用 Firefox 时选「Firefox」。使用小米浏览器等浏览器时，选「其他浏览器（支持本地导入扩展）」，再选择已导入配套扩展的浏览器。打开配对弹窗后复制配对码。
2. 在同一个浏览器的扩展菜单打开「安卓 Cookie 配对」，粘贴配对码，保存并授权要使用的平台。用该浏览器的普通标签页登录对应站点。
3. 回到下载工具，点对应平台的「获取 Cookie」。浏览器显示已传回后，按系统返回键查看导入结果。Cookie 使用开关按平台单独控制。

Twitter/X 请在已配对浏览器的普通标签页登录 `x.com`，然后在扩展中点「授权 Twitter/X」。获取时若浏览器没有可用的 X 登录 Cookie，扩展会提示登录后再试。

如果点授权后浏览器未弹出确认框，可点「在标签页中重试授权」，在打开的扩展页面里再次点对应平台的授权按钮。若仍未获得授权，可在浏览器的扩展管理中检查该扩展的网站访问权限。

如果 Chromium 扩展后台无法连接本机接收端，可以由当前回填页提交加密结果。浏览器无法安装配套扩展时，仍可在安卓应用里手动导入 `cookies.txt`。

获取过程只通过手机本机的临时连接加密回传。应用使用现有的 Cookie 校验和私有存储。扩展内可撤销站点授权或取消配对。

## Firefox 开发调试与送审

在 Firefox 安卓版打开「设置 → 高级 → 通过 USB 远程调试」，用 USB 连接电脑，在安卓源码目录临时加载扩展。以下命令使用 Firefox 稳定版，Firefox Nightly 的包名为 `org.mozilla.fenix`。[Mozilla 调试说明](https://extensionworkshop.com/documentation/develop/developing-extensions-for-firefox-for-android/)

```powershell
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
npx --yes --package web-ext@10.8.0 web-ext run --target=firefox-android --adb-bin $adb --adb-device '<手机序列号>' --firefox-apk org.mozilla.firefox --source-dir 'experiments/cookie-bridge/firefox'
```

调试命令运行期间保持电脑连接。长期安装需要 Mozilla 签名。

在安卓源码目录打包 1.0.0 的送审 ZIP。

```powershell
npx --yes --package web-ext@10.8.0 web-ext build --source-dir 'experiments/cookie-bridge/firefox' --artifacts-dir '.build/cookie-bridge-preview' --filename 'video-downloader-android-cookie-firefox-{version}-amo.zip'
```

Mozilla 签名后可下载供 Firefox 安装的 XPI。

Firefox 送审包使用 Firefox 安卓版 142 及以上的内置数据同意提示。向 Mozilla 提交公开版时，在兼容平台中选择 Firefox for Android，并在审核备注中提供支持「配对浏览器」的安卓 APK 和操作步骤。
