package app.smartteleprompter.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.getcapacitor.JSArray;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

/**
 * Continuous offline speech recognition with Vosk (English).
 *
 * Unlike Android's SpeechRecognizer this keeps one AudioRecord open for the
 * whole session and streams words as they are spoken: no restarts, no beeps,
 * no words lost between utterances. The model ships inside the APK
 * (assets/vosk-model-en, fetched by scripts/fetch-vosk-model.mjs) and is copied
 * to internal storage once, because Vosk needs real files.
 *
 * Recognition is limited to the words of the current script (plus "[unk]" for
 * anything else), which makes the small model fast and accurate for reading.
 *
 * The same microphone stream can be recorded as an audio take (TakeWriter):
 * an external mic can only be opened once, so recording and voice tracking
 * have to share it. Audio is captured at full quality (48 kHz when the
 * device allows) for the take and downsampled to 16 kHz for Vosk.
 *
 * All Listener callbacks run on the main thread.
 */
final class VoskEngine {

    interface Listener {
        void onModelProgress(int percent);
        void onReady();
        void onPartial(String text);
        void onFinal(String text);
        void onFailure(String reason, boolean modelProblem);
        /** A take ended on its own (microphone failure) and was saved. */
        default void onTakeEnded(String savedTo, String error) {}
        /** Input level of the open microphone in dBFS, about ten times a second. */
        default void onLevel(float db) {}
        /** The microphone Android actually records from (null when closed). */
        default void onRouted(AudioDeviceInfo device) {}
    }

    interface TakeCallback {
        void done(String savedTo, String error);
    }

    private static final String TAG = "VoskEngine";
    private static final String ASSET_DIR = "vosk-model-en";
    private static final String VERSION_FILE = "version.txt";
    // Rate Vosk works at; the microphone runs at the first CAPTURE_RATES
    // entry the device accepts.
    private static final int SAMPLE_RATE = 16000;
    private static final int[] CAPTURE_RATES = { 48000, 44100, SAMPLE_RATE };
    private static final int MAX_GRAMMAR_WORDS = 4000;

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();

    // Owned by the worker thread (recognizer also read under `lock`).
    private Model model;
    private Recognizer recognizer;
    private String recognizerGrammar;

    private AudioRecord audio;
    private Thread audioThread;
    private volatile boolean running = false;
    private volatile boolean paused = true;
    private int captureRate = SAMPLE_RATE;

    // Microphone to record from (null = system default). Resolved by the
    // plugin on the main thread: AudioManager.getDevices() returns nothing on
    // threads without a Looper, such as this engine's worker.
    private volatile AudioDeviceInfo preferredDevice;
    // Mic kept open only to show its level (microphone picker).
    private volatile boolean monitoring = false;
    private boolean communicationDeviceSet = false;

    // Current audio take; written by the audio thread under takeLock.
    private final Object takeLock = new Object();
    private TakeWriter take;

    VoskEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    static boolean supports(String lang) {
        return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("en");
    }

