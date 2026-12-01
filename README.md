# url_display_dlna

一个面向 Android 的 DLNA 视频投屏控制器，将视频的直链直接或通过手机中转投送到局域网内的 DLNA 播放设备，也可选择本地视频文件进行中转投屏。

本项目解决 [CloudMusic2KTV](https://github.com/LampTales/cloudmusic2ktv) 的最后一公里问题：在其网页中点击投屏，即可将视频链接分享至本应用。使用直链投屏时，DLNA 播放设备直接从服务器拉取视频，无需手机下载视频内容。

## 功能

- 从输入框或 Android 分享菜单接收 `http://` / `https://` 视频直链；
- 通过 SSDP 搜索局域网内的 DLNA 播放设备，边搜索边显示通过描述校验的设备；
- 投送、暂停/继续、拖动进度、停止并断开，以及在同一设备上换投其他视频；
- 可选“手机中转”，让播放设备从手机的局域网地址读取视频；
- 从系统文件选择器选择本地视频，并自动使用手机中转；
- 可选实验性“流式兼容模式”，由手机转码并控制暂停和进度，适用于接收端控制不完整的情况，详见 [说明与限制](docs/live-streaming.md)；
- 投屏期间显示独立的控制详情页，并在播放结束或断开后返回主页。

## 使用条件与限制

- Android 8.0（API 26）及以上；
- 手机和播放设备连接到同一局域网，且网络允许 SSDP 多播和设备访问手机的局域网地址；
- 视频链接须指向可直接读取的媒体文件。直链投屏时由播放设备访问源站，手机中转和流式兼容模式下由手机访问源站。网页地址和需要登录 Cookie 的链接不在支持范围内；
- 手机中转模式要求手机能访问源站，播放设备能访问手机的 Wi-Fi 地址。签名参数仍由手机请求源站，过期链接不会被刷新；
- 直链和普通中转模式由接收端解码并处理进度调整。流式兼容模式要求手机支持源视频的硬件解码，接收端支持播放手机输出的 MPEG-TS 流（H.264 视频，有音轨时使用 AAC）；
- Android 13 及以上首次使用中转时可能请求通知权限。部分厂商的省电策略会限制锁屏后的网络服务，需要在系统设置中允许应用后台运行；
- 当前实机验证主要使用 OPPO/ColorOS，其他 Android 设备请按 [兼容性说明](docs/platform-compatibility.md) 理解支持边界。

## 安装

从 GitHub **Releases** 下载 APK，在手机上确认安装即可。测试版 APK 使用调试签名，系统可能要求允许该来源安装应用。每个版本的下载地址和校验值应以对应 Release 页面为准。

流式兼容模式已加入 `main` 分支。要体验此功能，可从 [GitHub Actions](https://github.com/LampTales/url_display_dlna/actions/workflows/android.yml) 选择包含此改动且构建成功的运行记录，在 **Artifacts** 中下载 `url-display-dlna-debug-apk`，解压后安装 APK。

## 基本操作

1. 将手机和播放设备接入同一 Wi-Fi。
2. 在输入框粘贴完整视频直链，或从其他应用通过分享菜单发送给本应用；也可以选择“选择本地视频”。
3. 直链需要手机中转时勾选“手机中转”。本地视频无论复选框状态如何都会自动中转。
4. 点击“搜索 DLNA 设备”，选择设备后进入投屏详情页。
5. 在详情页暂停、继续、拖动进度或停止并断开。播放结束后应用会自动回到主页。

## 从源码构建

不需要 Android Studio。准备 JDK 17 和 Android SDK（至少安装 Android 35 platform），使用仓库内的 Gradle Wrapper：

```bash
./gradlew test lint assembleDebug
```

Windows PowerShell：

```powershell
.\gradlew.bat test lint assembleDebug
```

首次构建需要联网下载 Gradle 和 Maven 依赖；依赖已经缓存后可以使用 `--offline`。生成的测试 APK 位于：

`app/build/outputs/apk/debug/app-debug.apk`

更完整的 JDK、SDK、代理和故障排查说明见 [构建与验证](docs/build-and-test.md)。

## 发布 APK

仓库提供 GitHub Actions 工作流：推送 `v*` 标签后会运行测试并把 APK 附加到 GitHub Release；普通分支推送只生成构建产物。发布步骤和调试签名、正式签名的区别见 [发布说明](docs/releasing.md)。

## 开发者文档

- [构建与验证](docs/build-and-test.md)：本地命令行环境、ADB 和日志；
- [跨 Android 平台兼容性](docs/platform-compatibility.md)：已验证范围、厂商差异和网络前提；
- [本机 DLNA 模拟接收端](docs/local-testing.md)：Mock Renderer、mpv 和 Windows 防火墙；
- [DLNA 会话与协议记录](docs/dlna-cast-session.md)：抓包、GENA、SOAP 和历史调试记录。

