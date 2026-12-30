package com.kolya.minilauncher;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

/**
 * Сканер QR-кода камерой (без сторонних библиотек, кроме zxing core).
 * Нужен, чтобы взять ключ прямо из Google Authenticator: «Перенести аккаунты» → «Экспорт» показывает QR.
 * Возвращает текст кода в extra "text".
 */
public class QrScanActivity extends Activity {
    static final int REQ = 7071;
    private static final int PERM = 7072;

    private TextureView view;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler bg;
    private volatile boolean done;
    private final QRCodeReader qr = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);

    static Intent intent(Context c) { return new Intent(c, QrScanActivity.class); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        view = new TextureView(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        // рамка-подсказка
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER);
        android.view.View frame = new android.view.View(this);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(28));
        g.setStroke(dp(3), 0xCCFFFFFF);
        frame.setBackground(g);
        root.addView(frame, fp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(24), dp(56), dp(24), 0);
        TextView t = new TextView(this);
        t.setText("Наведи на QR-код");
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(22);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        top.addView(t);
        TextView s = new TextView(this);
        s.setText("Google Authenticator → меню ☰ → «Перенести аккаунты» → «Экспортировать», выбери аккаунт «Fokus».");
        s.setTextColor(0xD9FFFFFF);
        s.setTextSize(15);
        s.setPadding(0, dp(6), 0, 0);
        top.addView(s);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        TextView close = new TextView(this);
        close.setText("Отмена");
        close.setTextColor(0xFF0F172A);
        close.setTextSize(17);
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(28), dp(14), dp(28), dp(14));
        GradientDrawable cb = new GradientDrawable();
        cb.setColor(0xFFFFFFFF);
        cb.setCornerRadius(dp(24));
        close.setBackground(cb);
        close.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cp.bottomMargin = dp(48);
        root.addView(close, cp);
        setContentView(root);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, PERM);
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code != PERM) return;
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) start();
        else finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start();
    }

    @Override
    protected void onPause() {
        stop();
        super.onPause();
    }

    private void start() {
        if (camera != null) return;
        if (view.isAvailable()) open();
        else view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { open(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
    }

    private void open() {
        if (camera != null) return;
        try {
            thread = new HandlerThread("qr");
            thread.start();
            bg = new Handler(thread.getLooper());
            CameraManager cm = getSystemService(CameraManager.class);
            String id = null;
            for (String c : cm.getCameraIdList()) {
                Integer f = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) { id = c; break; }
            }
            if (id == null) id = cm.getCameraIdList()[0];
            reader = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onFrame, bg);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) { camera = d; preview(); }
                @Override public void onDisconnected(CameraDevice d) { d.close(); camera = null; }
                @Override public void onError(CameraDevice d, int e) { d.close(); camera = null; }
            }, bg);
        } catch (SecurityException | android.hardware.camera2.CameraAccessException e) {
            finish();
        }
    }

    private void preview() {
        try {
            SurfaceTexture st = view.getSurfaceTexture();
            st.setDefaultBufferSize(1280, 720);
            // Превью 16:9 растягиваем на весь экран по высоте (телефон держат вертикально).
            float vw = view.getWidth(), vh = view.getHeight();
            android.graphics.Matrix m = new android.graphics.Matrix();
            float scale = Math.max(vh / 1280f * 720f / vw, 1f);
            m.setScale(scale, 1f, vw / 2f, vh / 2f);
            view.setTransform(m);
            Surface s = new Surface(st);
            CaptureRequest.Builder rb = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            rb.addTarget(s);
            rb.addTarget(reader.getSurface());
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            camera.createCaptureSession(Arrays.asList(s, reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession cs) {
                    session = cs;
                    try { cs.setRepeatingRequest(rb.build(), null, bg); } catch (Exception ignored) {}
                }
                @Override public void onConfigureFailed(CameraCaptureSession cs) { finish(); }
            }, bg);
        } catch (Exception e) {
            finish();
        }
    }

    private void onFrame(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        try {
            if (done) return;
            Image.Plane p = img.getPlanes()[0];
            int w = img.getWidth(), h = img.getHeight(), rs = p.getRowStride();
            ByteBuffer buf = p.getBuffer();
            byte[] y = new byte[w * h];
            if (rs == w) buf.get(y, 0, w * h);
            else for (int row = 0; row < h; row++) { buf.position(row * rs); buf.get(y, row * w, w); }
            Result res = decode(y, w, h);
            if (res != null && !done) {
                done = true;
                String text = res.getText();
                runOnUiThread(() -> {
                    setResult(RESULT_OK, new Intent().putExtra("text", text));
                    finish();
                });
            }
        } catch (Exception ignored) {
        } finally {
            img.close();
        }
    }

    private Result decode(byte[] y, int w, int h) {
        try {
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false);
            return qr.decode(new BinaryBitmap(new HybridBinarizer(src)), hints);
        } catch (Exception e) {
            return null;
        } finally {
            qr.reset();
        }
    }

    private void stop() {
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (camera != null) camera.close(); } catch (Exception ignored) {}
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        session = null;
        camera = null;
        reader = null;
        if (thread != null) thread.quitSafely();
        thread = null;
    }
}