    /**
     * Builds a Vosk grammar (JSON array) from the script: every distinct word
     * plus "[unk]". Returns null for an empty script (free recognition).
     */
    static String grammarFrom(JSArray lines) {
        if (lines == null) return null;
        Set<String> words = new LinkedHashSet<>();
        try {
            List<Object> items = lines.toList();
            for (Object item : items) {
                if (item == null) continue;
                String text = item.toString().toLowerCase(Locale.ROOT).replace('’', '\'').replace('‘', '\'');
                for (String raw : text.split("[^a-z']+")) {
                    String w = raw.replaceAll("^'+|'+$", "");
                    if (!w.isEmpty()) words.add(w);
                    if (words.size() >= MAX_GRAMMAR_WORDS) break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not read script lines", e);
            return null;
        }
        if (words.isEmpty()) return null;
        JSONArray grammar = new JSONArray();
        for (String w : words) grammar.put(w);
        grammar.put("[unk]");
        return grammar.toString();
    }

    /** Starts (or resumes) listening. Calls onReady once audio flows. */
    void start(String lang, String grammar) {
        worker.execute(() -> {
            try {
                ensureModel();
            } catch (Exception e) {
                Log.e(TAG, "Model unavailable", e);
                post(() -> listener.onFailure("model: " + e.getMessage(), true));
                return;
            }
            try {
                synchronized (lock) {
                    if (recognizer == null || !same(grammar, recognizerGrammar)) {
                        if (recognizer != null) recognizer.close();
                        recognizer = grammar != null
                            ? new Recognizer(model, SAMPLE_RATE, grammar)
                            : new Recognizer(model, SAMPLE_RATE);
                        recognizerGrammar = grammar;
                    } else {
                        recognizer.reset();
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Recognizer failed", e);
                post(() -> listener.onFailure("recognizer: " + e.getMessage(), true));
                return;
            }
            try {
                openAudio();
            } catch (Exception e) {
                Log.e(TAG, "Microphone failed", e);
                post(() -> listener.onFailure("audio: " + e.getMessage(), false));
                return;
            }
            paused = false;
            post(listener::onReady);
        });
    }

    /**
     * Stops delivering words but keeps the microphone open, so a quick
     * restart is seamless. Flushes the current utterance as a final result.
     */
    void pause() {
        if (paused) return;
        paused = true;
        worker.execute(() -> {
            String text;
            synchronized (lock) {
                if (recognizer == null) return;
                text = textOf(recognizer.getFinalResult(), "text");
                recognizer.reset();
            }
            if (!text.isEmpty()) post(() -> listener.onFinal(text));
        });
    }

    /**
     * Closes the microphone (model and recognizer stay loaded). While a take
     * is recording the microphone stays open and only recognition stops.
     */
    void release() {
        paused = true;
        worker.execute(() -> {
            if (!isRecording() && !monitoring) closeAudio();
        });
    }

    /** Selects the microphone (null = system default); applies at once. */
    void setPreferredDevice(AudioDeviceInfo device) {
        preferredDevice = device;
        worker.execute(() -> {
            if (audio != null) applyRouting(audio);
        });
    }

    /** Keeps the microphone open just to show its level, or ends that. */
    void setMonitoring(boolean on) {
        monitoring = on;
        worker.execute(() -> {
            if (on) {
                try {
                    openAudio();
                } catch (Exception e) {
                    Log.e(TAG, "Microphone failed", e);
                    post(() -> listener.onFailure("audio: " + e.getMessage(), false));
                }
            } else if (paused && !isRecording()) {
                closeAudio();
            }
        });
    }

    boolean isRecording() {
        synchronized (takeLock) {
            return take != null;
        }
    }

    /** Starts a new audio take (opens the microphone if needed). */
    void startRecording(TakeCallback callback) {
        worker.execute(() -> {
            try {
                openAudio();
                synchronized (takeLock) {
                    if (take != null) take.discard();
                    take = new TakeWriter(context, captureRate);
                }
                post(() -> callback.done(null, null));
            } catch (Exception e) {
                Log.e(TAG, "Recording failed to start", e);
                post(() -> callback.done(null, "Could not start recording: " + e.getMessage()));
            }
        });
    }

    /**
     * Ends the take and saves it. keepMic: voice tracking is still using the
     * microphone, so it stays open.
     */
    void stopRecording(boolean keepMic, TakeCallback callback) {
        worker.execute(() -> {
            TakeWriter finished;
            synchronized (takeLock) {
                finished = take;
                take = null;
            }
            if (!keepMic && paused && !monitoring) closeAudio();
            if (finished == null) {
                post(() -> callback.done(null, "Not recording"));
                return;
            }
            try {
                String saved = finished.finish();
                Log.i(TAG, "Take saved: " + saved + " (" + Math.round(finished.seconds()) + " s)");
                post(() -> callback.done(saved, null));
            } catch (Exception e) {
                Log.e(TAG, "Saving the take failed", e);
                post(() -> callback.done(null, "Could not save the recording: " + e.getMessage()));
            }
        });
    }

    void destroy() {
        paused = true;
        worker.execute(() -> {
            closeAudio();
            TakeWriter unfinished;
            synchronized (takeLock) {
                unfinished = take;
                take = null;
            }
            if (unfinished != null) {
                try {
                    unfinished.finish();
                } catch (Exception e) {
                    Log.e(TAG, "Saving the take failed", e);
                }
            }
            synchronized (lock) {
                if (recognizer != null) recognizer.close();
                recognizer = null;
                recognizerGrammar = null;
            }
            if (model != null) model.close();
            model = null;
        });
        worker.shutdown();
    }

    // --- model ---------------------------------------------------------------

    private void ensureModel() throws IOException {
        if (model != null) return;
        LibVosk.setLogLevel(LogLevel.WARNINGS);
        AssetManager assets = context.getAssets();
        String version = readAsset(assets, ASSET_DIR + "/" + VERSION_FILE).trim();
        File target = new File(context.getFilesDir(), ASSET_DIR);
        File versionFile = new File(target, VERSION_FILE);
        if (!versionFile.exists() || !version.equals(readFile(versionFile).trim())) {
            copyModel(assets, target);
        }
        model = new Model(target.getAbsolutePath());
    }

    private void copyModel(AssetManager assets, File target) throws IOException {
        List<String> files = new ArrayList<>();
        listAssets(assets, ASSET_DIR, files);
        File tmp = new File(context.getFilesDir(), ASSET_DIR + ".tmp");
        deleteRecursively(tmp);
        int done = 0;
        int lastPercent = -1;
        for (String path : files) {
            File out = new File(tmp, path.substring(ASSET_DIR.length() + 1));
            File parent = out.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create " + parent);
            }
            try (InputStream in = assets.open(path); OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            done++;
            int percent = Math.min(99, done * 100 / files.size());
            if (percent != lastPercent) {
                lastPercent = percent;
                post(() -> listener.onModelProgress(percent));
            }
        }
        deleteRecursively(target);
        if (!tmp.renameTo(target)) throw new IOException("Cannot move model into place");
        post(() -> listener.onModelProgress(100));
    }

    private static void listAssets(AssetManager assets, String path, List<String> out) throws IOException {
        String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            out.add(path);
            return;
        }
        for (String child : children) listAssets(assets, path + "/" + child, out);
    }

    // --- audio ---------------------------------------------------------------

    @SuppressLint("MissingPermission") // checked by SpeechPlugin before start
    private void openAudio() {
        if (audio != null && running) return;
        AudioRecord rec = null;
        search:
        for (int rate : CAPTURE_RATES) {
            int minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) continue;
            // Half a second of headroom, so disk writes never cause dropouts.
            int bufSize = Math.max(minBuf, rate);
            for (int source : new int[] { MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC }) {
                rec = new AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    captureRate = rate;
                    break search;
                }
                rec.release();
                rec = null;
            }
        }
        if (rec == null) throw new IllegalStateException("AudioRecord could not be initialized");
        Log.i(TAG, "Microphone open at " + captureRate + " Hz");
        applyRouting(rec);
        rec.addOnRoutingChangedListener(
            (android.media.AudioRouting.OnRoutingChangedListener) r -> {
                AudioDeviceInfo routed = routedDevice((AudioRecord) r);
                if (routed != null) listener.onRouted(routed);
            },
            main
        );
        rec.startRecording();
        if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release();
            throw new IllegalStateException("Microphone is busy");
        }
        audio = rec;
        running = true;
        final AudioRecord source = rec;
        audioThread = new Thread(() -> readLoop(source), "vosk-audio");
        audioThread.start();
    }

