# Recorder Mark

安卓录音打点 App。录制中一键打点并写文字，音频与打点文件落到公共目录。

## 做什么

- 后台录音（前台服务，切出去也不断）
- 录音中一键打点 + 输入文字（内联输入条，不打断录音界面）
- 停止时给录音命名：`YYYY-MM-DD_HHmmss_场合_主题.m4a`
- 同名 `.marks.json` 记录打点（毫秒整数时间戳）

**不做**：转写、摘要、AI、账号、云同步。App 只负责忠实采集，理解交给电脑侧管线。

## 装

去 [Releases](https://github.com/puremapping/recorder-mark-app/releases) 下载 latest 的 `.apk`，手机上允许「安装未知来源应用」后安装。

## 编

需要 JDK 17+、Android SDK（platform 35 / build-tools 35.0.0）。

```
# local.properties 写 sdk.dir 指向你的 Android SDK
./gradlew :app:assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。

## 打点文件格式

```json
{
  "audio": "2026-10-25_185918_AI分享会.m4a",
  "duration_ms": 2693946,
  "marks": [
    {"ms": 542484, "text": "定任务，制定自己的benchmark"}
  ]
}
```

`ms` 是相对录音起点的毫秒数。
