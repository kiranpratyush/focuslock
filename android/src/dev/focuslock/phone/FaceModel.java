package dev.focuslock.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

import org.tensorflow.lite.Interpreter;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// On-device face finding and recognition, no network. Two models from the
// Qualcomm AI Hub MobileFaceNet export (Apache-2.0), packed by build.sh:
//   face_detector.tflite    RetinaFace: 640x640 RGB in [0,1] (NHWC) -> boxes,
//                           face scores and 5 landmarks for 16800 anchors
//   face_recognizer.tflite  MobileFaceNet: two 112x112 RGB faces in [0,1]
//                           (NCHW) -> a 128-number embedding for each
// Same person: cosine similarity around 0.6-0.8; different people: under 0.3.
// Not thread safe: use one instance from one thread.
final class FaceModel {
    static final int N = 640, S = 112;
    static final float MIN_SCORE = 0.9f;
    // Where the eyes, nose and mouth corners go in the 112x112 crop.
    static final float[][] REF = {
        { 38.2946f, 51.6963f }, { 73.5318f, 51.5014f }, { 56.0252f, 71.7366f },
        { 41.5493f, 92.3655f }, { 70.7299f, 92.2041f },
    };

    static final class Face {
        float x1, y1, x2, y2, score;
        final float[][] pts = new float[5][2];   // left eye, right eye, nose, mouth left, mouth right
        float size() { return Math.min(x2 - x1, y2 - y1); }
    }

    private final Interpreter det, rec;
    private final float[] priors;   // cx, cy, w, h per anchor, in 0..1
    private final int iLoc, iConf, iLm;
    private final ByteBuffer detIn = ByteBuffer.allocateDirect(N * N * 3 * 4).order(ByteOrder.nativeOrder());
    private final ByteBuffer recIn = ByteBuffer.allocateDirect(S * S * 3 * 4).order(ByteOrder.nativeOrder());
    private final Bitmap square = Bitmap.createBitmap(N, N, Bitmap.Config.ARGB_8888);
    private final Bitmap crop = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
    private final int[] px = new int[N * N];
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

    FaceModel(Context c) throws Exception {
        Interpreter.Options o = new Interpreter.Options().setNumThreads(4);
        det = new Interpreter(load(c, "face_detector.tflite"), o);
        rec = new Interpreter(load(c, "face_recognizer.tflite"), o);
        int loc = -1, conf = -1, lm = -1;
        for (int i = 0; i < det.getOutputTensorCount(); i++) {
            int[] sh = det.getOutputTensor(i).shape();
            int last = sh[sh.length - 1];
            if (last == 4) loc = i; else if (last == 2) conf = i; else if (last == 10) lm = i;
        }
        if (loc < 0 || conf < 0 || lm < 0) throw new IllegalStateException("unexpected face detector outputs");
        iLoc = loc; iConf = conf; iLm = lm;
        priors = makePriors();
    }

    void close() { det.close(); rec.close(); }

    private static ByteBuffer load(Context c, String name) throws Exception {
        try (InputStream in = c.getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            byte[] b = out.toByteArray();
            ByteBuffer bb = ByteBuffer.allocateDirect(b.length).order(ByteOrder.nativeOrder());
            bb.put(b).rewind();
            return bb;
        }
    }

    // RetinaFace (mobilenet) anchors: strides 8, 16, 32 with two sizes each.
    private static float[] makePriors() {
        int[] steps = { 8, 16, 32 };
        int[][] sizes = { { 16, 32 }, { 64, 128 }, { 256, 512 } };
        List<float[]> out = new ArrayList<>();
        for (int k = 0; k < 3; k++) {
            int f = (int) Math.ceil((double) N / steps[k]);
            for (int i = 0; i < f; i++)
                for (int j = 0; j < f; j++)
                    for (int s : sizes[k])
                        out.add(new float[] { (j + .5f) * steps[k] / N, (i + .5f) * steps[k] / N, (float) s / N, (float) s / N });
        }
        float[] p = new float[out.size() * 4];
        for (int i = 0; i < out.size(); i++) System.arraycopy(out.get(i), 0, p, i * 4, 4);
        return p;
    }

