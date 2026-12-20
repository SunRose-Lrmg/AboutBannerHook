# AboutBannerHook v1.2.0

1. 彻底弃用系统原生 `VideoView`（避开原版静态封面遮挡、SurfaceView 圆角裁切异常及重复 `stopPlayback()` 竞态），改在 `vv_origin_ocean_card_view` 顶层挂载独立 **`TextureView` + `MediaPlayer`** 渲染。
2. 通过 `FileInputStream.getFD()` 直传文件描述符播放，自动居中裁切（`CENTER_CROP`）铺满圆角卡片、强制无限循环、强制静音，并绑定 Activity `onPause`/`onDestroy` 自动释放。
3. 放宽页面匹配：只要 `com.android.settings` 中任意页面包含 `vv_origin_ocean_card_view` 即自动替换。
