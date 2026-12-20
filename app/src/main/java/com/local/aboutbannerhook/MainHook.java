package com.local.aboutbannerhook;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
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
import java.util.Date;
import java.util.Locale;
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

    private static final String[] SEARCH_DIRS = new String[]{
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

        hookActivityResume();
        hookVideoView();

        XposedBridge.log(TAG + ": v1.0.0 active in " + lpparam.processName);
    }

    private void hookActivityResume() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    final Activity act = (Activity) param.thisObject;
                    if (!TARGET_ACTIVITY.equals(act.getClass().getName())) {
                        return;
                    }
                    scheduleApply(act);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Activity.onResume failed: " + t);
        }
    }

    private void hookVideoView() {
        XC_MethodHook redirectVideoHook = new XC_MethodHook() {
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
                    // 图片模式：阻止原版 OriginOS 4 视频加载并隐藏 VideoView
                    vv.setVisibility(View.GONE);
                    param.setResult(null);
                    return;
                }
                // 视频模式：将原版视频源重定向到自定义 about_banner.mp4
                if (param.args != null && param.args.length > 0) {
                    if (param.args[0] instanceof Uri) {
                        Uri targetUri = src.directFile != null ? Uri.fromFile(src.directFile) : src.mediaUri;
                        if (targetUri != null) {
                            param.args[0] = targetUri;
                        }
                    } else if (param.args[0] instanceof String && src.directFile != null) {
                        param.args[0] = src.directFile.getAbsolutePath();
                    }
                }
            }
        };

        try {
            XposedBridge.hookAllMethods(VideoView.class, "setVideoURI", redirectVideoHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook VideoView.setVideoURI failed: " + t);
        }
        try {
            XposedBridge.hookAllMethods(VideoView.class, "setVideoPath", redirectVideoHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook VideoView.setVideoPath failed: " + t);
        }

        try {
            XposedBridge.hookAllMethods(VideoView.class, "start", new XC_MethodHook() {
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
                    if (src != null && !src.isVideo) {
                        vv.setVisibility(View.GONE);
                        param.setResult(null);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook VideoView.start failed: " + t);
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
        if (targetId == 0 || view.getId() != targetId) {
            return false;
        }
        if (ctx instanceof Activity) {
            return TARGET_ACTIVITY.equals(ctx.getClass().getName());
        }
        return true;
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
                applyBanner(act);
            }
        });
        decor.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyBanner(act);
                }
            }
        }, 250L);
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
                logLine(act, "no custom banner found in Pictures/Download/MediaStore/files");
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
        // 先锁定卡片高度，避免隐藏 VideoView 后 wrap_content 高度塌陷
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
            Activity act,
            ViewGroup cardView,
            VideoView videoView,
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
            return;
        }
        String prevKey = APPLIED_KEY.get(act);
        if (src.cacheKey.equals(prevKey)) {
            return;
        }
        Uri targetUri = src.directFile != null ? Uri.fromFile(src.directFile) : src.mediaUri;
        if (targetUri == null) {
            return;
        }
        cardView.setVisibility(View.VISIBLE);
        videoView.setVisibility(View.VISIBLE);
        INTERNAL_VIDEO_CALL.set(Boolean.TRUE);
        try {
            videoView.stopPlayback();
            videoView.setVideoURI(targetUri);
            videoView.start();
            APPLIED_KEY.put(act, src.cacheKey);
            logLine(act, "applied custom video: " + src.cacheKey);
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
        // 原版 640dpi 下卡片为 1248x824 (206dp)
        float density = act.getResources().getDisplayMetrics().density;
        return Math.round(206f * density);
    }

    private static BannerSource findBanner(Context ctx) {
        if (ctx == null) {
            return null;
        }
        File[] dirs = new File[]{
                new File(SEARCH_DIRS[0]),
                new File(SEARCH_DIRS[1]),
                ctx.getFilesDir()
        };

        // 1. 优先直接读取图片文件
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

        // 3. 分区存储受限时自动降级走 MediaStore 查找图片
        BannerSource msImg = queryMediaStore(ctx, false);
        if (msImg != null) {
            return msImg;
        }
        // 4. 降级走 MediaStore 查找视频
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
