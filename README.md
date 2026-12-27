# 剧享 TV (`tv-drama-player`)

面向 **TCL 智能电视 / Android TV** 的原生短剧大屏播放器，基于 **Kotlin + Jetpack Compose + Media3 (ExoPlayer) + Room SQLite** 构建。全部核心能力（多片源适配、协议签名、本地回环流媒体解密代理、断点续播与收藏）均在电视单机内原生运行，无需额外电脑或 NAS 网关。

---

## 核心功能

- **TCL / Android TV 遥控器深度适配**：同时声明 `LEANBACK_LAUNCHER` 与 `LAUNCHER`，兼容 TCL 灵控桌面及常规电视桌面；所有卡片与按钮支持 D-pad 方向键焦点缩放、高亮边框与返回键分级收起。
- **竖屏短剧大屏观影优化**：支持 **竖屏柔化背景 / 原始居中 / 全屏铺满** 三种画面模式、0.75x ~ 2.0x 倍速记忆、单集结束自动连播、单线路异常自动切换备用线路。
- **单机多片源可插拔架构 (`DramaSource`)**：
  - **单机原生片源**：内置匿名设备注册、多通道分集获取、流媒体取址与本地回环 `127.0.0.1` CENC AES-CTR 实时 Range 解密代理（支持下一集后台预热）。
  - **自定义 JSON 剧单源**：支持静态 `.json` 文件或动态 REST API（格式见 `docs/sample-catalog.json`）。
  - **本地 / U 盘目录源**：插 U 盘到电视后按 `<目录>/<剧名>/01.mp4` 自动扫描剧集与封面。
  - **内置体验源**：安装即可验证选集与播放流程。
- **本地持久化（Room SQLite + SharedPreferences）**：毫秒级记录观看集数与断点进度，支持首页“继续观看”横栏、追剧收藏夹、观看历史与片源配置持久化。

---

## 系统架构

### 整体分层

```mermaid
flowchart TD
    UI["UI 层 (Jetpack Compose TV)<br/>MainTvShell / HomeScreen / DetailScreen / SearchScreen / LibraryScreen / SettingsScreen"]
    Player["播放层 (Media3 ExoPlayer)<br/>TvPlayerScreen (倍速 / 画面模式 / 选集抽屉 / 线路容错)"]
    Repo["聚合仓储层<br/>DramaRepository"]
    Local["本地存储层<br/>Room SQLite (观看历史 / 收藏 / 自定义片源)<br/>AppPrefs (播放偏好 / 片源开关)"]
    SrcIface["可插拔片源接口<br/>DramaSource"]
    SrcHG["HongguoDramaSource<br/>(DeviceManager / Signers / ApiClient / LocalCencProxyServer / Mp4CencDecryptor)"]
    SrcJson["JsonApiDramaSource<br/>(HTTP JSON 剧单)"]
    SrcDir["LocalDirectoryDramaSource<br/>(本地 / U 盘目录)"]
    SrcDemo["DemoDramaSource<br/>(内置体验源)"]

    UI --> Repo
    UI --> Player
    Player --> Repo
    Player -. "HTTP Range (127.0.0.1)" .-> SrcHG
    Repo --> Local
    Repo --> SrcIface
    SrcIface --> SrcHG
    SrcIface --> SrcJson
    SrcIface --> SrcDir
    SrcIface --> SrcDemo
```

### 播放与解密数据流

1. **目录与搜索**：`HomeScreen` / `SearchScreen` 通过 `DramaRepository` 聚合所有已启用的 `DramaSource` 展示剧单。
2. **分集加载**：进入 `DetailScreen` 后调用 `DramaRepository.getDetail()` 获取完整分集列表；单机原生片源支持多通道与多机房自动回退，并将每集映射为本地回环代理地址（主线路优先 HEVC 硬解，备用线路回退 H.264，并附带 `next_vid` 预热参数）。
3. **流式解密与播放**：`TvPlayerScreen` 内的 Media3 `ExoPlayer` 通过 `OkHttpDataSource` 向 `LocalCencProxyServer` (`127.0.0.1:<port>`) 发起标准 HTTP/1.1 `Range` 请求；代理层探测远端 MP4 `moov` 并重建虚拟偏移，按需拉取分片并通过 `Mp4CencDecryptor` 在内存中实时完成 AES-CTR 解密后以 `206 Partial Content` 返回，支持任意拖拽 Seek；若远端 CDN 不支持 Range，则自动降级整集内存解密缓存。
4. **进度持久化**：播放过程中定时同步进度并在退出/切集时写入 Room `WatchHistoryEntity`。

