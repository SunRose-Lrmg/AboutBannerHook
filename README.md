# AboutBannerHook v1.1.0

1. 改用 `Instrumentation.callActivityOnResume` + 直接 Hook `OriginDeviceSettingsActivity.onResume` 双重触发，彻底修复 Android 14 / LSPosed 下 `Activity.onResume` 漏触发问题。
2. 优先扫描 `com.android.settings` 私有目录（含 `user/0` 与 `user_de/0`），规避 `uid=1000` 读取 `/sdcard/Pictures/` 的权限限制。
3. 视频模式内置强制无限循环（`setLooping(true)` + `OnCompletionListener` 兜底）、静音与居中铺满缩放，并拦截系统原版对 `VideoView` 源与监听器的覆写。
