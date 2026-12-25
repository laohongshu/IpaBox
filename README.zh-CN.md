# IpaBox

[简体中文](README.zh-CN.md) | [English](README.md)

> **最新版本**：[`v0.33.0`](https://github.com/wkbin/IpaBox/releases/latest) · **交流 QQ 群**：`1078522768` · **开源协议**：`GPL-3.0-or-later`

**IpaBox** 是一个以应用为中心的 Android（`arm64-v8a`）iOS / iPadOS `.ipa` 容器，支持在原生 Material You（Material 3）启动器或 Android 桌面快捷方式中直接导入、管理和启动未加密（已砸壳）的 iOS 应用。

## 核心特性

- **直启应用、智能返回与极速精简模式**：点击应用或桌面快捷方式即可直启目标 iOS/iPadOS 应用，支持 Android 多任务独立卡片、划掉卡片同步终止应用、悬浮切换条、9 级 Android 智能返回手势桥接，以及可选的 **极速精简模式**（以轻量宿主 `ipa-board` 替代桌面并仅保留约 36 个核心服务 + 原生权限弹窗，开启插件注入、CarPlay 或切换 iPad 时自动保留完整桌面）。
- **iPhone / iPadOS 双容器与机型伪装**：支持独立运行 iPhone 与 iPadOS 双容器；支持模拟多种 iPhone / iPad 机型（同步 `sysctl`、DeviceTree `/product` 与 `MobileGestalt` 缓存）并自定义设备序列号与标识。
- **1.5 GB 极速流式固件与软件源商店**：支持仅约 `1.5 GB` 下载（仅需 `3.2 GB` 空间）的按需流式固件初始化（`Lazy Store`），也支持完整在线/本地 IPSW 安装；支持本地/分享导入 `.ipa`、`itms-services://` OTA 安装、内置/自定义软件源商店与单应用增量注册提速。
- **工具箱、插件与文件互通**：内置工具箱，集成 Sileo 与插件注入管理、虚拟 GPS 定位、应用沙盒文件管理、直接导入 iOS 相册、Android `DocumentsProvider` 系统文件选择器接入以及可选的只读安卓共享目录。
- **Material You 启动器与单应用管理**：采用底部标签页 Material You 界面，支持 A–Z 首字母索引、自定义网格列数/纯图标模式、隐藏应用、置顶分区、按应用独立配置显示缩放与刷新率上限、导出纯净 `.ipa`、清理沙盒数据与彻底卸载。
- **Vulkan GPU 加速与系统桥接**：支持 `自动 / Turnip / PanVK / 系统驱动` 切换、Turnip 模式、着色器预编译、硬件视频解码、容器精简模式、安全模式重启、挖孔遮罩，以及 Float32 音频、麦克风（回声消除）、GPU/虚拟相机、蓝牙、手电筒、代理同步、定位与 RichTap/系统触感桥接。
- **开发者调试桥**：内置网页控制台（`http://127.0.0.1:8765`）与 `ipabox-dev` 命令行工具，支持通过 ADB 或局域网装包与实时查看日志。

## 运行要求

- **处理器**：`arm64-v8a`（需支持 LSE 原子指令）
- **Linux 内核**：`5.13+`（或 Android `5.10+` GKI 内核）
- **内存与存储**：建议 `8 GB+` 内存；极速流式初始化仅需约 `3.2 GB` 可用空间（约 `1.5 GB` 下载），完整 IPSW 解压在线准备需约 `50 GB`（本地 IPSW 约 `39 GB`）
- **Android 12+**：建议关闭开发者选项中的“停用子进程限制”，避免容器后台被系统杀掉
- **应用格式**：仅支持未加密（已砸壳 / 自签名 / 开发者打包）的 `.ipa` 文件（不支持带 FairPlay 加密的 App Store 包）
- **共存说明**：使用包名 `dev.ipabox.app`，可与 `tiann/iDroid` 同机安装，但请勿同时运行两个容器

## 快速上手

1. 前往 [Releases](https://github.com/wkbin/IpaBox/releases/latest) 下载并安装最新 APK。
2. 首次打开按向导完成环境检测与运行时初始化。
3. 在主页点击 **导入安装 IPA**（或 **链接安装**）添加未加密 `.ipa`。
4. 点击应用图标直接启动，或添加到 Android 桌面快捷方式。

## 开发者调试

在 **设置** 中开启 **开发者调试桥** 后，可在电脑端联调：

```bash
adb forward tcp:8765 tcp:8765
curl -fsSL http://127.0.0.1:8765/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev
ipabox-dev build-run --project MyApp.xcodeproj --scheme MyApp
ipabox-dev logs -f
```

## 交流与反馈

- **交流 QQ 群**：`1078522768`（也可在应用内通过 **设置 → 交流 QQ 群** 一键跳转）
- **问题反馈**：在 [GitHub Issues](https://github.com/wkbin/IpaBox/issues) 或 QQ 群反馈时，请通过 **设置 → 分享诊断日志** 导出日志压缩包。

## 源码构建

- **Android JNI 原生库**：`ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-native.sh`
- **Guest 注入库与 `IPABoard.app`**：`ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-guest-opt.sh`
- **Release APK**：`powershell -ExecutionPolicy Bypass -File scripts/build-apk.ps1 -BuildType release`
- **Guest 守护进程（`arm64e`）**：`bash scripts/build-daemon.sh`

## 开源协议与致谢

基于 **GPL-3.0-or-later** 开源（[`LICENSE`](LICENSE)）。
- 底层基于 **[tiann/iDroid](https://github.com/tiann/iDroid)**、**[steelbrain/reims-vgpu](https://github.com/steelbrain/reims-vgpu)**、**[steelbrain/metal2vulkan](https://github.com/steelbrain/metal2vulkan)** 与 **Mesa Turnip / PanVK** 构建。
- 特别鸣谢与参考 **[Ma7moud3ly/IpaEngine](https://github.com/Ma7moud3ly/IpaEngine)** 在按需流式固件（`Lazy Store`）、轻量单应用宿主（`ipa-board`）、Android 返回手势桥接、LaunchServices 单应用增量注册及运行时精简方向上的优秀设计与开源实现。