### 目录结构

```text
app/src/main/java/com/tvdrama/player/
├── MainActivity.kt                        # TV 入口 Activity
├── TvDramaApp.kt                          # Application 生命周期与依赖装配
├── data/
│   ├── model/
│   │   └── DramaModels.kt                 # 剧集 / 分集 / 分类 / 画面模式等领域模型
│   ├── local/
│   │   ├── AppDatabase.kt                 # Room 数据库定义
│   │   ├── Entities.kt                    # 历史 / 收藏 / 片源配置表实体
│   │   ├── DramaDao.kt                    # Room DAO 接口
│   │   └── AppPrefs.kt                    # SharedPreferences 播放偏好与开关
│   └── source/
│       ├── DramaSource.kt                 # 标准片源抽象接口
│       ├── DramaRepository.kt             # 多片源聚合、进度与收藏管理
│       ├── DemoDramaSource.kt             # 内置体验片源
│       ├── JsonApiDramaSource.kt          # 标准 JSON 剧单片源
│       ├── LocalDirectoryDramaSource.kt   # 本地 / U 盘目录片源
│       └── hongguo/
│           ├── HongguoDramaSource.kt      # 单机原生片源实现
│           ├── HongguoDeviceManager.kt    # 匿名设备注册、持久化与 Cookie 管理
│           ├── HongguoSigners.kt          # 协议签名实现 (V3 / V5 / 551)
│           ├── Sm3.kt                     # 纯 Kotlin SM3 哈希实现
│           ├── HongguoApiClient.kt        # 目录 / 搜索 / 分集 / 播放取址与 Spade 解密
│           ├── LocalCencProxyServer.kt    # 127.0.0.1 HTTP Range 流式解密代理与预热
│           └── Mp4CencDecryptor.kt        # MP4 Box 重建与 CENC AES-CTR 解密器
└── ui/
    ├── theme/TvTheme.kt                   # 大屏深色主题与焦点配色
    ├── components/TvComponents.kt         # 适配 D-pad 焦点的 TV 通用组件
    ├── player/TvPlayerScreen.kt           # 全屏播放器、控制栏与选集抽屉
    └── screens/
        ├── MainTvShell.kt                 # 左侧导航栏与页面路由容器
        ├── HomeScreen.kt                  # 短剧大厅（继续观看 + 分类剧单）
        ├── DetailScreen.kt                # 剧集详情与分集网格
        ├── SearchScreen.kt                # 聚合搜索页
        ├── LibraryScreen.kt               # 追剧收藏与观看历史
        └── SettingsScreen.kt              # 播放偏好与自定义片源管理
```

---

## 怎么使用

### 1. 环境要求与编译 APK

构建环境要求：**JDK 17**、**Android SDK 34 (Build-Tools 34)**、**Gradle 8.7**。

- **方式 A：命令行编译**
  ```bash
  cd tv-drama-player
  gradle assembleDebug
  # 生成的 APK 路径：app/build/outputs/apk/debug/app-debug.apk
  ```
  如需构建 Release 包：
  ```bash
  gradle assembleRelease
  ```
- **方式 B：Android Studio 编译**
  使用 Android Studio 打开项目根目录，待 Gradle 同步完成后点击 `Build -> Build Bundle(s) / APK(s) -> Build APK(s)` 即可。

### 2. 安装到电视

- **U 盘安装（推荐）**：将 `app/build/outputs/apk/debug/app-debug.apk` 复制到 U 盘，插入电视 USB 接口，通过电视自带的“电视卫士 / 媒体中心 / 文件管理”找到 APK 点击安装。
- **局域网 ADB 无线安装**：在电视端进入 `设置 -> 系统 -> 关于 -> 连续点击版本号` 开启开发者模式与网络调试，确认电视局域网 IP 后在电脑终端执行：
  ```bash
  adb connect <电视IP>:5555
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```

### 3. 遥控器操作指南

#### 通用界面（大厅 / 详情 / 搜索 / 收藏 / 设置）
- **方向键**：在左侧导航栏、分类标签、剧集卡片、分集网格间移动焦点
- **OK / 确认键**：进入详情、开始播放或切换开关
- **返回键**：返回上一级页面

