package com.photoid.maker;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import ai.onnxruntime.*;
import android.graphics.Matrix;
import android.graphics.PointF;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.face.*;
import java.io.File;
import java.io.FileOutputStream;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.Collections;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.*;
import android.widget.Toast;
import java.io.OutputStream;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);
        web.getSettings().setJavaScriptEnabled(true);
        web.addJavascriptInterface(this, "Android");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                startActivityForResult(p.createIntent(), 1);
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == 1 && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            fileCallback = null;
        }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Segmenter segmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build());

    @JavascriptInterface
    public void removeBg(String dataUrl, int id) {
        worker.execute(() -> {
            try {
                byte[] bytes = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
                Bitmap source = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                segmenter.process(InputImage.fromBitmap(source, 0))
                    .addOnSuccessListener(worker, mask -> sendResult(id, cutOut(source, mask.getBuffer())))
                    .addOnFailureListener(e -> sendResult(id, ""));
            } catch (Exception e) {
                sendResult(id, "");
            }
        });
    }

    private String cutOut(Bitmap source, ByteBuffer mask) {
        int w = source.getWidth(), h = source.getHeight();
        int[] pixels = new int[w * h];
        source.getPixels(pixels, 0, w, 0, 0, w, h);
        int n = w * h;
        float[] gray = new float[n], m = new float[n], gm = new float[n], gg = new float[n];
        mask.rewind();
        for (int i = 0; i < n; i++) {
            int c = pixels[i];
            gray[i] = (0.299f * ((c >> 16) & 255) + 0.587f * ((c >> 8) & 255) + 0.114f * (c & 255)) / 255f;
            m[i] = mask.getFloat();
            gm[i] = gray[i] * m[i];
            gg[i] = gray[i] * gray[i];
        }
        // guided filter: mask edges follow the real edges in the photo
        int r = Math.max(4, Math.max(w, h) / 120);
        float[] meanG = blur(gray, w, h, r), meanM = blur(m, w, h, r);
        float[] meanGM = blur(gm, w, h, r), meanGG = blur(gg, w, h, r);
        for (int i = 0; i < n; i++) {
            float slope = (meanGM[i] - meanG[i] * meanM[i]) / (meanGG[i] - meanG[i] * meanG[i] + 0.001f);
            gm[i] = slope;
            gg[i] = meanM[i] - slope * meanG[i];
        }
        float[] slopes = blur(gm, w, h, r), offsets = blur(gg, w, h, r);
        for (int i = 0; i < n; i++) {
            float q = slopes[i] * gray[i] + offsets[i];
            if (m[i] > 0.97f) q = 1f;
            if (m[i] < 0.03f) q = 0f;
            float a = Math.max(0f, Math.min(1f, (q - 0.4f) / 0.4f));
            pixels[i] = (pixels[i] & 0x00FFFFFF) | ((int) (a * 255) << 24);
        }
        Bitmap result = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        result.compress(Bitmap.CompressFormat.PNG, 100, out);
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private float[] blur(float[] in, int w, int h, int r) {
        float[] tmp = new float[in.length], out = new float[in.length];
        for (int y = 0; y < h; y++) line(in, tmp, y * w, 1, w, r);
        for (int x = 0; x < w; x++) line(tmp, out, x, w, h, r);
        return out;
    }

    private void line(float[] in, float[] out, int start, int step, int len, int r) {
        float sum = 0;
        for (int k = -r; k <= r; k++) sum += in[start + Math.max(0, Math.min(len - 1, k)) * step];
        for (int i = 0; i < len; i++) {
            out[start + i * step] = sum / (2 * r + 1);
            sum += in[start + Math.min(len - 1, i + r + 1) * step] - in[start + Math.max(0, i - r) * step];
        }
    }

    private void sendResult(int id, String png) {
        runOnUiThread(() -> web.evaluateJavascript("bgDone(" + id + ",'" + png + "')", null));
    }

    private OrtSession session;

    @JavascriptInterface
    public void enhance(String dataUrl, int id) {
        worker.execute(() -> {
            String out = "";
            try {
                byte[] bytes = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
                Bitmap source = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                Bitmap result = upscale(Bitmap.createScaledBitmap(source, 520, 680, true));
                restoreFace(source, result);
                ByteArrayOutputStream jpg = new ByteArrayOutputStream();
                result.compress(Bitmap.CompressFormat.JPEG, 95, jpg);
                out = "data:image/jpeg;base64," + Base64.encodeToString(jpg.toByteArray(), Base64.NO_WRAP);
            } catch (Throwable e) {
                android.util.Log.e("PhotoID", "enhance", e);
            }
            final String data = out;
            runOnUiThread(() -> web.evaluateJavascript("enhanceDone(" + id + ",'" + data + "')", null));
        });
    }

    // GFPGAN: چہرہ سیدھا کاٹ کر بہتر کرتا ہے اور واپس لگاتا ہے
    private void restoreFace(Bitmap source, Bitmap target) throws Exception {
        FaceDetector detector = FaceDetection.getClient(new FaceDetectorOptions.Builder()
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL).build());
        java.util.List<Face> faces = Tasks.await(detector.process(InputImage.fromBitmap(source, 0)));
        detector.close();
        if (faces.isEmpty() || faces.get(0).getLandmark(FaceLandmark.LEFT_EYE) == null
                || faces.get(0).getLandmark(FaceLandmark.RIGHT_EYE) == null) {
            runOnUiThread(() -> Toast.makeText(this, "Face not found", Toast.LENGTH_SHORT).show());
            return;
        }
        PointF a = faces.get(0).getLandmark(FaceLandmark.LEFT_EYE).getPosition();
        PointF b = faces.get(0).getLandmark(FaceLandmark.RIGHT_EYE).getPosition();
        if (a.x > b.x) { PointF t = a; a = b; b = t; }
        Matrix align = new Matrix();
        align.setPolyToPoly(new float[]{a.x, a.y, b.x, b.y}, 0,
                new float[]{192.98f, 239.95f, 318.90f, 240.19f}, 0, 2);
        int size = 512, n = size * size;
        Bitmap face = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        new Canvas(face).drawBitmap(source, align, paint);
        int[] px = new int[n];
        face.getPixels(px, 0, size, 0, 0, size, size);
        float[] data = new float[3 * n];
        for (int i = 0; i < n; i++)
            for (int c = 0; c < 3; c++)
                data[c * n + i] = ((px[i] >> (16 - 8 * c)) & 255) / 127.5f - 1f;

        File model = new File(getFilesDir(), "gfpgan.onnx");
        if (model.length() != 170362246L) {
            try (InputStream in = getAssets().open("gfpgan.onnx"); FileOutputStream out = new FileOutputStream(model)) {
                byte[] buffer = new byte[65536];
                for (int k; (k = in.read(buffer)) > 0; ) out.write(buffer, 0, k);
            }
        }
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (OrtSession gfpgan = env.createSession(model.getAbsolutePath(), new OrtSession.SessionOptions());
             OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, size, size});
             OrtSession.Result res = gfpgan.run(Collections.singletonMap("input", tensor))) {
            FloatBuffer f = ((OnnxTensor) res.get(0)).getFloatBuffer();
            for (int i = 0; i < n; i++) {
                int x = i % size, y = i / size;
                int edge = Math.min(Math.min(x, y), Math.min(size - 1 - x, size - 1 - y));
                int color = Math.min(255, edge * 4) << 24;
                for (int c = 0; c < 3; c++) {
                    int v = (int) (Math.max(0f, Math.min(1f, (f.get(c * n + i) + 1f) / 2f)) * 255);
                    color |= v << (16 - 8 * c);
                }
                px[i] = color;
            }
        }
        Matrix back = new Matrix();
        align.invert(back);
        back.postScale((float) target.getWidth() / source.getWidth(), (float) target.getHeight() / source.getHeight());
        new Canvas(target).drawBitmap(Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888), back, paint);
    }

    private Bitmap upscale(Bitmap in) throws Exception {
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        if (session == null) {
            try (InputStream stream = getAssets().open("realesrgan.onnx")) {
                ByteArrayOutputStream model = new ByteArrayOutputStream();
                byte[] buffer = new byte[65536];
                for (int n; (n = stream.read(buffer)) > 0; ) model.write(buffer, 0, n);
                session = env.createSession(model.toByteArray(), new OrtSession.SessionOptions());
            }
        }
        int w = in.getWidth(), h = in.getHeight(), core = 128, pad = 8;
        Bitmap out = Bitmap.createBitmap(w * 3, h * 3, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        for (int y = 0; y < h; y += core) {
            for (int x = 0; x < w; x += core) {
                int cw = Math.min(core, w - x), ch = Math.min(core, h - y);
                int x0 = Math.max(0, x - pad), y0 = Math.max(0, y - pad);
                int tw = Math.min(w, x + cw + pad) - x0, th = Math.min(h, y + ch + pad) - y0;
                int[] px = new int[tw * th];
                in.getPixels(px, 0, tw, x0, y0, tw, th);
                float[] data = new float[3 * px.length];
                for (int i = 0; i < px.length; i++)
                    for (int c = 0; c < 3; c++)
                        data[c * px.length + i] = ((px[i] >> (16 - 8 * c)) & 255) / 255f;
                try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, th, tw});
                     OrtSession.Result res = session.run(Collections.singletonMap("input", tensor))) {
                    FloatBuffer f = ((OnnxTensor) res.get(0)).getFloatBuffer();
                    int bw = tw * 4, area = bw * th * 4;
                    int[] big = new int[area];
                    for (int i = 0; i < area; i++) {
                        int color = 0xFF000000;
                        for (int c = 0; c < 3; c++) {
                            int v = (int) (Math.max(0f, Math.min(1f, f.get(c * area + i))) * 255);
                            color |= v << (16 - 8 * c);
                        }
                        big[i] = color;
                    }
                    Bitmap tile = Bitmap.createBitmap(big, bw, th * 4, Bitmap.Config.ARGB_8888);
                    int left = (x - x0) * 4, top = (y - y0) * 4;
                    canvas.drawBitmap(tile, new Rect(left, top, left + cw * 4, top + ch * 4),
                            new Rect(x * 3, y * 3, (x + cw) * 3, (y + ch) * 3), paint);
                }
            }
        }
        return out;
    }

    @JavascriptInterface
    public void saveImage(String dataUrl) {
        String message = "Saved in Pictures/PhotoID";
        try {
            byte[] bytes = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "Photo-ID-" + System.currentTimeMillis() + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PhotoID");
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(bytes);
            }
        } catch (Exception e) {
            message = "Unable to save image";
        }
        final String text = message;
        runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("handleBack()",
            handled -> { if (!"true".equals(handled)) finish(); });
    }
}
