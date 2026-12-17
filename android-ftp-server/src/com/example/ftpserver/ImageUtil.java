package com.example.ftpserver;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/** 图片处理：缩放到打印机原生 1040x1560 并编码 JPEG。 */
final class ImageUtil {
    static final int W = 1040, H = 1560;
    /** 最近一次 prepare 的处理描述，供 UI 显示（原图尺寸/是否旋转/输出尺寸） */
    static String lastInfo = "";

    /** 从文件路径或 content:// URI 读图并准备成可打印 JPEG。 */
    static byte[] prepare(Context ctx, String path, String fit, int quality) throws Exception {
        Bitmap src;
        if (path.startsWith("content://")) {
            Uri uri = Uri.parse(path);
            try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                if (is == null) throw new Exception("无法打开 URI: " + path);
                src = BitmapFactory.decodeStream(is);
            }
        } else {
            File f = new File(path);
            if (!f.exists()) throw new Exception("文件不存在: " + path);
            try (FileInputStream fis = new FileInputStream(f)) {
                src = BitmapFactory.decodeStream(fis);
            }
        }
        if (src == null) throw new Exception("无法解码图片: " + path);
        // 长边对长边：若原图是横的（宽>高），先旋转90°让长边竖直，
        // 这样 2:3 的横图转成竖版正好铺满 1040x1560，内容不被裁剪。
        int ow = src.getWidth(), oh = src.getHeight();
        boolean rotated = ow > oh;
        if (rotated) {
            Matrix m = new Matrix();
            m.postRotate(-90);  // 逆时针 90°（原来是顺时针 90°）
            src = Bitmap.createBitmap(src, 0, 0, ow, oh, m, true);
        }
        Bitmap out = resize(src, fit);
        lastInfo = "原图 " + ow + "x" + oh + (rotated ? " (横图→逆时针90°立起)" : " (竖图，保持)")
                + " → 输出 " + out.getWidth() + "x" + out.getHeight();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, quality, bos);
        return bos.toByteArray();
    }

    static Bitmap resize(Bitmap src, String fit) {
        int sw = src.getWidth(), sh = src.getHeight();
        Bitmap result = Bitmap.createBitmap(W, H, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(result);
        c.drawColor(Color.WHITE);
        float scale = ("contain".equals(fit) ? Math.min((float) W / sw, (float) H / sh)
                                             : Math.max((float) W / sw, (float) H / sh));
        int nw = Math.round(sw * scale), nh = Math.round(sh * scale);
        Bitmap scaled = Bitmap.createScaledBitmap(src, nw, nh, true);
        int left = (W - nw) / 2, top = (H - nh) / 2;
        c.drawBitmap(scaled, left, top, null);
        return result;
    }

    /** 生成一张测试图（渐变+色块），用于无用户图片时验证打印链路。 */
    static byte[] makeTestImage(int quality) {
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.RGB_565);
        int[] colors = {Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.MAGENTA, Color.CYAN};
        int bands = 6, bh = H / bands;
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        for (int i = 0; i < bands; i++) {
            c.drawColor(colors[i % colors.length]);
            if (i < bands - 1) {
                android.graphics.Paint p = new android.graphics.Paint();
                p.setColor(colors[(i + 1) % colors.length]);
                c.drawRect(0, (i + 1) * bh, W, (i + 1) * bh + 4, p);
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
        return bos.toByteArray();
    }
}
