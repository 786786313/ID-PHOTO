package com.photoid.maker;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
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
        web.evaluateJavascript("editPage.style.display==='flex' ? (goBack(), true) : false",
            handled -> { if (!"true".equals(handled)) finish(); });
    }
}
