package dev.focuslock.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Display;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Collections;

// The front camera, small frames (about 640x480), turned upright for how the
// phone is held, handed over at most once every intervalMs. Everything,
// including the callbacks, runs on its own thread.
final class FaceCamera {
    // onFrame returns whether it found a face, so a wrong guess at which way
    // is up (landscape left or right) gets corrected by trying it turned over.
    interface Frames { boolean onFrame(Bitmap upright); void onError(String why); }

    final Handler handler;
    private final HandlerThread thread;
    private final Context c;
    private final Frames frames;
    private final long intervalMs;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int sensor;
    private long last;
    private boolean open;
    private int flip;   // 0 or 180, learned

    FaceCamera(Context c, long intervalMs, Frames frames) {
        this.c = c.getApplicationContext();
        this.intervalMs = intervalMs;
        this.frames = frames;
        thread = new HandlerThread("face-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    boolean isOpen() { return open; }

    void start() {
        if (open) return;
        open = true;
        try {
            CameraManager cm = c.getSystemService(CameraManager.class);
            String id = null;
            for (String i : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(i).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) { id = i; break; }
            }
            if (id == null) { fail("no front camera"); return; }
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensor = so == null ? 270 : so;
            Size size = pick(ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onImage, handler);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (!open) { d.close(); return; }
                    device = d;
                    try {
                        d.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession s) {
                                if (!open) { s.close(); return; }
                                session = s;
                                try {
                                    CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    b.addTarget(reader.getSurface());
                                    s.setRepeatingRequest(b.build(), null, handler);
                                } catch (Exception e) { fail("capture: " + e); }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession s) { fail("session failed"); }
                        }, handler);
                    } catch (Exception e) { fail("session: " + e); }
                }
                @Override public void onDisconnected(CameraDevice d) { d.close(); device = null; fail("camera taken by another app"); }
                @Override public void onError(CameraDevice d, int error) { d.close(); device = null; fail("camera error " + error); }
            }, handler);
        } catch (SecurityException e) {
            fail("no camera permission");
        } catch (Exception e) {
            fail("open: " + e);
        }
    }

    void stop() {
        open = false;
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        try { if (device != null) device.close(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        session = null; device = null; reader = null;
    }

    void quit() {
        handler.post(() -> { stop(); thread.quitSafely(); });
    }

    private void fail(String why) {
        Log.w(Policy.TAG, "face camera: " + why);
        stop();
        frames.onError(why);
    }

    private static Size pick(StreamConfigurationMap map) {
        Size best = new Size(640, 480);
        if (map == null) return best;
        long bestDiff = Long.MAX_VALUE;
        for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
            long diff = Math.abs((long) s.getWidth() * s.getHeight() - 640L * 480);
            if (diff < bestDiff) { bestDiff = diff; best = s; }
        }
        return best;
    }

    private void onImage(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - last < intervalMs) { img.close(); return; }
        last = now;
        Bitmap bmp;
        try { bmp = toBitmap(img); } finally { img.close(); }
        // Front camera: sensor angle plus how the screen is turned.
        int rot = 0;
        try {
            Display d = c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            switch (d.getRotation()) {
                case Surface.ROTATION_90: rot = 90; break;
                case Surface.ROTATION_180: rot = 180; break;
                case Surface.ROTATION_270: rot = 270; break;
                default: rot = 0;
            }
        } catch (Exception ignored) { }
        int turn = (sensor + rot + flip) % 360;
        boolean found = deliver(bmp, turn);
        if (!found) {
            // Maybe it's upside down: front cameras differ in which way
            // they count the turn. Whichever finds a face is kept.
            if (deliver(bmp, (turn + 180) % 360)) flip = 180 - flip;
        }
        bmp.recycle();
    }

    private boolean deliver(Bitmap bmp, int turn) {
        Bitmap up = bmp;
        if (turn != 0) {
            Matrix m = new Matrix();
            m.postRotate(turn);
            up = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        }
        try { return frames.onFrame(up); }
        catch (Exception e) { Log.w(Policy.TAG, "face frame", e); return false; }
        finally { if (up != bmp) up.recycle(); }
    }

    private static Bitmap toBitmap(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uvRow = p[1].getRowStride(), uvPix = p[1].getPixelStride();
        int[] out = new int[w * h];
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int Y = y.get(j * yRow + i * yPix) & 0xff;
                int uv = (j >> 1) * uvRow + (i >> 1) * uvPix;
                int U = (u.get(uv) & 0xff) - 128, V = (v.get(uv) & 0xff) - 128;
                int R = clamp(Y + (int) (1.402f * V));
                int G = clamp(Y - (int) (0.344f * U + 0.714f * V));
                int B = clamp(Y + (int) (1.772f * U));
                out[j * w + i] = 0xff000000 | (R << 16) | (G << 8) | B;
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int clamp(int x) { return x < 0 ? 0 : (x > 255 ? 255 : x); }
}
