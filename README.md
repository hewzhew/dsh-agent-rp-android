# Agent RP Android Spike

这是基于 [DSHA](https://github.com/qiannianhuanxiang/DSHA) 的本地加固技术验证 fork，用原生 Android 壳在 arm64 设备中启动固定版本的 DeepSeek Harness 与 Agent RP。当前只用于本地研究，不提供发布版 APK。

长期结构以通用 DSH Mobile Host 为核心；Agent RP 与可选的酒馆兼容层均通过 DSH 能力接入，不直接依赖 Android 实现。详见 [Mobile Host architecture](docs/mobile-host-architecture.md)。

## 当前范围

- 原生 Android 配置、安装、启动与 WebView 界面。
- WebView 通过系统文件选择器读取用户明确选择的角色卡等文件。
- App 私有目录中的 PRoot + Ubuntu 24.04.4 arm64。
- Node.js 24.19.0、pnpm 11.19.0，以及基于 DeepSeek Harness 0.1.1-rc.2 的 Agent Host runner `0.1.1-rc.2.1`。
- 内置 Agent RP `0.0.0-rc.248`，提交 `e974e9f8964e4892f223474cbacc8fedcf7c368c`。
- Android 前台服务监督唯一的 DSH Web 进程。
- 随 DSH 进程启停的版本化 loopback 原生能力发现端点，以及随 APK 固定的 DSH provider。

不包含 Termux、Shizuku、设备 Shell、局域网代理、外部文件提供器、明文备份或 rootfs 看门狗。

## 安全模型

- DSH 只监听 `127.0.0.1`，WebView 只允许当前 loopback 端口留在应用内。
- 原生能力发现端点只发布无敏感信息的只读清单，不向 WebView 注入 JavaScript 接口。
- 外部 HTTPS 链接交给系统浏览器；非 HTTPS 外部导航被阻止。
- API Key 由 Android Keystore 加密保存，只通过 `ProcessBuilder.environment()` 交给 DSH 子进程。
- API Key 不写入 shell 命令、`.env`、日志或重启脚本。
- Ubuntu 与 Node 可以从多个镜像下载，但必须匹配运行时清单中的官方 SHA-256 才会解压。
- Agent RP 与 Native Host tarball 随 APK 签名、校验固定 SHA-256，并保留在 profile 私有目录供后续插件管理复用。
- 应用标识为 `com.dsh.agentrp.preview`，可与社区 DSHA 并存。

## 本地构建

需要 JDK 17 或 21、Android SDK Platform 36 与 Build Tools 35.0.0。项目自带 Gradle 8.14.3 Wrapper，不包含本机 SDK/JDK 绝对路径。

```powershell
$env:JAVA_HOME = "<JDK 21>"
$env:ANDROID_HOME = "<Android SDK>"
.\gradlew.bat :app:assembleRealDebug
```

`preBuild` 会自动运行 `verifyRuntimePolicy`，检查 loopback 绑定、禁止的旧桥接代码以及内置 Agent RP 摘要。

无需连接设备即可构建并检查独立运行 APK 的包名、arm64 PRoot 与内置 Agent RP/Native Host 资源闭包：`./scripts/verify-standalone-apk.ps1`。

Agent RP 日常开发使用独立的 `dev` 应用，直接连接电脑上的 DSH 和本地 `dsh-agent-rp` 源码，不启动 PRoot。先在一个终端启动开发服务，再在另一个终端安装或更新开发 APK：

```powershell
.\scripts\start-agent-rp-dev.ps1
.\scripts\install-agent-rp-dev.ps1
```

连接真机与模拟器进行协同时，使用一个持续运行的模拟器入口即可：

```powershell
.\scripts\start-agent-rp-emulator-dev.ps1
```

该入口默认只选择项目专用的 `dsh_mobile` AVD；若它尚不存在且 Android 36 Google APIs x86_64 镜像已经安装，脚本会创建一次。Dev App 默认使用 `zh-CN`，可用 `-AppLocale en-US` 等语言标签覆盖。真机可以保持连接且不会被操作。首次运行会安装 Dev 壳，之后 Agent RP Web 源码通过 HMR 更新，不再重装 APK。仅在 Android 原生代码变化后传入 `-Reinstall`。也可以向两个基础脚本传入明确的 `-Serial emulator-5554`，避免多设备环境中的隐式选择。

开发版的包名带 `.dev` 后缀，脚本只使用 `adb install -r` 和 USB reverse，不会卸载应用或清除真实版数据。该模式把目录选择固定为 DSH 的浏览器内流程，避免 USB reverse 被误判为电脑本地操作者。

若已启动 x86_64 Android 模拟器，可以构建并验收不含 PRoot 的 mock flavor：

```powershell
.\scripts\smoke-mock.ps1 -Serial emulator-5554
```

脚本拒绝任何非模拟器设备，清除桌面端口映射后从设备内验证前台服务、loopback HTTP 与 WebView 页面，并在强制停止后重复一次冷启动；截图写入忽略提交的 `build/dsha-mock-smoke.png`。

## 限制

- 当前 APK 仅包含 `arm64-v8a` PRoot 运行时。
- x86_64 模拟器不能执行真实 PRoot；请使用 `mockDebug` 验收原生界面、前台服务和 loopback WebView 链路。
- 技术验证阶段不自动安装到真机、不覆盖其他应用，也不配置发布签名。