    /**
     * Points the recording at the chosen microphone.
     */
    private void applyRouting(AudioRecord rec) {
        AudioDeviceInfo device = preferredDevice;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        // Bluetooth headset mics only deliver audio while they are the
        // phone's communication device.
        if (am != null && Build.VERSION.SDK_INT >= 31) {
            if (MicDevices.isBluetoothSco(device)) {
                communicationDeviceSet = am.setCommunicationDevice(device);
            } else if (communicationDeviceSet) {
                am.clearCommunicationDevice();
                communicationDeviceSet = false;
            }
        }
        boolean ok = rec.setPreferredDevice(device);
        Log.i(TAG, "Preferred mic: " + (device == null ? "system default" : MicDevices.label(device)) + " ok=" + ok);
        reportRoutedSoon(rec);
    }

    // Android does not always fire the routing listener for the first route,
    // so check the device actually used shortly after a (re)route. Runs on
    // the main thread (device queries need a Looper).
    private void reportRoutedSoon(AudioRecord rec) {
        for (long delay : new long[] { 150, 700, 2000 }) {
            main.postDelayed(() -> {
                if (audio != rec) return;
                AudioDeviceInfo routed = routedDevice(rec);
                // Some phones (Xiaomi HyperOS with USB mics) report no device
                // at all; the mic Android accepted as preferred is then the
                // best available answer.
                if (routed == null) routed = preferredDevice;
                if (routed != null) listener.onRouted(routed);
            }, delay);
        }
    }

