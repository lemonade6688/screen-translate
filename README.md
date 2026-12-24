# 悬浮翻译（Screen Translator）0.3.3（versionCode 7）

安卓悬浮整屏自动翻译 App，为看 WSJ 等英文新闻设计：下滑时译文自动消失，
停滚稳定后自动截屏 OCR，把中文译文覆盖在原文位置；继续下滑重复这一过程。
核心定位只做悬浮翻译，不做粘贴翻译等旁支功能。

## 功能

- **停滚自动翻译**：MediaProjection 持续抓帧做哈希比对，滚动时隐藏译文层，
  画面稳定后自动识别翻译整屏。触发延迟默认 **900 ms**，滑杆可调 **500–2000 ms**（步进 100 ms）。
- **悬浮球（参考爱译客）**：半透明可拖动；单击展开菜单（自动开关 / 立即翻译 /
  引擎切换 / 设置 / 退出）；双击立即全屏翻译；长按框选区域翻译。
  拖动松手自动吸附到最近屏幕边缘，只露出约 1/3 小条并半透明，
  闲置几秒进一步淡化；点小条滑出完整悬浮球，再点展开菜单。
- **四种翻译引擎优先级模式（设置页单选）**：
  1. 离线先上屏 + API 后替换（默认）：先用内置离线模型快速上屏，API 结果回来后替换为更地道译文。
  2. API 优先 + 离线备用：优先 API，API 失败或不可用时回退离线模型。
  3. 仅内置离线：全程只用端侧模型，完全不出设备（需先下载中文离线模型）。
  4. 仅在线 API：只走 OpenAI 兼容接口。
- **内置离线引擎**：Google ML Kit 端侧英→简中翻译（`com.google.mlkit:translate:17.0.3`），
  **无需另装外部翻译 App**。英文为 ML Kit 内置枢轴语言，仅需下载中文远程模型：
  未下载时会尝试自动下载（等待上限 45 秒），离线内部并发固定 2 路、单段超时 8 秒。
- **API 引擎**：任意 OpenAI 兼容接口（自填 Base URL / API Key / 模型名），
  设置页可选并发上限 **2 / 4 / 6 / 8**（默认 **6**，`Prefs` 读取限幅 2–8），编号回填段落；
  建议使用 flash/mini 级快速模型（避免带思考链的推理模型拉长首段等待）。
- **缓存与外观**：译文按文本哈希缓存，回看不重复翻译；支持浅色/深色/跟随系统主题、
  衬线/黑体（兼容旧值 `SANS` 自动映射为 `SANS_MEDIUM`）、深浅色文字配色、蒙层强度、
  强遮挡深色卡片与译文字号缩放（0.8–1.4 倍）。
- **OCR**：ML Kit Text Recognition 拉丁字母 bundled 模型（`16.0.1`），模型随 APK 打包，端侧离线可用。

## 权限与隐私

- **不使用无障碍服务**（AccessibilityService），Manifest 与代码中均无相关声明；`android:allowBackup="false"`。
- 未设置 `usesCleartextTraffic`（targetSdk 35 默认禁止明文 HTTP 流量）：
  API Base URL 请使用 HTTPS；局域网自建的 `http://` 接口默认连不上。
