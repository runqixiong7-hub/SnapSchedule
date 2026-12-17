# SnapSchedule Android (截图日程聚合 App)

## 核心功能
1. **后台截图监听 (`ScreenshotOverlayService`)**：通过 `ContentObserver` 监听系统相册新增截图，自动在屏幕右侧弹出可拖拽悬浮图标（12 秒无操作自动收起）。
2. **一键提取日程 (`ScheduleExtractor`)**：点击悬浮图标后，自动调用 Gemini 2.5 Flash 视觉模型识别截图中的会议、行程、DDL 等日程信息并转为结构化数据。
3. **日程聚合界面 (`MainActivity`)**：使用 Jetpack Compose Material 3 构建，支持按「全部 / 今天 / 待办 / 已完成」筛选、完成打卡及一键写入手机系统日历。

## 构建与运行
1. 使用 **Android Studio**（Jellyfish / Koala 或更新版本）打开 `SnapScheduleAndroid` 目录。
2. 等待 Gradle 同步完成（需 JDK 17、Android SDK 34）。
3. 连接 Android 手机或启动模拟器点击 **Run** 安装。
4. 打开 App 后，授予「悬浮窗」与「相册读取」权限，并在右上角「设置」中填入 Gemini API Key 即可使用。
