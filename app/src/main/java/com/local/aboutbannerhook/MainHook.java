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
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.provider.MediaStore;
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
    private static final String TARGET_ACTIVITY = "com.vivo.settings.deviceinfo.OriginDeviceSettingsActivity";
    private static final String CUSTOM_IMAGE_TAG = "about_banner_custom_image_view";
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
    private static final ThreadLocal<Boolean> INTERNAL_VIDEO_CALL = new ThreadLocal<>();
    private static final WeakHashMap<Activity, String> APPLIED_KEY = new WeakHashMap<>();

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

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !SETTINGS_PKG.equals(lpparam.packageName)) {
            return;
        }
        if (!HOOKED.compareAndSet(false, true)) {
            return;
        }

        hookActivityLifecycle(lpparam.classLoader);
        hookVideoView();

        XposedBridge.log(TAG + ": v1.1.0 active in " + lpparam.processName);
    }

    private void hookActivityLifecycle(ClassLoader classLoader) {
        // 1. Instrumentation.callActivityOnResume：所有 Activity 恢复的必经系统入口，不受子类覆写/内联影响
        try {
            XposedHelpers.findAndHookMethod(
                    Instrumentation.class,
                    "callActivityOnResume",
                    Activity.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof Activity) {
                                handleActivityResumed((Activity) param.args[0], "Instrumentation");
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Instrumentation.callActivityOnResume failed: " + t);
        }

        // 2. 直接 Hook 目标 Activity 类（若存在）作为双保险
        try {
            Class<?> targetCls = XposedHelpers.findClassIfExists(TARGET_ACTIVITY, classLoader);
            if (targetCls != null) {
                XposedBridge.hookAllMethods(targetCls, "onResume", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof Activity) {
                            handleActivityResumed((Activity) param.thisObject, "TargetActivity");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook OriginDeviceSettingsActivity.onResume failed: " + t);
        }
    }

    private static void handleActivityResumed(Activity act, String source) {
        if (act == null || !TARGET_ACTIVITY.equals(act.getClass().getName())) {
            return;
        }
        logLine(act, "entered OriginDeviceSettingsActivity via " + source);
        scheduleApply(act);
    }

    private void hookVideoView() {
        XC_MethodHook blockExternalWhenCustomHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(INTERNAL_VIDEO_CALL.get())) {
                    return;
                }
                if (!(param.thisObject instanceof VideoView)) {
                    return;
                }
                VideoView vv = (VideoView) param.thisObject;
                if (!isTargetOceanVideoView(vv)) {
                    return;
                }
                BannerSource src = findBanner(vv.getContext());
                if (src == null) {
                    return;
                }
                if (!src.isVideo) {
                    vv.setVisibility(View.GONE);
                }
                // 存在自定义图片或视频时，拦截系统原版对 VideoView 源和监听器的覆写
                param.setResult(null);
            }
        };

        String[] methodsToGuard = new String[]{
                "setVideoURI",
                "setVideoPath",
                "setOnPreparedListener",
                "setOnCompletionListener",
                "start"
        };
        for (String m : methodsToGuard) {
            try {
                XposedBridge.hookAllMethods(VideoView.class, m, blockExternalWhenCustomHook);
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
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        if (decor == null) {
            applyBanner(act);
            return;
        }
        decor.post(new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyBanner(act);
                }
            }
        });
        decor.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyBanner(act);
                }
            }
        }, 300L);
    }

    private static void applyBanner(Activity act) {
        try {
            int cardId = act.getResources().getIdentifier("vv_origin_ocean_card_view", "id", SETTINGS_PKG);
            int videoId = act.getResources().getIdentifier("vv_origin_ocean", "id", SETTINGS_PKG);
            int fallbackImgId = act.getResources().getIdentifier("iv_origin_ocean", "id", SETTINGS_PKG);
            int logoId = act.getResources().getIdentifier("iv_origin_logo", "id", SETTINGS_PKG);

            View cardViewRaw = cardId != 0 ? act.findViewById(cardId) : null;
            if (!(cardViewRaw instanceof ViewGroup)) {
                logLine(act, "vv_origin_ocean_card_view not found yet");
                return;
            }
            ViewGroup cardView = (ViewGroup) cardViewRaw;
            View videoRaw = videoId != 0 ? act.findViewById(videoId) : null;
            VideoView videoView = (videoRaw instanceof VideoView) ? (VideoView) videoRaw : null;
            View fallbackImg = fallbackImgId != 0 ? act.findViewById(fallbackImgId) : null;
            View logoImg = logoId != 0 ? act.findViewById(logoId) : null;

            BannerSource src = findBanner(act);
            if (src == null) {
                logLine(act, "no readable custom banner found (put file in /data/user/0/com.android.settings/files/ or /sdcard/Pictures/)");
                return;
            }

            if (!src.isVideo) {
                applyImageBanner(act, cardView, videoView, fallbackImg, logoImg, src);
            } else {
                applyVideoBanner(act, cardView, videoView, fallbackImg, logoImg, src);
            }
        } catch (Throwable t) {
            logLine(act, "applyBanner error: " + t);
        }
    }

    private static void applyImageBanner(
            Activity act,
            ViewGroup cardView,
            VideoView videoView,
            View fallbackImg,
            View logoImg,
            BannerSource src
    ) {
        int targetHeight = resolveTargetHeight(act, cardView, videoView);

        if (videoView != null) {
            try {
                videoView.stopPlayback();
            } catch (Throwable ignored) {
            }
            videoView.setVisibility(View.GONE);
        }
        if (fallbackImg != null) {
            fallbackImg.setVisibility(View.GONE);
        }
        if (logoImg != null) {
            logoImg.setVisibility(View.GONE);
        }
        cardView.setVisibility(View.VISIBLE);
        cardView.setClipToOutline(true);

        ImageView customIv = cardView.findViewWithTag(CUSTOM_IMAGE_TAG);
        String prevKey = APPLIED_KEY.get(act);
        if (customIv != null && src.cacheKey.equals(prevKey)) {
            customIv.setVisibility(View.VISIBLE);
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
                    targetHeight > 0 ? targetHeight : ViewGroup.LayoutParams.MATCH_PARENT
            );
            cardView.addView(customIv, lp);
        } else {
            ViewGroup.LayoutParams lp = customIv.getLayoutParams();
            if (lp != null && targetHeight > 0 && lp.height != targetHeight) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = targetHeight;
                customIv.setLayoutParams(lp);
            }
        }

        customIv.setImageBitmap(bmp);
        customIv.setVisibility(View.VISIBLE);
        APPLIED_KEY.put(act, src.cacheKey);
        logLine(act, "applied custom image: " + src.cacheKey + " (" + bmp.getWidth() + "x" + bmp.getHeight() + ")");
    }

    private static void applyVideoBanner(
            final Activity act,
            ViewGroup cardView,
            final VideoView videoView,
            View fallbackImg,
            View logoImg,
            BannerSource src
    ) {
        ImageView customIv = cardView.findViewWithTag(CUSTOM_IMAGE_TAG);
        if (customIv != null) {
            customIv.setVisibility(View.GONE);
        }
        if (fallbackImg != null) {
            fallbackImg.setVisibility(View.GONE);
        }
        if (logoImg != null) {
            logoImg.setVisibility(View.GONE);
        }
        if (videoView == null) {
            logLine(act, "vv_origin_ocean VideoView is null");
            return;
        }

        String prevKey = APPLIED_KEY.get(act);
        if (src.cacheKey.equals(prevKey) && videoView.isPlaying()) {
            return;
        }

        cardView.setVisibility(View.VISIBLE);
        cardView.setClipToOutline(true);
        videoView.setVisibility(View.VISIBLE);

        INTERNAL_VIDEO_CALL.set(Boolean.TRUE);
        try {
            videoView.stopPlayback();
            videoView.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    try {
                        mp.setLooping(true);
                        mp.setVolume(0f, 0f);
                        mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
                    } catch (Throwable ignored) {
                    }
                    try {
                        mp.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            videoView.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    try {
                        mp.seekTo(0);
                        mp.start();
                    } catch (Throwable ignored) {
                    }
                }
            });
            videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    logLine(act, "VideoView playback error: what=" + what + ", extra=" + extra);
                    return true;
                }
            });

            if (src.directFile != null) {
                videoView.setVideoPath(src.directFile.getAbsolutePath());
            } else if (src.mediaUri != null) {
                videoView.setVideoURI(src.mediaUri);
            } else {
                return;
            }
            videoView.start();
            APPLIED_KEY.put(act, src.cacheKey);
            logLine(act, "applied custom video (loop+mute): " + src.cacheKey);
        } finally {
            INTERNAL_VIDEO_CALL.set(Boolean.FALSE);
        }
    }

    private static int resolveTargetHeight(Activity act, ViewGroup cardView, VideoView videoView) {
        ViewGroup.LayoutParams cardLp = cardView.getLayoutParams();
        if (cardLp != null && cardLp.height > 0) {
            return ViewGroup.LayoutParams.MATCH_PARENT;
        }
        if (videoView != null) {
            ViewGroup.LayoutParams vLp = videoView.getLayoutParams();
            if (vLp != null && vLp.height > 0) {
                return vLp.height;
            }
            if (videoView.getHeight() > 0) {
                return videoView.getHeight();
            }
        }
        if (cardView.getHeight() > 0) {
            return cardView.getHeight();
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

        // 1. 优先直接读取图片文件（私有目录优先于公共目录）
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

        // 2. 次选直接读取视频文件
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

        // 3. 公共目录权限受限时降级走 MediaStore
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