- 源码 `AndroidManifest.xml` 共声明 5 项权限（APK 合并清单后还会由依赖库自动合入普通权限
  `ACCESS_NETWORK_STATE` 与 AndroidX 动态广播权限 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`），其中：
  - 需要用户手动授予/确认的特殊权限：**悬浮窗**（`SYSTEM_ALERT_WINDOW`）、
    **录制屏幕**（MediaProjection，每次启动服务由系统弹窗授权，可只授权单个 App）；
  - 普通声明权限：前台服务（`FOREGROUND_SERVICE`）、媒体投影前台服务类型
    （`FOREGROUND_SERVICE_MEDIA_PROJECTION`）、通知（`POST_NOTIFICATIONS`）、网络（`INTERNET`）。
- 截屏帧只在本机做 OCR；仅离线模式全程不出设备；API 模式只把 OCR 出的英文段落发给你自己配置的接口。
- **API Key 加密存储**：使用 AndroidKeyStore AES/GCM 加密后写入私有 `SharedPreferences`
  （密文键 `api_key_enc`，见 `KeyCrypto.kt`），绝不在日志输出 Key。
  从旧版本同签名覆盖升级时，旧明文键 `api_key` 会在首次读取时自动加密迁移并删除原明文。
  卸载重装会使 KeyStore 条目失效，需重新填写 Key。
- 前台服务常驻通知，可一键停止。

## 使用步骤

1. （可选离线引擎）首次使用内置离线翻译前保持设备联网，让中文模型自动下载完成
   （也可直接用 API 引擎，无需下载模型）。
2. （API 引擎）在主界面填 Base URL、API Key、模型名。
3. 主界面点「启动悬浮翻译」→ 按引导授予悬浮窗权限 → 系统弹窗授权录制屏幕 → 悬浮球出现。
4. 切到 WSJ / 浏览器等英文页面，停滚即自动翻译；双击悬浮球立即翻译；长按悬浮球框选区域翻译。

## 构建

- 版本：当前 **0.3.3（versionCode 7）**，minSdk 29 / targetSdk 35 / compileSdk 35，Java/Kotlin 17。
- 技术栈：Kotlin、Jetpack Compose（主界面/设置）、原生 View + WindowManager（悬浮球/菜单/覆盖层）、
  ML Kit Text Recognition + ML Kit Translate、OkHttp、Kotlin 协程。
- 环境：JDK 17 + Gradle 8.9（`gradle/wrapper` 已配 8.9）。工程已开启 `android.overridePathCheck=true`
  与 UTF-8，支持 Windows 中文路径。
- **本机路径配置**（不进版本库、不写死进项目级 `gradle.properties`）：
  - 项目根目录 `local.properties`：写 `sdk.dir`（如 `sdk.dir=D:/软件设计/work/sdk`）；
  - 环境变量 `JAVA_HOME` 指向 JDK 17，或在用户级 `C:\Users\<你>\.gradle\gradle.properties`
    中配置 `org.gradle.java.home`。
- 本地构建：Windows 运行 `.\gradlew.bat assembleDebug`。除标准 `app-debug.apk` 外，
  `app/build.gradle.kts` 末尾会自动复制一份 `app/build/outputs/apk/debug/悬浮翻译.apk`。
- GitHub Actions 云端构建（`.github/workflows/build.yml`）：push 或手动触发，
  JDK 17 + Gradle 8.9，产出 debug APK 作为 artifact 上传。
- 签名：当前 `assembleDebug` 使用 Android 默认 debug 签名；相同签名构建可直接覆盖安装并保留设置与已迁移的加密 Key。

## 主要设置项（`Prefs.kt` / SharedPreferences 文件 `settings`）

| 键名 | 默认值 | 范围/可选值 | 生效时机 | 存储 |
| --- | --- | --- | --- | --- |
| `engine_mode` | `OFFLINE_FIRST_API_REPLACE` | 4 种引擎模式枚举 | 立即 | 普通 prefs |
| `stable_delay_ms` | `900` | 500–2000 ms | 立即 | 普通 prefs |
| `api_concurrency` | `6` | 2–8（界面档位 2/4/6/8） | 立即 | 普通 prefs |
| `api_base_url` | `https://api.openai.com/v1` | HTTPS URL | 立即 | 普通 prefs |
| `api_key` / `api_key_enc` | 空（未配置） | 非空字符串 | 立即 | AES/GCM 密文存 `api_key_enc` |
| `api_model` | `gpt-4o-mini` | 模型名 | 立即 | 普通 prefs |
| `theme_mode` | `SYSTEM` | `SYSTEM` / `LIGHT` / `DARK` | 立即 | 普通 prefs |
| `overlay_font` | `SERIF` | `SERIF` / `SANS_MEDIUM`（兼容旧值 `SANS`） | 立即 | 普通 prefs |
| `font_scale` | `1.0` | 滑杆 0.8–1.4 | 立即 | 普通 prefs |
| `auto_enabled` | `true` | true/false | 立即 | 普通 prefs |

## 改代码前必读的坑

1. **本机路径别写进项目级 `gradle.properties`**：之前写死 `org.gradle.java.home=D:/...` 会让
   GitHub Actions（Ubuntu）和换机构建失败；已移除并加入 `.gitignore` 忽略 `local.properties` 与 `.gradle/`。
2. **改 API Key 存储别绕过迁移逻辑**：`api_key` 是旧版明文键，`api_key_enc` 才是当前密文键；
   不要把 `KeyCrypto.decrypt` 直接用于旧明文值（非 Base64 密文会解密失败返回空串）。
   修改加密逻辑必须保证「先成功加密写入密文键，再删除旧明文键」的顺序。
3. **并发与延迟有两层限制**：API 并发 UI 档位是 2/4/6/8、`Prefs` 限幅 2–8；离线引擎内部另有
   固定信号量 2 与单段 8 秒超时（`OfflineEngine.kt`），调 API 并发不会提高纯离线吞吐量。
4. **离线引擎是内置 ML Kit，不是外部 AIDL**：项目已无任何 `.aidl` 文件，不要再按历史文档引入
   offline-translator 外部依赖；中文模型首次使用需联网下载，英文无需单独模型。
5. **改配置后同步 `project.config.json`**：根目录的 `project.config.json` 是包名/版本/权限/配置项的
   单一事实源，可用 `项目配置通用流程/tools/project_config.py check` 做一致性体检。

## 已知限制

- 每次启动服务都要重新授权录屏（Android 系统规定，无法绕过）。
- 银行、DRM 视频等防截屏 App 抓到黑屏，无法翻译。
- 内置 APK 只打包 **`arm64-v8a`** ABI（`app/build.gradle.kts` 的 `abiFilters`）：
  x86/x86_64 模拟器默认装不上，调试模拟器需自行添加对应 ABI。
- 持续抓帧比对有少量电量开销；不用时从悬浮菜单或通知栏退出。
- 离线翻译质量取决于 ML Kit 端侧模型；OCR 对极小字号、复杂排版（多栏、图表内文字）准确率有限，
  译文覆盖层字号按原文段落高度估算并自动缩小适配。
- 旋转屏幕 / 分屏时捕获尺寸在服务启动时固定，旋转后建议重启服务。

## 版本备份

- 上一版本 `0.3.2`（含源码快照与可回退的 `悬浮翻译-v0.3.2.apk`）已备份到同级目录
  `D:\软件设计\悬浮翻译-备份-v0.3.2\`。
