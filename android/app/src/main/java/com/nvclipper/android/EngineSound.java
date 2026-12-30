package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The sound of another engine, computed live from the car's rpm. See cpp/engine_sound.cpp. */
final class EngineSound {
    private static final String TAG = "EngineSound";
    private static final String KEY_ENGINE = "engine";
    private static final String KEY_LAST = "last";
    private static final String KEY_VOLUME = "volume";
    private static final String KEY_STRETCH = "stretch";
    private static final String KEY_BUFFER = "buffer_ms";
    /** Where the car's own red zone is assumed to start; the simulated engine reaches its redline there. */
    /** Chosen, not measured: the DR17V has no tachometer. Its engine without turbo gives most power at 6,200. */
    static final int CAR_REDLINE = 6500;
    static final int CAR_IDLE = 800;

    static final class Kind {
        final String id;
        final String name;
        final String detail;
        final String file;
        /** Set when the file only describes the engine and has no start point of its own */
        final String node;

        Kind(String id, String name, String detail, String file, String node) {
            this.id = id;
            this.name = name;
            this.detail = detail;
            this.file = file;
            this.node = node;
        }
    }

    static final Kind[] KINDS = {
            new Kind("lfa", "レクサス LFA", "V10　9,000", "atg-video-2/10_lfa_v10.mr", null),
            new Kind("f136", "フェラーリ 458", "V8　9,000", "atg-video-2/08_ferrari_f136_v8.mr", null),
            new Kind("412t2", "フェラーリ 412 T2", "F1　V12　18,000", "atg-video-2/12_ferrari_412_t2.mr", null),
            new Kind("2jz", "スープラ", "2JZ　直列6　6,000", "atg-video-2/03_2jz.mr", null),
            new Kind("ej25_uh", "インプレッサ WRX", "EJ25 不等長　6,500", "atg-video-2/02_subaru_ej25_uh.mr", null),
            new Kind("ej25_eh", "レガシィ", "EJ25 等長　6,500", "atg-video-2/01_subaru_ej25_eh.mr", null),
            new Kind("ej25", "インプレッサ 2.5 RS", "EJ25 初期版　6,500", "atg-video-1/06_subaru_ej25.mr", null),
            new Kind("vtec", "インテグラ タイプ R", "B18C5　直列4　8,400", "atg-video-1/05_honda_vtec.mr", null),
            new Kind("m52", "BMW 328i", "M52B28　直列6　7,000", "bmw/M52B28.mr", "M52B28"),
            new Kind("audi23", "アウディ クーペ", "2.3　直列5　6,000", "atg-video-1/07_audi_i5.mr", null),
            new Kind("audi22", "アウディ クワトロ", "2.2　直列5　7,500", "audi/i5.mr", "audi_i5_2_2L"),
            new Kind("ls", "コルベット", "LS　V8　6,500", "atg-video-2/07_gm_ls.mr", null),
            new Kind("454", "シボレー 454 SS", "454　V8　5,500", "chevrolet/chev_truck_454.mr", "chev_truck_454"),
            new Kind("454e", "シェベル SS", "454 チューン　V8　5,500", "chevrolet/engine_03_for_e1.mr", "engine_03_for_e1"),
            new Kind("v6_60", "フィエロ GT", "60度 V6　5,500", "atg-video-2/04_60_degree_v6.mr", null),
            new Kind("v6_even", "ビュイック GN", "等間隔爆発 V6　5,500", "atg-video-2/06_even_fire_v6.mr", null),
            new Kind("v6_odd", "ジープ CJ-5", "不等間隔爆発 V6　5,500", "atg-video-2/05_odd_fire_v6.mr", null),
            new Kind("hayabusa", "スズキ 隼", "直列4　11,000", "atg-video-1/04_hayabusa.mr", null),
            new Kind("harley", "ハーレー", "ショベルヘッド　V2　5,000", "atg-video-1/03_harley_davidson_shovelhead.mr", null),
            new Kind("merlin", "スピットファイア", "マーリン　V12　3,000", "atg-video-2/11_merlin_v12.mr", null),
            new Kind("radial9", "ステアマン", "星型9　3,000", "atg-video-2/09_radial_9.mr", null),
            new Kind("radial5", "ライアン PT-22", "星型5　3,000", "atg-video-1/08_radial_5.mr", null),
            new Kind("trx", "ホンダ TRX", "単気筒　5,000", "atg-video-1/01_honda_trx520.mr", null),
            new Kind("kohler", "芝刈り機", "コーラー　V2　3,600", "atg-video-1/02_kohler_ch750.mr", null),
    };

    interface Listener {
        void onEngineSoundChanged();
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor(r -> new Thread(r, "engine-loader"));
    private static boolean libraryLoaded;
    private static volatile Kind selected;
    private static volatile Kind loading;
    private static volatile String problem;
    private static volatile long preferredFrameAt;
    private static Listener listener;
    private static volatile boolean quiet;

    private EngineSound() {
    }

    static void listen(Listener value) {
        listener = value;
    }

    static boolean isOn() {
        return selected != null;
    }

    static Kind selected() {
        return selected;
    }

    /** The engine to show while the sound is off: the last one that was on. */
    static Kind shown(Context context) {
        if (selected != null) {
            return selected;
        }
        String id = prefs(context).getString(KEY_LAST, KINDS[0].id);
        for (Kind kind : KINDS) {
            if (kind.id.equals(id)) {
                return kind;
            }
        }
        return KINDS[0];
    }