#### 全屏播放页
| 遥控器按键 | 功能 |
| --- | --- |
| `OK / 确认键 / 播放暂停键` | 暂停或继续播放，并唤出控制栏 |
| `左 / 右方向键` | 快退 10 秒 / 快进 10 秒 |
| `上方向键 / 菜单键` | 唤出或收起右侧全集选集抽屉 |
| `下方向键` | 唤出底部控制栏（上一集、下一集、选集、倍速、画面比例、退出） |
| `返回键` | 优先收起选集抽屉或控制栏；无浮层时保存当前进度并退出播放 |

### 4. 片源管理与扩展配置

在左侧导航栏进入 **片源与设置** 即可进行如下配置：

1. **播放偏好**：设置默认倍速（`0.75x / 1.0x / 1.25x / 1.5x / 2.0x`）、竖屏画面模式（`竖屏柔化背景 / 原始居中 / 全屏铺满`）及自动连播开关。
2. **单机原生源与设备刷新**：可随时启用/停用；首次使用会自动完成匿名设备注册，若遇到上游接口限流或空响应，可点击 **更换红果匿名设备** 一键刷新设备身份。
3. **添加自定义 JSON 剧单源**：选择类型 `JSON 剧单接口`，填入名称和 URL（如局域网 NAS 上的 `http://192.168.1.10:8080/catalog.json`）。剧单 JSON 结构参考 [docs/sample-catalog.json](docs/sample-catalog.json)。
4. **添加本地 / U 盘目录源**：选择类型 `本地/U盘目录`，填入电视可访问的目录路径（例如 `/storage/emulated/0/Movies/Dramas` 或 U 盘挂载路径），按如下层级存放视频即可自动识别：
   ```text
   <根目录>/
   └── 剧集名称/
       ├── cover.jpg      # 可选，剧集封面
       ├── 01.mp4
       ├── 02.mp4
       └── ...
   ```

### 5. 常见问题

- **进入详情页提示未获取到分集或播放加载失败**：请确认电视网络正常，并前往 `片源与设置` 点击 **更换红果匿名设备** 后重新进入详情页。
- **部分老旧电视无法硬解 HEVC (H.265)**：单机原生片源已自动配置主线路（HEVC）与备用线路（H.264），当主线路解码失败时播放器会自动切换到备用 H.264 线路。
- **U 盘本地目录无法读取**：请在电视系统应用权限中授予本应用存储访问权限，并确认路径指向实际挂载目录。

---

## 参考项目

本项目在开发过程中参考了以下开源项目：

- [zfdang/hongguo-open-player](https://github.com/zfdang/hongguo-open-player)
- [beilunyang/openhongguo](https://github.com/beilunyang/openhongguo)

---

## 免责声明

1. **仅供学习与技术研究**：本项目是一个开源的 Android TV 播放器技术实践项目，旨在探索 Jetpack Compose TV 大屏交互、Media3 (ExoPlayer) 播放优化、HTTP Range 代理与本地流媒体处理等技术，**仅供个人学习、测试与技术研究使用，严禁用于任何商业用途或非法用途**。
2. **不提供亦不存储任何影视内容**：本项目本身**不包含、不托管、不缓存、不分发**任何受版权保护的影视、短剧或音频视频文件；所有媒体内容均来源于用户自行配置的本地文件、自建服务或第三方公开网络接口，其版权归原权利人所有。
3. **合规责任自负**：使用者在下载、编译、部署或使用本软件及配置第三方片源时，须严格遵守所在国家与地区的法律法规及相关平台的服务条款，因使用本项目或不当配置所产生的一切法律风险与责任均由使用者自行承担，项目作者及贡献者不承担任何直接或连带责任。
4. **侵权处理**：如本仓库中的任何代码或文档涉嫌侵犯您的合法权益，请提交 Issue 或联系仓库维护者，经核实后将在第一时间予以修改或删除。
5. **无担保声明**：本软件按“现状（AS IS）”提供，不提供任何明示或暗示的担保（包括但不限于适销性、特定用途适用性或持续可用性）；第三方接口策略调整可能导致部分功能失效。

---

## 开源协议

本项目遵循 **GPL-3.0-only** 协议开源，详见源码文件头部的 SPDX 声明。
