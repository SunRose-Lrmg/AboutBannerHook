package com.local.aboutbannerhook;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.VideoView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AboutBannerHook";
    private static final String SETTINGS_PKG = "com.android.settings";
    private static final String CUSTOM_IMAGE_TAG = "about_banner_custom_image_view";
    private static final String CUSTOM_VIDEO_TAG = "about_banner_custom_texture_view";
    private static final String LOG_FILE = "about_banner.log";

    private static final String[] IMAGE_NAMES = new String[]{
            "about_banner.png",
            "about_banner.jpg",
            "about_banner.jpeg",
            "about_banner.webp"
    };
    private static final String VIDEO_NAME = "about_banner.mp4";

    private static final String[] STATIC_SEARCH_DIRS = new String[]{
            "/data/user/0/com.android.settings/files",
            "/data/user_de/0/com.android.settings/files",
            "/storage/emulated/0/Pictures",
            "/storage/emulated/0/Download"
    };

    private static final AtomicBoolean HOOKED = new AtomicBoolean(false);
    private static final WeakHashMap<Activity, String> APPLIED_IMAGE_KEY = new WeakHashMap<>();
    private static final WeakHashMap<Activity, TexturePlayerController> VIDEO_PLAYERS = new WeakHashMap<>();

    private static final class BannerSource {
        final boolean isVideo;
        final String cacheKey;
        final File directFile;
        final Uri mediaUri;

        BannerSource(boolean isVideo, String cacheKey, File directFile, Uri mediaUri) {
            this.isVideo = isVideo;
            this.cacheKey = cacheKey;
            this.directFile = directFile;
            this.mediaUri = mediaUri;
        }
    }

    private static final class TexturePlayerController implements TextureView.SurfaceTextureListener {
        private final Context appCtx;
        private final TextureView textureView;
        private BannerSource source;
        private MediaPlayer mediaPlayer;
        private Surface surface;
        private boolean prepared = false;
        private boolean pausedByActivity = false;
        private boolean released = false;
        private int videoWidth = 0;
        private int videoHeight = 0;

        TexturePlayerController(Context ctx, TextureView tv, BannerSource src) {
            this.appCtx = ctx.getApplicationContext();
            this.textureView = tv;
            this.source = src;
            this.textureView.setSurfaceTextureListener(this);
        }

        String getCacheKey() {
            return source != null ? source.cacheKey : "";
        }

        void startIfReady() {
            pausedByActivity = false;
            if (released) {
                return;
            }
            if (mediaPlayer != null) {
                if (prepared) {
                    try {
                        if (!mediaPlayer.isPlaying()) {
                            mediaPlayer.start();
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }
            if (textureView.isAvailable()) {
                SurfaceTexture st = textureView.getSurfaceTexture();
                if (st != null) {
                    startWithSurfaceTexture(st);
                }
            }
        }

        void pausePlayback() {
            pausedByActivity = true;
            if (mediaPlayer != null && prepared) {
                try {
                    if (mediaPlayer.isPlaying()) {
                        mediaPlayer.pause();
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        void updateSource(BannerSource newSrc) {
            releasePlayerOnly();
            this.source = newSrc;
            this.released = false;
            startIfReady();
        }

        void releaseAll() {
            released = true;
            releasePlayerOnly();
        }

        private void releasePlayerOnly() {
            prepared = false;
            videoWidth = 0;
            videoHeight = 0;
            if (mediaPlayer != null) {
                try {
                    mediaPlayer.stop();
                } catch (Throwable ignored) {
                }
                try {
                    mediaPlayer.release();
                } catch (Throwable ignored) {
                }
                mediaPlayer = null;
            }
            if (surface != null) {
                try {
                    surface.release();
                } catch (Throwable ignored) {
                }
                surface = null;
            }
        }

        private void startWithSurfaceTexture(SurfaceTexture st) {
            if (released || source == null) {
                return;
            }
            releasePlayerOnly();
            try {
                final MediaPlayer mp = new MediaPlayer();
                surface = new Surface(st);
                mp.setSurface(surface);
                mp.setLooping(true);
                mp.setVolume(0f, 0f);

                mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                    @Override
                    public void onVideoSizeChanged(MediaPlayer player, int width, int height) {
                        if (width > 0 && height > 0) {
                            videoWidth = width;
                            videoHeight = height;
                            applyCenterCropTransform();
                        }
                    }
                });

                mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                    @Override
                    public void onPrepared(MediaPlayer player) {
                        if (released || player != mediaPlayer) {
                            return;
                        }
                        prepared = true;
                        videoWidth = player.getVideoWidth();
                        videoHeight = player.getVideoHeight();
                        applyCenterCropTransform();
                        try {
                            player.setLooping(true);
                            player.setVolume(0f, 0f);
                            if (!pausedByActivity) {
                                player.start();
                            }
                            logLine(appCtx, "TextureView MediaPlayer prepared & started: "
                                    + videoWidth + "x" + videoHeight
                                    + " in view " + textureView.getWidth() + "x" + textureView.getHeight());
                        } catch (Throwable t) {
                            logLine(appCtx, "MediaPlayer start failed: " + t);
                        }
                    }
                });

                mp.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                    @Override
                    public boolean onInfo(MediaPlayer player, int what, int extra) {
                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                            logLine(appCtx, "TextureView first video frame rendered!");
                        }
                        return false;
                    }
                });

                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override
                    public void onCompletion(MediaPlayer player) {
                        if (!released && !pausedByActivity) {
                            try {
                                player.seekTo(0);
                                player.start();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });

                mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                    @Override
                    public boolean onError(MediaPlayer player, int what, int extra) {
                        logLine(appCtx, "TextureView MediaPlayer error: what=" + what + ", extra=" + extra);
                        return true;
                    }
                });

                if (source.directFile != null) {
                    FileInputStream fis = new FileInputStream(source.directFile);
                    try {
                        mp.setDataSource(fis.getFD());
                    } finally {
                        try {
                            fis.close();
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (source.mediaUri != null) {
                    mp.setDataSource(appCtx, source.mediaUri);
                } else {
                    mp.release();
                    return;
                }

                mediaPlayer = mp;
                mp.prepareAsync();
                logLine(appCtx, "TextureView prepareAsync: " + source.cacheKey);
            } catch (Throwable t) {
                logLine(appCtx, "TextureView init MediaPlayer failed: " + t);
                releasePlayerOnly();
            }
        }

        private void applyCenterCropTransform() {
            int viewW = textureView.getWidth();
            int viewH = textureView.getHeight();
            if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
                return;
            }
            float viewRatio = (float) viewW / (float) viewH;
            float videoRatio = (float) videoWidth / (float) videoHeight;
            float scaleX = 1.0f;
            float scaleY = 1.0f;
            if (videoRatio > viewRatio) {
                scaleX = videoRatio / viewRatio;
            } else {
                scaleY = viewRatio / videoRatio;
            }
            Matrix matrix = new Matrix();
            matrix.setScale(scaleX, scaleY, viewW / 2.0f, viewH / 2.0f);
            textureView.setTransform(matrix);
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
            startWithSurfaceTexture(st);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
            applyCenterCropTransform();
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            releasePlayerOnly();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !SETTINGS_PKG.equals(lpparam.packageName)) {
            return;
        }
        if (!HOOKED.compareAndSet(false, true)) {
            return;
        }

        hookInstrumentationLifecycle();
        hookStockVideoViewGuard();

        XposedBridge.log(TAG + ": v1.2.0 active (TextureView+MediaPlayer) in " + lpparam.processName);
    }

    private void hookInstrumentationLifecycle() {
        try {
            XposedHelpers.findAndHookMethod(
                    Instrumentation.class,
                    "callActivityOnResume",
                    Activity.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof Activity) {
                                scheduleApply((Activity) param.args[0]);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook callActivityOnResume failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    Instrumentation.class,
                    "callActivityOnPause",
                    Activity.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof Activity) {
                                TexturePlayerController ctrl = VIDEO_PLAYERS.get((Activity) param.args[0]);
                                if (ctrl != null) {
                                    ctrl.pausePlayback();
                                }
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook callActivityOnPause failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    Instrumentation.class,
                    "callActivityOnDestroy",
                    Activity.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof Activity) {
                                Activity act = (Activity) param.args[0];
                                TexturePlayerController ctrl = VIDEO_PLAYERS.remove(act);
                                if (ctrl != null) {
                                    ctrl.releaseAll();
                                }
                                APPLIED_IMAGE_KEY.remove(act);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook callActivityOnDestroy failed: " + t);
        }
    }

    private void hookStockVideoViewGuard() {
        XC_MethodHook suppressStockVideo = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!(param.thisObject instanceof VideoView)) {
                    return;
                }
                VideoView vv = (VideoView) param.thisObject;
                if (!isTargetOceanVideoView(vv)) {
                    return;
                }
                BannerSource src = findBanner(vv.getContext());
                if (src != null) {
                    vv.setVisibility(View.GONE);
                    param.setResult(null);
                }
            }
        };

        String[] guarded = new String[]{"setVideoURI", "setVideoPath", "start"};
        for (String m : guarded) {
            try {
                XposedBridge.hookAllMethods(VideoView.class, m, suppressStockVideo);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": hook VideoView." + m + " failed: " + t);
            }
        }
    }

    private static boolean isTargetOceanVideoView(View view) {
        if (view == null) {
            return false;
        }
        Context ctx = view.getContext();
        if (ctx == null) {
            return false;
        }
        int targetId = ctx.getResources().getIdentifier("vv_origin_ocean", "id", SETTINGS_PKG);
        return targetId != 0 && view.getId() == targetId;
    }

    private static void scheduleApply(final Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        if (decor == null) {
            return;
        }
        decor.post(new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyBannerIfPresent(act);
                }
            }
        });
    }

    private static void applyBannerIfPresent(Activity act) {
        try {
            int cardId = act.getResources().getIdentifier("vv_origin_ocean_card_view", "id", SETTINGS_PKG);
            if (cardId == 0) {
                return;
            }
            View cardViewRaw = act.findViewById(cardId);
            if (!(cardViewRaw instanceof ViewGroup)) {
                return;
            }
            ViewGroup cardView = (ViewGroup) cardViewRaw;
            int videoId = act.getResources().getIdentifier("vv_origin_ocean", "id", SETTINGS_PKG);
            int fallbackImgId = act.getResources().getIdentifier("iv_origin_ocean", "id", SETTINGS_PKG);
            int logoId = act.getResources().getIdentifier("iv_origin_logo", "id", SETTINGS_PKG);

            View videoRaw = videoId != 0 ? act.findViewById(videoId) : null;
            VideoView stockVideoView = (videoRaw instanceof VideoView) ? (VideoView) videoRaw : null;
            View fallbackImg = fallbackImgId != 0 ? act.findViewById(fallbackImgId) : null;
            View logoImg = logoId != 0 ? act.findViewById(logoId) : null;

            BannerSource src = findBanner(act);
            if (src == null) {
                logLine(act, "matched " + act.getClass().getSimpleName() + ", but no custom banner found");
                return;
            }

            if (!src.isVideo) {
                applyImageBanner(act, cardView, stockVideoView, fallbackImg, logoImg, src);
            } else {
                applyTextureVideoBanner(act, cardView, stockVideoView, fallbackImg, logoImg, src);
            }
        } catch (Throwable t) {
            logLine(act, "applyBannerIfPresent error: " + t);
        }
    }

    private static void hideStockViews(ViewGroup cardView, VideoView stockVideoView, View fallbackImg, View logoImg, String keepTag) {
        if (stockVideoView != null) {
            try {
                stockVideoView.stopPlayback();
            } catch (Throwable ignored) {
            }
            stockVideoView.setVisibility(View.GONE);
        }
        if (fallbackImg != null) {
            fallbackImg.setVisibility(View.GONE);
        }
        if (logoImg != null) {
            logoImg.setVisibility(View.GONE);
        }
        for (int i = 0; i < cardView.getChildCount(); i++) {
            View child = cardView.getChildAt(i);
            if (child != null && !keepTag.equals(child.getTag())) {
                child.setVisibility(View.GONE);
            }
        }
    }

    private static void applyImageBanner(
            Activity act,
            ViewGroup cardView,
            VideoView stockVideoView,
            View fallbackImg,
            View logoImg,
            BannerSource src
    ) {
        TexturePlayerController oldCtrl = VIDEO_PLAYERS.remove(act);
        if (oldCtrl != null) {
            oldCtrl.releaseAll();
        }

        int targetHeight = resolveTargetHeight(act, cardView, stockVideoView);
        hideStockViews(cardView, stockVideoView, fallbackImg, logoImg, CUSTOM_IMAGE_TAG);
        cardView.setVisibility(View.VISIBLE);
        cardView.setClipToOutline(true);

        ImageView customIv = cardView.findViewWithTag(CUSTOM_IMAGE_TAG);
        String prevKey = APPLIED_IMAGE_KEY.get(act);
        if (customIv != null && src.cacheKey.equals(prevKey)) {
            customIv.setVisibility(View.VISIBLE);
            customIv.bringToFront();
            return;
        }

        Bitmap bmp = decodeScaledBitmap(act, src, 1440);
        if (bmp == null) {
            logLine(act, "failed to decode bitmap: " + src.cacheKey);
            return;
        }

        if (customIv == null) {
            customIv = new ImageView(act);
            customIv.setTag(CUSTOM_IMAGE_TAG);
            customIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            customIv.setAdjustViewBounds(false);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    targetHeight
            );
            cardView.addView(customIv, lp);
        } else {
            ViewGroup.LayoutParams lp = customIv.getLayoutParams();
            if (lp != null && lp.height != targetHeight) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = targetHeight;
                customIv.setLayoutParams(lp);
            }
        }

        customIv.setImageBitmap(bmp);
        customIv.setVisibility(View.VISIBLE);
        customIv.bringToFront();
        APPLIED_IMAGE_KEY.put(act, src.cacheKey);
        logLine(act, "applied custom image in " + act.getClass().getSimpleName()
                + ": " + src.cacheKey + " (" + bmp.getWidth() + "x" + bmp.getHeight() + ")");
    }

    private static void applyTextureVideoBanner(
            Activity act,
            ViewGroup cardView,
            VideoView stockVideoView,
            View fallbackImg,
            View logoImg,
            BannerSource src
    ) {
        APPLIED_IMAGE_KEY.remove(act);
        int targetHeight = resolveTargetHeight(act, cardView, stockVideoView);
        hideStockViews(cardView, stockVideoView, fallbackImg, logoImg, CUSTOM_VIDEO_TAG);

        cardView.setVisibility(View.VISIBLE);
        cardView.setClipToOutline(true);

        TextureView customTv = cardView.findViewWithTag(CUSTOM_VIDEO_TAG);
        TexturePlayerController ctrl = VIDEO_PLAYERS.get(act);

        if (customTv == null) {
            customTv = new TextureView(act);
            customTv.setTag(CUSTOM_VIDEO_TAG);
            customTv.setOpaque(true);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    targetHeight
            );
            cardView.addView(customTv, lp);
            ctrl = new TexturePlayerController(act, customTv, src);
            VIDEO_PLAYERS.put(act, ctrl);
            logLine(act, "mounted TextureView (" + targetHeight + "px) in "
                    + act.getClass().getSimpleName() + " for " + src.cacheKey);
        } else {
            ViewGroup.LayoutParams lp = customTv.getLayoutParams();
            if (lp != null && lp.height != targetHeight) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = targetHeight;
                customTv.setLayoutParams(lp);
            }
            if (ctrl == null) {
                ctrl = new TexturePlayerController(act, customTv, src);
                VIDEO_PLAYERS.put(act, ctrl);
            } else if (!src.cacheKey.equals(ctrl.getCacheKey())) {
                ctrl.updateSource(src);
            }
        }

        customTv.setVisibility(View.VISIBLE);
        customTv.bringToFront();
        ctrl.startIfReady();
    }

    private static int resolveTargetHeight(Activity act, ViewGroup cardView, VideoView stockVideoView) {
        if (cardView.getHeight() > 0) {
            return cardView.getHeight();
        }
        if (stockVideoView != null) {
            if (stockVideoView.getHeight() > 0) {
                return stockVideoView.getHeight();
            }
            ViewGroup.LayoutParams vLp = stockVideoView.getLayoutParams();
            if (vLp != null && vLp.height > 0) {
                return vLp.height;
            }
        }
        ViewGroup.LayoutParams cardLp = cardView.getLayoutParams();
        if (cardLp != null && cardLp.height > 0) {
            return cardLp.height;
        }
        float density = act.getResources().getDisplayMetrics().density;
        return Math.round(206f * density);
    }

    private static List<File> collectSearchDirs(Context ctx) {
        Set<String> seen = new LinkedHashSet<>();
        List<File> dirs = new ArrayList<>();
        try {
            File appFiles = ctx.getFilesDir();
            if (appFiles != null && seen.add(appFiles.getAbsolutePath())) {
                dirs.add(appFiles);
            }
        } catch (Throwable ignored) {
        }
        try {
            Context deCtx = ctx.createDeviceProtectedStorageContext();
            File deFiles = deCtx != null ? deCtx.getFilesDir() : null;
            if (deFiles != null && seen.add(deFiles.getAbsolutePath())) {
                dirs.add(deFiles);
            }
        } catch (Throwable ignored) {
        }
        for (String path : STATIC_SEARCH_DIRS) {
            if (seen.add(path)) {
                dirs.add(new File(path));
            }
        }
        return dirs;
    }

    private static BannerSource findBanner(Context ctx) {
        if (ctx == null) {
            return null;
        }
        List<File> dirs = collectSearchDirs(ctx);

        for (File dir : dirs) {
            if (dir == null) {
                continue;
            }
            for (String name : IMAGE_NAMES) {
                File f = new File(dir, name);
                if (f.isFile() && f.canRead() && f.length() > 0L) {
                    String key = "img:" + f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
                    return new BannerSource(false, key, f, null);
                }
            }
        }

        for (File dir : dirs) {
            if (dir == null) {
                continue;
            }
            File f = new File(dir, VIDEO_NAME);
            if (f.isFile() && f.canRead() && f.length() > 0L) {
                String key = "vid:" + f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
                return new BannerSource(true, key, f, null);
            }
        }

        BannerSource msImg = queryMediaStore(ctx, false);
        if (msImg != null) {
            return msImg;
        }
        return queryMediaStore(ctx, true);
    }

    private static BannerSource queryMediaStore(Context ctx, boolean isVideo) {
        Cursor c = null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            Uri table = isVideo ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] proj = new String[]{
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED
            };
            String sel;
            String[] args;
            if (isVideo) {
                sel = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
                args = new String[]{VIDEO_NAME};
            } else {
                sel = MediaStore.MediaColumns.DISPLAY_NAME + " IN (?,?,?,?)";
                args = IMAGE_NAMES;
            }
            c = cr.query(table, proj, sel, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                String name = c.getString(1);
                long size = c.getLong(2);
                long mod = c.getLong(3);
                if (size > 0L) {
                    Uri uri = ContentUris.withAppendedId(table, id);
                    String key = (isVideo ? "ms_vid:" : "ms_img:") + id + "|" + name + "|" + size + "|" + mod;
                    return new BannerSource(isVideo, key, null, uri);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static InputStream openSourceStream(Context ctx, BannerSource src) throws Exception {
        if (src.directFile != null) {
            return new FileInputStream(src.directFile);
        }
        if (src.mediaUri != null) {
            return ctx.getContentResolver().openInputStream(src.mediaUri);
        }
        return null;
    }

    private static Bitmap decodeScaledBitmap(Context ctx, BannerSource src, int maxEdge) {
        InputStream boundsIn = null;
        InputStream decodeIn = null;
        InputStream exifIn = null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            boundsIn = openSourceStream(ctx, src);
            if (boundsIn == null) {
                return null;
            }
            BitmapFactory.decodeStream(boundsIn, null, opts);
            boundsIn.close();
            boundsIn = null;

            int inSample = 1;
            int w = opts.outWidth;
            int h = opts.outHeight;
            while (w / inSample > maxEdge * 2 || h / inSample > maxEdge * 2) {
                inSample *= 2;
            }

            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = inSample;
            decodeOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            decodeIn = openSourceStream(ctx, src);
            if (decodeIn == null) {
                return null;
            }
            Bitmap raw = BitmapFactory.decodeStream(decodeIn, null, decodeOpts);
            if (raw == null) {
                return null;
            }

            int degrees = 0;
            try {
                exifIn = openSourceStream(ctx, src);
                if (exifIn != null) {
                    ExifInterface exif = new ExifInterface(exifIn);
                    int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                    if (orient == ExifInterface.ORIENTATION_ROTATE_90) {
                        degrees = 90;
                    } else if (orient == ExifInterface.ORIENTATION_ROTATE_180) {
                        degrees = 180;
                    } else if (orient == ExifInterface.ORIENTATION_ROTATE_270) {
                        degrees = 270;
                    }
                }
            } catch (Throwable ignored) {
            }

            if (degrees != 0) {
                Matrix m = new Matrix();
                m.postRotate(degrees);
                Bitmap rotated = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
                if (rotated != raw) {
                    raw.recycle();
                }
                return rotated;
            }
            return raw;
        } catch (Throwable t) {
            logLine(ctx, "decodeScaledBitmap failed: " + t);
            return null;
        } finally {
            closeQuietly(boundsIn);
            closeQuietly(decodeIn);
            closeQuietly(exifIn);
        }
    }

    private static void closeQuietly(InputStream is) {
        if (is != null) {
            try {
                is.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void logLine(Context ctx, String msg) {
        XposedBridge.log(TAG + ": " + msg);
        if (ctx == null) {
            return;
        }
        FileOutputStream fos = null;
        try {
            File f = new File(ctx.getCacheDir(), LOG_FILE);
            boolean append = !f.exists() || f.length() < 64 * 1024;
            fos = new FileOutputStream(f, append);
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            fos.write(("[" + ts + "] " + msg + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