    /** Keeps the engine down while someone talks to the assistant. */
    /** By the name in the list, or 次 and 前 for the neighbours of the one shown; null when there is none. */
    static Kind named(Context context, String name) {
        int step = name.equals("次") ? 1 : name.equals("前") ? -1 : 0;
        for (int i = 0; i < KINDS.length; i++) {
            if (step != 0 ? KINDS[i] == shown(context) : KINDS[i].name.equals(name)) {
                return KINDS[(i + step + KINDS.length) % KINDS.length];
            }
        }
        return null;
    }

    static void setQuiet(Context context, boolean value) {
        quiet = value;
        applySettings(context);
    }

    static boolean isLoading() {
        return loading != null;
    }

    static String problem() {
        return problem;
    }

    /** Brings back the engine that was chosen last time. */
    static void restore(Context context) {
        if (selected != null) {
            return;
        }
        String id = prefs(context).getString(KEY_ENGINE, "");
        for (Kind kind : KINDS) {
            if (kind.id.equals(id)) {
                select(context, kind);
                return;
            }
        }
    }

    /** null turns the sound off. */
    static void select(Context context, Kind kind) {
        Context app = context.getApplicationContext();
        prefs(app).edit().putString(KEY_ENGINE, kind == null ? "" : kind.id)
                .putString(KEY_LAST, (kind == null ? shown(app) : kind).id).apply();
        selected = kind;
        problem = null;
        loading = kind;
        LOADER.execute(() -> load(app, kind));
        changed();
    }

    private static void load(Context app, Kind kind) {
        if (selected != kind) {
            return;
        }
        String error = null;
        try {
            if (kind == null) {
                if (libraryLoaded) {
                    nativeStop();
                }
                return;
            }
            if (!libraryLoaded) {
                System.loadLibrary("engine_sound");
                libraryLoaded = true;
            }
            File root = unpack(app);
            File script = new File(root, "selected.mr");
            write(script, script(kind));
            applySettings(app);
            nativeStart();
            error = nativeLoad(root.getPath(), script.getPath(), CAR_IDLE / (double) CAR_REDLINE);
            if (error == null) {
                // By now the old engine has faded out and can be freed
                SystemClock.sleep(300);
                nativeCollect();
            }
        } catch (IOException | UnsatisfiedLinkError exc) {
            error = String.valueOf(exc.getMessage());
        }
        if (error != null) {
            Log.w(TAG, kind.id + ": " + error);
        }
        if (selected == kind) {
            problem = error;
            loading = null;
        }
        changed();
    }

    private static String script(Kind kind) {
        String head = "import \"engine_sim.mr\"\nimport \"engines/" + kind.file + "\"\n";
        String start = kind.node == null ? "" : "public node main {\n    set_engine(" + kind.node + "())\n}\n";
        return head + start + "main()\n";
    }

    private static void changed() {
        MAIN.post(() -> {
            if (listener != null) {
                listener.onEngineSoundChanged();
            }
        });
    }

    /** Called from the CAN reader for every frame that carries rpm. */
    static void onCar(double rpm, boolean preferred) {
        long now = SystemClock.elapsedRealtime();
        if (preferred) {
            preferredFrameAt = now;
        } else if (now - preferredFrameAt < 250) {
            return;
        }
        if (selected != null && libraryLoaded) {
            nativeCar(rpm);
        }
    }

    static double volume(Context context) {
        return prefs(context).getFloat(KEY_VOLUME, 0.4f);
    }

    static void setVolume(Context context, double value) {
        prefs(context).edit().putFloat(KEY_VOLUME, (float) value).apply();
        applySettings(context);
    }

    static boolean stretch(Context context) {
        return prefs(context).getBoolean(KEY_STRETCH, true);
    }

    static void setStretch(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_STRETCH, value).apply();
        applySettings(context);
    }

    /** Milliseconds computed ahead; 0 lets it grow by itself when the sound breaks up. */
    static int buffer(Context context) {
        return prefs(context).getInt(KEY_BUFFER, 0);
    }

    static void setBuffer(Context context, int value) {
        prefs(context).edit().putInt(KEY_BUFFER, value).apply();
        applySettings(context);
    }

    private static void applySettings(Context context) {
        if (libraryLoaded) {
            // Loudness is heard on a curve, so the lower half of the slider would do little without the square
            double volume = volume(context);
            nativeSettings(volume * volume * (quiet ? 0 : 1), stretch(context) ? CAR_REDLINE : 0, buffer(context));
        }
    }

    static String stats() {
        return libraryLoaded && selected != null ? nativeStats() : "";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("engine_sound", Context.MODE_PRIVATE);
    }

    /** The simulator reads its engines from files, so copy them out of the app once per installed version. */
    private static File unpack(Context app) throws IOException {
        File root = new File(app.getFilesDir(), "engine-sim");
        File done = new File(root, "unpacked-" + new File(app.getPackageCodePath()).lastModified());
        if (!done.exists()) {
            delete(root);
            copy(app.getAssets(), "engine-sim", root);
            write(done, "");
        }
        return root;
    }

    private static void copy(AssetManager assets, String from, File to) throws IOException {
        String[] children = assets.list(from);
        if (children != null && children.length > 0) {
            if (!to.isDirectory() && !to.mkdirs()) {
                throw new IOException("can't create " + to);
            }
            for (String child : children) {
                copy(assets, from + "/" + child, new File(to, child));
            }
            return;
        }
        try (InputStream in = assets.open(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[65536];
            for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                out.write(buffer, 0, n);
            }
        }
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        file.delete();
    }

    private static void write(File file, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static native String nativeLoad(String root, String script, double idle);
    private static native void nativeStart();
    private static native void nativeStop();
    private static native void nativeCollect();
    private static native void nativeCar(double rpm);
    private static native void nativeSettings(double volume, double carRedline, double bufferMs);
    private static native String nativeStats();
}
