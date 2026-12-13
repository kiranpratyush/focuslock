package dev.focuslock.phone;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.WindowManager;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// Enrolls the face the face check looks for, over USB:
//   adb shell am start -n dev.focuslock.phone/.FaceEnroll                  replace
//   adb shell am start -n dev.focuslock.phone/.FaceEnroll --ez add true    add more samples
//   adb shell am start -n dev.focuslock.phone/.FaceEnroll --ez test true   live scores, saves nothing
// Only one face may be in view while enrolling. Not in the launcher.
public class FaceEnroll extends Activity {
    static final int SAMPLES = 20;
    private TextView text;
    private FaceCamera camera;
    private FaceModel model;                       // camera thread only
    private final List<float[]> samples = new ArrayList<>();
    private List<float[]> enrolled;
    private boolean test, add, done;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        test = getIntent().getBooleanExtra("test", false);
        add = getIntent().getBooleanExtra("add", false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        text = new TextView(this);
        text.setTextColor(Color.rgb(230, 230, 230));
        text.setBackgroundColor(Color.rgb(11, 12, 22));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad * 2, pad, pad);
        setContentView(text);
        if (Policy.isFinal(this) && !test && !add) {
            show("Refused: final lock is on. Samples can only be added (--ez add true).");
            done = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (done) return;
        Policy.grantCamera(this);
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { android.Manifest.permission.CAMERA }, 1);
            return;
        }
        // The face check's own camera use would clash with this one.
        if (FaceWatcher.running) stopService(new Intent(this, FaceWatcher.class));
        enrolled = test ? Face.enrolled(this) : null;
        if (test && enrolled.isEmpty()) { show("No face enrolled yet. Run FaceEnroll without --ez test first."); return; }
        show(test ? "Test: look at the screen…" : "Hold the phone like you'd watch a video.\nOnly your face in view.\n\nStarting…");
        camera = new FaceCamera(this, test ? 1000 : 600, new FaceCamera.Frames() {
            @Override public boolean onFrame(Bitmap bmp) { return frame(bmp); }
            @Override public void onError(String why) { show("Camera problem: " + why); }
        });
        camera.handler.post(camera::start);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) recreate();
        else show("FocusLock needs the camera for the face check.");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (camera != null) {
            FaceCamera cam = camera;
            camera = null;
            cam.handler.post(() -> { if (model != null) { model.close(); model = null; } });
            cam.quit();
            FaceWatcher.start(this);   // back to watching, if it's on
        }
    }

    // Camera thread.
    private boolean frame(Bitmap bmp) {
        if (model == null) {
            try { model = new FaceModel(this); }
            catch (Exception e) { show("Can't load the face models: " + e); return false; }
        }
        List<FaceModel.Face> faces = model.detect(bmp);
        if (faces.isEmpty()) { if (!test) show(progress("No face seen. Look at the screen.")); return false; }
        if (test) {
            StringBuilder s = new StringBuilder("Test mode (nothing is saved)\n\nClose at " + Face.threshold(this) + " or more.\n\n");
            for (FaceModel.Face f : faces) {
                if (f.size() < 40) { s.append("• a face too far away to tell\n"); continue; }
                float sim = Face.best(enrolled, model.embed(bmp, f));
                s.append(String.format(Locale.US, "• %.2f %s\n", sim, sim >= Face.threshold(this) ? "→ would close" : "→ fine"));
            }
            show(s.toString());
            return true;
        }
        if (done) return true;
        if (faces.size() > 1) { show(progress("More than one face in view: only yours, please.")); return true; }
        if (faces.get(0).size() < 80) { show(progress("Come a little closer.")); return true; }
        samples.add(model.embed(bmp, faces.get(0)));
        if (samples.size() < SAMPLES) {
            show(progress("Good. Slowly turn your head a little: left, right, up, down."));
            return true;
        }
        done = true;
        finish(samples);
        return true;
    }

    private String progress(String hint) {
        return "Enrolling the face to keep away from YouTube\n\n" + hint + "\n\n" + samples.size() + " of " + SAMPLES;
    }

    private void finish(List<float[]> got) {
        try {
            List<float[]> all = new ArrayList<>(add ? Face.enrolled(this) : new ArrayList<>());
            all.addAll(got);
            Face.save(this, all);
            // How alike the samples are: a low number means a poor enrollment.
            float sum = 0; int n = 0;
            for (int i = 0; i < got.size(); i++)
                for (int j = i + 1; j < got.size(); j++) { sum += FaceModel.cosine(got.get(i), got.get(j)); n++; }
            Policy.prefs(this).edit().putBoolean("face_on", true).commit();
            Log.i(Policy.TAG, "face check: enrolled " + all.size() + " samples");
            show(String.format(Locale.US, "Saved %d samples (%d in all). They agree %.2f on average (0.6+ is good).\n\n"
                    + "The face check is on. Test it with:\nadb shell am start -n dev.focuslock.phone/.FaceEnroll --ez test true",
                    got.size(), all.size(), n > 0 ? sum / n : 0));
        } catch (Exception e) {
            show("Couldn't save: " + e);
        }
    }

    private void show(String s) { runOnUiThread(() -> text.setText(s)); }
}
