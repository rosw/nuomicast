# NuomiCast (糯米投屏)

> 原 DroidDLNA，专为 Android 4.4 老电视优化的投屏 APP，集 DLNA DMP / DMS / DMC / DMR 四合一。

## ✨ 功能

- **DLNA 全协议支持**：DMP / DMS / DMC / DMR，投屏、推流、媒体服务器一体
- **自动扫描**：WiFi / 以太网自动发现局域网内的 UPnP / DLNA 设备
- **多引擎播放器**：ExoPlayer（默认首选，HLS/DASH）+ IjkPlayer（RTMP/RTSP 兜底）+ Android 原生 MediaPlayer
- **缩略图 / 浏览 / 控制**：图片、视频缩略图显示，播放进度实时控制
- **三架构同时构建**：`arm32` / `arm64` / `full`，从 Android 4.0.3 到新盒子通吃

## 🏗 技术栈

| 组件 | 版本 | 说明 |
|---|---|---|
| Gradle | 7.5 | wrapper bootstrap jar 官方独立分发 |
| AGP | 7.2.2 | 和 tvboxosc 同级的稳定版本 |
| JDK | 17 | AGP 7.x 硬要求 |
| compileSdk | 33 | 编译目标，和 minSdk 无关 |
| buildTools | 33.0.3 | macOS 26 兼容的 x86_64/arm64 通用二进制 |
| minSdk | 15 | 覆盖 Android 4.0.3+（目标设备 Android 4.4 无压力） |
| targetSdk | 28 | Android 9 时代网络策略 |
| Cling | 2.0 alpha1 | UPnP / DLNA 核心 |
| Jetty | 8.1.9 | HTTP / Server（内嵌） |
| ExoPlayer | 2.9.6 | HLS / DASH 默认首选引擎 |
| IjkPlayer | 0.8.8 | RTMP / RTSP / 兜底引擎 |

## 📦 构建产物

三方案 `productFlavors`，一次产出 6 个 APK：

| Flavor | ABIs | minSdk | 典型体积 | 目标设备 |
|---|---|---|---|---|
| **arm32** | `armeabi-v7a` | 15 | ~4.8MB | 老电视（你的 4.4 盒子走这个） |
| **arm64** | `arm64-v8a` | 21 | ~5.0MB | 新盒子（Android 5+ 64 位） |
| **full** | v7a + v8a | 15 | ~6.5MB | 通吃，自动选合适 ABI |

APK 命名规则：`NuomiCast-<debug|release>-<flavor>-v<版本号>.apk`

## 🔧 本地构建

```bash
# 克隆后打开 Android Studio 直接 Sync 即可编译
# 或命令行：

# Debug (跳过签名)
./gradlew assembleArm32Debug assembleArm64Debug assembleFullDebug

# Release (需要本地 KEYSTORE_BASE64 环境变量才会签名)
export KEYSTORE_BASE64=$(base64 -i app/nuomicast-release.jks | tr -d '\n ')
export KEYSTORE_PASSWORD=REDACTED
export KEY_ALIAS=nuomicast
export KEY_PASSWORD=REDACTED
./gradlew assembleArm32Release assembleArm64Release assembleFullRelease
```

## 🤖 GitHub Actions

[.github/workflows/build.yml](.github/workflows/build.yml) 用 matrix strategy 并行编译三个 flavor：

```mermaid
flowchart LR
    PUSH[push 到 main/master] --> MATRIX[matrix: full arm32 arm64]
    MATRIX --> F1[full build]
    MATRIX --> F2[arm32 build]
    MATRIX --> F3[arm64 build]
    F1 --> A1[Artifact: nuomicast-full]
    F2 --> A2[Artifact: nuomicast-arm32]
    F3 --> A3[Artifact: nuomicast-arm64]
```

### 配置 Release 签名

push 到 GitHub 仓库后，去 **Settings → Secrets and variables → Actions** 添加 4 个 secret：

| Secret | 值 |
|---|---|
| `KEYSTORE_BASE64` | release keystore 的 Base64 串 (`base64 -i app/nuomicast-release.jks \| tr -d '\n '`) |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key 密码 |

**没配 secrets 也不崩**，只是 release 输出未签名的调试版，debug build 不受影响。

## 🔐 Release 签名证书

```
Keystore:   app/nuomicast-release.jks
Alias:      nuomicast
有效期:      9125 天 (25 年)
算法:       RSA 2048 / SHA256withRSA

SHA1:       63:5F:5D:ED:12:96:01:4D:70:6C:F1:54:D2:B5:01:17:E3:F3:BB:95
SHA256:     01:04:11:B6:C9:69:6F:09:C3:01:09:F0:D5:DD:27:89:44:DB:3B:C2:6F:44:2D:E7:BB:2A:FF:B2:2C:40:03:B1
```

> **安全提醒**：keystore 文件和密码要存到密码管理器 + GitHub Secrets + 本地文件夹三份，丢了换证书会导致已安装 APP 无法覆盖升级。

## 📂 项目结构

```
DroidDLNA/
├── app/
│   ├── build.gradle            # productFlavors (arm32/arm64/full) + CI 签名配置
│   ├── libs/                   # Cling/Jetty/SLF4j + ExoPlayer/IjkPlayer jar
│   ├── nuomicast-release.jks   # Release 签名 (已 .gitignore)
│   └── src/main/
│       ├── jniLibs/
│       │   ├── armeabi-v7a/    # 老电视 IjkPlayer so (32 位)
│       │   └── arm64-v8a/      # 新盒子 IjkPlayer so (64 位)
│       ├── java/com/zxt/dlna/
│       │   ├── player/         # 播放器抽象层 (PlayerEngine + Exo + Ijk + Native)
│       │   └── ...
│       └── res/                # 中/英双语 strings.xml
├── .github/workflows/build.yml # GitHub Actions CI
├── build.gradle                # AGP 7.2.2 + maven 仓库
└── gradle/wrapper/             # Gradle 7.5 (已 commit)
```

## 🎯 播放器引擎选择策略

[PlayerEngineFactory](app/src/main/java/com/zxt/dlna/player/PlayerEngineFactory.java) 按 URI 自动选引擎：

| URI 特征 | 选择引擎 | 原因 |
|---|---|---|
| `.m3u8` (HLS) | **ExoPlayer** | DLNA 投屏主流格式，延迟低 |
| `.mpd` (DASH) | **ExoPlayer** | 自适应码率 |
| `rtmp://` / `rtsp://` | **IjkPlayer** | ExoPlayer 不支持 |
| 其他 HTTP/FILE | **ExoPlayer** | 默认首选 |
| 手动指定 | `engine=ijkplayer` / `engine=native` | 通过 Intent extra 降级 / 兜底 |

## 📄 License

原项目 Apache 2.0 / GPLv3，延续原作者许可。
