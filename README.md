# 悬浮翻译

整屏悬浮翻译 Android App：下滑时译文消失，停滚后自动识别当前屏，在原文位置覆盖中文。适合看 WSJ 等英文新闻。

## 特点

- 只用录屏（MediaProjection）+ 悬浮窗，不用无障碍服务
- 双引擎：内置 ML Kit 离线翻译兜底 + 自备 OpenAI 兼容 API 保精度，离线先上屏、API 结果替换
- API Key 用 AndroidKeyStore AES/GCM 加密存储
- 悬浮球贴边吸附隐藏；外观自动/浅色/深色
- 并发 2/4/6/8（默认 6），停滚延迟默认 900ms（500–2000ms 可调）
- 仅 arm64，targetSdk 35（不支持明文 HTTP 的局域网 API 地址）

## 构建

GitHub Actions 自动构建：推送到 main 后在 Actions 页下载 APK artifact。

本地构建需要 JDK 17 与 Android SDK 35：

```bash
./gradlew assembleDebug
```

## 说明

- 首次使用需授予悬浮窗与录屏权限，离线模型首次需联网下载
- API 模式需在设置里填 Base URL、Key 与模型名
