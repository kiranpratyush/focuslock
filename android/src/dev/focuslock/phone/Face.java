package dev.focuslock.phone;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Face check (FACE, and the FaceEnroll screen): while a watched app (YouTube
// by default) is in front, FaceWatcher looks through the front camera every
// few seconds. When it sees an enrolled face (the person who mustn't watch)
// twice within 15 s, the app is closed: suspended for a few seconds, which
// ends it, then let go so it can be opened again. With minutes > 0 it stays
// closed that long instead.
// Everything runs on the phone; no picture is stored or sent anywhere, only
// the enrolled embeddings (128 numbers per sample) in face.bin.
final class Face {
    static final float DEFAULT_THRESHOLD = 0.5f;
    static final int DEFAULT_MINUTES = 0;      // 0: just close it
    static final long CLOSE_MS = 3_000;

    static SharedPreferences state(Context c) { return c.getSharedPreferences("face", Context.MODE_PRIVATE); }

    static boolean on(Context c) { return Policy.prefs(c).getBoolean("face_on", false); }
    static float threshold(Context c) { return Policy.prefs(c).getFloat("face_threshold", DEFAULT_THRESHOLD); }
    static int minutes(Context c) { return Policy.prefs(c).getInt("face_minutes", DEFAULT_MINUTES); }
    static Set<String> packages(Context c) {
        return Policy.prefs(c).getStringSet("face_pkgs", Collections.singleton(UsageWatcher.YT));
    }
    static boolean active(Context c) { return on(c) && !enrolled(c).isEmpty(); }

    // An app closed by the face check stays suspended until then.
    static long until(Context c) { return state(c).getLong("until", 0); }
    static boolean blocks(Context c, String pkg) {
        return until(c) > System.currentTimeMillis() && state(c).getStringSet("held", Collections.<String>emptySet()).contains(pkg);
    }

    // FACE --ez on true|false --ei minutes N --ef threshold 0.5 --es packages a,b
    // With the final lock on, it can only get stricter.
    static String set(Context c, Boolean on, Integer minutes, Float threshold, String pkgs) {
        boolean fin = Policy.isFinal(c);
        SharedPreferences.Editor ed = Policy.prefs(c).edit();
        if (on != null) {
            if (fin && on(c) && !on) return "Refused: final lock is on; the face check stays on.";
            ed.putBoolean("face_on", on);
        }
        if (minutes != null) {
            if (fin && minutes < minutes(c)) return "Refused: final lock is on; the break can only get longer.";
            ed.putInt("face_minutes", Math.max(0, minutes));
        }
        if (threshold != null) {
            if (fin && threshold > threshold(c)) return "Refused: final lock is on; the threshold can only go down.";
            if (threshold <= 0 || threshold >= 1) return "The threshold is a similarity between 0 and 1, e.g. 0.5";
            ed.putFloat("face_threshold", threshold);
        }
        if (pkgs != null) {
            Set<String> set = new HashSet<>();
            for (String p : pkgs.split(",")) if (!p.trim().isEmpty()) set.add(p.trim());
            if (fin && !set.containsAll(packages(c))) return "Refused: final lock is on; apps can only be added.";
            if (set.isEmpty()) return "Name at least one app, e.g. --es packages " + UsageWatcher.YT;
            ed.putStringSet("face_pkgs", set);
        }
        ed.commit();
        // Off, or shorter now: a break that's running ends at once.
        if (!on(c) || (minutes != null && until(c) > System.currentTimeMillis() + Math.max(minutes(c) * 60_000L, CLOSE_MS))) end(c);
        return status(c) + "\n" + Policy.apply(c);
    }

    static String status(Context c) {
        int n = enrolled(c).size();
        if (!on(c)) return "Face check: off" + (n > 0 ? " (" + n + " samples enrolled)" : "");
        if (n == 0) return "Face check: on, but no face enrolled yet. Run: adb shell am start -n dev.focuslock.phone/.FaceEnroll";
        String s = "Face check: on for " + labels(c, packages(c)) + "; "
                + (minutes(c) > 0 ? "closes for " + minutes(c) + " min" : "closes it")
                + " when it sees the enrolled face (" + n + " samples, threshold " + threshold(c) + ")";
        if (minutes(c) > 0 && until(c) > System.currentTimeMillis()) s += "; closed until " + Stretch.clock(c, until(c));
        return s;
    }

    static String labels(Context c, Set<String> pkgs) {
        List<String> out = new ArrayList<>();
        for (String p : pkgs) out.add(Stretch.label(c, p));
        return String.join(", ", out);
    }

    // Seen: close the watched apps for minutes(c).
    static void block(Context c, float similarity) {
        long until = System.currentTimeMillis() + Math.max(minutes(c) * 60_000L, CLOSE_MS);
        Set<String> held = new HashSet<>();
        for (String p : packages(c)) if (Stretch.setSuspended(c, p, true)) held.add(p);
        state(c).edit().putLong("until", until).putStringSet("held", held).commit();
        Log.i(Policy.TAG, String.format("face check: enrolled face seen (%.2f), %s closed until %s",
                similarity, held, Stretch.clock(c, until)));
    }

    // Lift the break when it's over. The daily limits, night mode and the
    // stretch limit keep their own hold.
    static void check(Context c) {
        long u = until(c);
        if (u == 0 || u > System.currentTimeMillis()) return;
        end(c);
    }

    static void end(Context c) {
        Set<String> held = state(c).getStringSet("held", Collections.<String>emptySet());
        state(c).edit().clear().commit();
        if (held.isEmpty()) return;
        for (String p : held) if (!Stretch.cooling(c, p) && !Night.blocks(c, p)) Stretch.setSuspended(c, p, false);
        UsageWatcher.check(c);   // suspends again whatever is over its daily limit
        Log.i(Policy.TAG, "face check: break over");
    }

    // Test mode: end the break now, without the daily limits stepping in.
    static void release(Context c) {
        Set<String> held = state(c).getStringSet("held", Collections.<String>emptySet());
        state(c).edit().clear().commit();
        for (String p : held) if (!Stretch.cooling(c, p) && !Night.blocks(c, p)) Stretch.setSuspended(c, p, false);
    }

    // ---- enrolled embeddings, in the app's private files ----

    static File file(Context c) { return new File(c.getFilesDir(), "face.bin"); }

    static List<float[]> enrolled(Context c) {
        List<float[]> out = new ArrayList<>();
        File f = file(c);
        if (!f.exists()) return out;
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            int n = in.readInt(), dim = in.readInt();
            for (int i = 0; i < n; i++) {
                float[] e = new float[dim];
                for (int k = 0; k < dim; k++) e[k] = in.readFloat();
                out.add(e);
            }
        } catch (Exception e) {
            Log.w(Policy.TAG, "face.bin unreadable", e);
        }
        return out;
    }

    static void save(Context c, List<float[]> samples) throws Exception {
        File tmp = new File(c.getFilesDir(), "face.bin.tmp");
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
            out.writeInt(samples.size());
            out.writeInt(samples.isEmpty() ? 0 : samples.get(0).length);
            for (float[] e : samples) for (float v : e) out.writeFloat(v);
        }
        if (!tmp.renameTo(file(c))) throw new java.io.IOException("can't save face.bin");
    }

    static float best(List<float[]> enrolled, float[] e) {
        float best = -1;
        for (float[] x : enrolled) best = Math.max(best, FaceModel.cosine(x, e));
        return best;
    }
}