    /**
     * The input device Android really records from. getRoutedDevice() returns
     * null for USB mics on some phones (e.g. Xiaomi HyperOS); the system's
     * recording configuration for our audio session still names the device.
     */
    private AudioDeviceInfo routedDevice(AudioRecord rec) {
        try {
            AudioDeviceInfo routed = rec.getRoutedDevice();
            if (routed != null) return routed;
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            for (android.media.AudioRecordingConfiguration c : am.getActiveRecordingConfigurations()) {
                if (c.getClientAudioSessionId() == rec.getAudioSessionId() && c.getAudioDevice() != null) {
                    return c.getAudioDevice();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not read the routed microphone", e);
        }
        return null;
    }

    private void readLoop(AudioRecord source) {
        // 50 ms of audio per read: words appear quickly without wasting CPU.
        short[] buf = new short[captureRate / 20];
        Downsampler down = new Downsampler(captureRate, SAMPLE_RATE, buf.length);
        String lastPartial = "";
        while (running) {
            int n = source.read(buf, 0, buf.length);
            if (n < 0) {
                Log.w(TAG, "AudioRecord.read error " + n);
                running = false;
                endTakeAfterFailure();
                post(() -> listener.onFailure("audio read error " + n, false));
                break;
            }
            if (n > 0) {
                writeTake(buf, n);
                reportLevel(buf, n);
            }
            if (n == 0 || paused) {
                lastPartial = "";
                continue;
            }
            int m = down.process(buf, n);
            if (m == 0) continue;
            String finalText = null;
            String partial = null;
            synchronized (lock) {
                if (recognizer == null) continue;
                if (recognizer.acceptWaveForm(down.out, m)) {
                    finalText = textOf(recognizer.getResult(), "text");
                } else {
                    partial = textOf(recognizer.getPartialResult(), "partial");
                }
            }
            if (finalText != null) {
                lastPartial = "";
                if (!finalText.isEmpty()) {
                    final String t = finalText;
                    post(() -> listener.onFinal(t));
                }
            } else if (!partial.isEmpty() && !partial.equals(lastPartial)) {
                lastPartial = partial;
                final String t = partial;
                post(() -> listener.onPartial(t));
            }
        }
    }

    private long lastLevelAt = 0;
    private int levelPeak = 0;

    // Peak level, sent about ten times a second (audio thread only).
    private void reportLevel(short[] buf, int n) {
        for (int i = 0; i < n; i++) {
            int v = Math.abs(buf[i]);
            if (v > levelPeak) levelPeak = v;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastLevelAt < 100) return;
        lastLevelAt = now;
        float db = levelPeak <= 0 ? -90f : (float) (20 * Math.log10(levelPeak / 32768.0));
        levelPeak = 0;
        post(() -> listener.onLevel(db));
    }

    private void writeTake(short[] buf, int n) {
        synchronized (takeLock) {
            if (take == null) return;
            try {
                take.write(buf, n);
            } catch (IOException e) {
                Log.e(TAG, "Writing the take failed", e);
                take.discard();
                take = null;
                post(() -> listener.onTakeEnded(null, "Recording stopped: " + e.getMessage()));
            }
        }
    }

    private void endTakeAfterFailure() {
        TakeWriter unfinished;
        synchronized (takeLock) {
            unfinished = take;
            take = null;
        }
        if (unfinished == null) return;
        worker.execute(() -> {
            try {
                String saved = unfinished.finish();
                post(() -> listener.onTakeEnded(saved, "The microphone stopped; the take was saved."));
            } catch (Exception e) {
                post(() -> listener.onTakeEnded(null, "Could not save the recording: " + e.getMessage()));
            }
        });
    }

    /**
     * Converts the capture rate to Vosk's 16 kHz by averaging the input
     * samples that fall into each output sample (a box low-pass filter;
     * plenty for speech recognition). Keeps its phase across chunks.
     */
    private static final class Downsampler {
        final short[] out;
        private final double step;
        private double pos = 0;

        Downsampler(int fromRate, int toRate, int maxIn) {
            step = (double) fromRate / toRate;
            out = new short[(int) Math.ceil(maxIn / step) + 1];
        }

        int process(short[] in, int n) {
            if (step == 1.0) {
                System.arraycopy(in, 0, out, 0, n);
                return n;
            }
            int m = 0;
            while (pos + step <= n && m < out.length) {
                int from = (int) pos;
                int to = Math.max(from + 1, (int) (pos + step));
                long sum = 0;
                for (int i = from; i < to; i++) sum += in[i];
                out[m++] = (short) (sum / (to - from));
                pos += step;
            }
            pos -= n;
            if (pos < 0) pos = 0;
            return m;
        }
    }

    private void closeAudio() {
        running = false;
        Thread t = audioThread;
        audioThread = null;
        if (t != null) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (audio != null) {
            try {
                audio.stop();
            } catch (Exception ignored) {}
            audio.release();
            audio = null;
            post(() -> listener.onRouted(null));
        }
        if (communicationDeviceSet && Build.VERSION.SDK_INT >= 31) {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.clearCommunicationDevice();
            communicationDeviceSet = false;
        }
    }

    // --- helpers -------------------------------------------------------------

    private void post(Runnable r) {
        main.post(r);
    }

    /** Vosk returns JSON; "[unk]" marks words outside the grammar. */
    private static String textOf(String json, String key) {
        try {
            String text = new JSONObject(json).optString(key, "");
            return text.replace("[unk]", " ").replaceAll("\\s+", " ").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String readAsset(AssetManager assets, String path) throws IOException {
        try (InputStream in = assets.open(path)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static String readFile(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void deleteRecursively(File f) {
        if (!f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
