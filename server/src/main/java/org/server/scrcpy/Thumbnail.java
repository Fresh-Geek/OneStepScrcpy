package org.server.scrcpy;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 一次性小程序：生成一张缩略图，以 "THUMB:" + base64 输出后退出。
 *
 * 参数：最长边 base64(文件路径)。路径用 base64 传递，避免中文和引号经过 shell 时出错。
 */
public final class Thumbnail {

    public static void main(String[] args) {
        try {
            int maxEdge = Math.max(48, Math.min(256, Integer.parseInt(args[0])));
            String path = new String(Base64.decode(args[1], Base64.DEFAULT), StandardCharsets.UTF_8);
            byte[] jpeg = makeThumbnail(path, maxEdge);
            if (jpeg != null) {
                System.out.println("THUMB:" + Base64.encodeToString(jpeg, Base64.NO_WRAP));
            }
        } catch (Exception e) {
            System.err.println("thumbnail failed: " + e);
        }
        System.exit(0);
    }

    /**
     * 在被控手机上把图片/视频采样解码成小图再回传，不传原图。
     * 只允许 /sdcard/ 下的文件（文件列表的来源范围）。
     */
    private static byte[] makeThumbnail(String path, int maxEdge) throws Exception {
        if (!path.startsWith("/sdcard/")) return null;
        File file = new File(path);
        if (!file.isFile()) return null;
        String lower = path.toLowerCase(Locale.ROOT);
        Bitmap bitmap;
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".mov")
                || lower.endsWith(".webm") || lower.endsWith(".3gp")
                || lower.endsWith(".avi") || lower.endsWith(".m4v")) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(path);
                bitmap = retriever.getFrameAtTime(0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } finally {
                retriever.release();
            }
        } else {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= maxEdge
                    || bounds.outHeight / (sample * 2) >= maxEdge) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            bitmap = BitmapFactory.decodeFile(path, options);
            if (bitmap != null && Build.VERSION.SDK_INT >= 24) {
                // 相机照片按 EXIF 方向转正，否则缩略图是躺着的
                try {
                    int orientation = new ExifInterface(path).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL);
                    int degrees = orientation == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                            : orientation == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                            : orientation == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
                    if (degrees != 0) {
                        Matrix matrix = new Matrix();
                        matrix.postRotate(degrees);
                        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                                bitmap.getWidth(), bitmap.getHeight(), matrix, true);
                        if (rotated != bitmap) bitmap.recycle();
                        bitmap = rotated;
                    }
                } catch (Exception ignored) {
                    // EXIF 读不到就按原方向
                }
            }
        }
        if (bitmap == null) return null;
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int longest = Math.max(w, h);
        if (longest > maxEdge) {
            float scale = (float) maxEdge / longest;
            Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                    Math.max(1, Math.round(w * scale)),
                    Math.max(1, Math.round(h * scale)), true);
            if (scaled != bitmap) bitmap.recycle();
            bitmap = scaled;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out);
        if (out.size() > 256 * 1024) {
            out.reset();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 55, out);
        }
        bitmap.recycle();
        return out.toByteArray();
    }
}