    // Faces in an upright picture, best first, in the picture's pixels.
    List<Face> detect(Bitmap img) {
        float s = (float) N / Math.max(img.getWidth(), img.getHeight());
        Canvas cv = new Canvas(square);
        cv.drawColor(Color.BLACK);
        Matrix m = new Matrix();
        m.setScale(s, s);
        cv.drawBitmap(img, m, paint);
        square.getPixels(px, 0, N, 0, 0, N, N);
        detIn.rewind();
        for (int p : px) {
            detIn.putFloat(((p >> 16) & 0xff) / 255f);
            detIn.putFloat(((p >> 8) & 0xff) / 255f);
            detIn.putFloat((p & 0xff) / 255f);
        }
        detIn.rewind();
        int anchors = priors.length / 4;
        float[][][] loc = new float[1][anchors][4], conf = new float[1][anchors][2], lm = new float[1][anchors][10];
        Map<Integer, Object> outs = new HashMap<>();
        outs.put(iLoc, loc); outs.put(iConf, conf); outs.put(iLm, lm);
        det.runForMultipleInputsOutputs(new Object[] { detIn }, outs);

        List<Integer> cand = new ArrayList<>();
        for (int a = 0; a < anchors; a++) if (conf[0][a][1] >= MIN_SCORE) cand.add(a);
        cand.sort((x, y) -> Float.compare(conf[0][y][1], conf[0][x][1]));
        List<Face> faces = new ArrayList<>();
        float back = N / s;   // detector pixels -> picture pixels
        for (int a : cand) {
            float pcx = priors[a * 4], pcy = priors[a * 4 + 1], pw = priors[a * 4 + 2], ph = priors[a * 4 + 3];
            float[] l = loc[0][a];
            float cx = pcx + l[0] * .1f * pw, cy = pcy + l[1] * .1f * ph;
            float w = pw * (float) Math.exp(l[2] * .2f), h = ph * (float) Math.exp(l[3] * .2f);
            Face f = new Face();
            f.x1 = (cx - w / 2) * back; f.y1 = (cy - h / 2) * back;
            f.x2 = (cx + w / 2) * back; f.y2 = (cy + h / 2) * back;
            f.score = conf[0][a][1];
            boolean dup = false;
            for (Face g : faces) if (iou(f, g) > .4f) { dup = true; break; }
            if (dup) continue;
            for (int k = 0; k < 5; k++) {
                f.pts[k][0] = (pcx + lm[0][a][2 * k] * .1f * pw) * back;
                f.pts[k][1] = (pcy + lm[0][a][2 * k + 1] * .1f * ph) * back;
            }
            faces.add(f);
            if (faces.size() >= 6) break;
        }
        return faces;
    }

    private static float iou(Face a, Face b) {
        float ix = Math.max(0, Math.min(a.x2, b.x2) - Math.max(a.x1, b.x1));
        float iy = Math.max(0, Math.min(a.y2, b.y2) - Math.max(a.y1, b.y1));
        float inter = ix * iy;
        return inter / ((a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter);
    }

    // The face, lined up on REF, as a unit-length embedding.
    float[] embed(Bitmap img, Face f) {
        // Least-squares similarity transform (scale, rotation, shift):
        // u = a x - b y + tx, v = b x + a y + ty.
        double sx = 0, sy = 0, su = 0, sv = 0, sxx = 0, sxu = 0, syv = 0, sxv = 0, syu = 0;
        for (int k = 0; k < 5; k++) {
            double x = f.pts[k][0], y = f.pts[k][1], u = REF[k][0], v = REF[k][1];
            sx += x; sy += y; su += u; sv += v;
            sxx += x * x + y * y; sxu += x * u; syv += y * v; sxv += x * v; syu += y * u;
        }
        int n = 5;
        double mx = sx / n, my = sy / n, mu = su / n, mv = sv / n;
        double var = sxx / n - mx * mx - my * my;
        double a = ((sxu + syv) / n - (mx * mu + my * mv)) / var;
        double b = ((sxv - syu) / n - (mx * mv - my * mu)) / var;
        double tx = mu - a * mx + b * my, ty = mv - b * mx - a * my;
        Matrix m = new Matrix();
        m.setValues(new float[] { (float) a, (float) -b, (float) tx, (float) b, (float) a, (float) ty, 0, 0, 1 });
        Canvas cv = new Canvas(crop);
        cv.drawColor(Color.BLACK);
        cv.drawBitmap(img, m, paint);
        int[] p = new int[S * S];
        crop.getPixels(p, 0, S, 0, 0, S, S);
        recIn.rewind();
        for (int ch = 0; ch < 3; ch++) {
            int shift = 16 - 8 * ch;
            for (int q : p) recIn.putFloat(((q >> shift) & 0xff) / 255f);
        }
        recIn.rewind();
        float[][] out = new float[2][128];
        Map<Integer, Object> outs = new HashMap<>();
        outs.put(0, out);
        rec.runForMultipleInputsOutputs(new Object[] { recIn, recIn.duplicate().order(ByteOrder.nativeOrder()) }, outs);
        float[] e = out[0];
        double norm = 0;
        for (float v : e) norm += v * v;
        norm = Math.sqrt(norm);
        for (int i = 0; i < e.length; i++) e[i] /= norm;
        return e;
    }

    static float cosine(float[] x, float[] y) {
        float d = 0;
        for (int i = 0; i < x.length; i++) d += x[i] * y[i];
        return d;
    }
}
