package app.smartteleprompter.android;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.JSArray;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Native speech recognition for the WebView, which lacks the Web Speech API.
 *
 * Preferred engine: Vosk (see VoskEngine) - continuous, offline, the
 * microphone stays open and words stream in one by one. Used for every
 * language with a Vosk model; JS stop()/start() cycles only pause/resume it.
 *
 * Fallback engine: Android's SpeechRecognizer, for other languages or when a
 * Vosk model cannot be downloaded. It stops after every utterance or pause. To behave
 * like the browser's continuous mode, a session keeps restarting the
 * recognizer until JS calls stop(). Events sent to JS ("start", "result",
 * "error", "end") carry the session number so the JS shim can drop events
 * from sessions it already replaced (see src/native/speechRecognitionShim.js).
 */
@CapacitorPlugin(
    name = "NativeSpeech",
    permissions = { @Permission(alias = "microphone", strings = { Manifest.permission.RECORD_AUDIO }) }
)
public class SpeechPlugin extends Plugin {

    private static final String TAG = "NativeSpeech";
    private static final String PREFS = "native_speech";
    private static final String PREF_MUTED = "streams_muted";
    // Streams that carry the recognizer's start "beep" on common devices.
    private static final int[] BEEP_STREAMS = { AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION };

    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer recognizer;
    private int session = 0;
    private boolean listening = false;
    private boolean pausedInBackground = false;
    private boolean continuous = true;
    private boolean interimResults = true;
    private String lang = "en-US";
    private boolean streamsMuted = false;
    // Backoff for turns that fail right away (no network, no language pack),
    // so the restart loop cannot spin and drain the battery.
    private long turnStartedAt = 0;
    private int quickFailures = 0;

    // Vosk engine state
    private static final long VOSK_RELEASE_DELAY_MS = 3000;
    private VoskEngine vosk;
    private boolean usingVosk = false;
    private String voskGrammar;
    private final Set<String> voskUnavailable = new HashSet<>();
    private final Runnable releaseVosk = () -> {
        if (!listening && vosk != null) vosk.release();
    };

    // Microphone picker
    private static final String PREF_MIC = "mic_key";
    private boolean micTestWanted = false;
    private android.media.AudioDeviceInfo activeMic;

    private final android.media.AudioDeviceCallback micDeviceCallback = new android.media.AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) {
            micDevicesChanged();
        }

        @Override
        public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) {
            micDevicesChanged();
        }
    };

    @Override
    public void load() {
        vosk = new VoskEngine(getContext(), new VoskListener());
        applyMicChoice();
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.registerAudioDeviceCallback(micDeviceCallback, main);
        new Thread(() -> TakeWriter.recoverLeftovers(getContext()), "take-recovery").start();
        // If the process died while listening, the beep streams may still be
        // muted from last time: restore them.
        if (prefs().getBoolean(PREF_MUTED, false)) {
            streamsMuted = true;
            setBeepMuted(false);
        }
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "microphonePermissionCallback");
            return;
        }
        startSession(call);
    }

    @PermissionCallback
    private void microphonePermissionCallback(PluginCall call) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) {
            startSession(call);
        } else {
            call.reject("Microphone permission denied");
        }
    }

    @PluginMethod
    public void stop(PluginCall call) {
        final int target = call.getInt("session", session);
        main.post(() -> {
            if (target == session && listening) finish(session);
        });
        call.resolve();
    }

    // --- microphone picker ----------------------------------------------------

    private JSObject micState() {
        JSObject state = new JSObject();
        state.put("devices", MicDevices.describeAll(getContext()));
        String key = prefs().getString(PREF_MIC, null);
        // A chosen mic that is unplugged right now still counts as chosen:
        // it is used again as soon as it comes back.
        state.put("selected", key == null ? "auto" : key);
        state.put("selectedAvailable", key == null || MicDevices.find(getContext(), key) != null);
        state.put("active", activeMic == null ? null : MicDevices.describe(activeMic));
        return state;
    }

    // The chosen mic if connected, else the best external one (automatic
    // mode, or the chosen mic is unplugged). Main thread only.
    private void applyMicChoice() {
        android.media.AudioDeviceInfo device = MicDevices.find(getContext(), prefs().getString(PREF_MIC, null));
        if (device == null) device = MicDevices.bestExternal(getContext());
        vosk.setPreferredDevice(device);
    }

    private void micDevicesChanged() {
        applyMicChoice();
        notifyListeners("micDevicesChanged", micState());
    }

    @PluginMethod
    public void listMicrophones(PluginCall call) {
        main.post(() -> call.resolve(micState()));
    }

    @PluginMethod
    public void selectMicrophone(PluginCall call) {
        String key = call.getString("key", "auto");
        String stored = "auto".equals(key) ? null : key;
        main.post(() -> {
            prefs().edit().putString(PREF_MIC, stored).apply();
            applyMicChoice();
            call.resolve(micState());
        });
    }

    /** Opens the microphone only to show its level in the picker. */
    @PluginMethod
    public void setMicTest(PluginCall call) {
        boolean on = Boolean.TRUE.equals(call.getBoolean("on", false));
        if (on && getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "micTestPermissionCallback");
            return;
        }
        applyMicTest(on);
        call.resolve();
    }

    @PermissionCallback
    private void micTestPermissionCallback(PluginCall call) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) {
            applyMicTest(true);
            call.resolve();
        } else {
            call.reject("Microphone permission denied");
        }
    }

    private void applyMicTest(boolean on) {
        main.post(() -> {
            micTestWanted = on;
            vosk.setMonitoring(on);
        });
    }

    // --- audio takes (recorded from the same microphone stream) -------------

    @PluginMethod
    public void startRecording(PluginCall call) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "recordPermissionCallback");
            return;
        }
        beginTake(call);
    }

    @PermissionCallback
    private void recordPermissionCallback(PluginCall call) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) {
            beginTake(call);
        } else {
            call.reject("Microphone permission denied");
        }
    }

    private void beginTake(PluginCall call) {
        main.post(() -> {
            main.removeCallbacks(releaseVosk);
            vosk.startRecording((saved, error) -> {
                if (error != null) call.reject(error);
                else call.resolve();
            });
        });
    }

    @PluginMethod
    public void stopRecording(PluginCall call) {
        main.post(() -> {
            boolean keepMic = listening && usingVosk && !pausedInBackground;
            vosk.stopRecording(keepMic, (saved, error) -> {
                if (error != null) {
                    call.reject(error);
                    return;
                }
                JSObject result = new JSObject();
                result.put("savedTo", saved);
                call.resolve(result);
            });
        });
    }

    // The microphone may not run in the background: end the take and save it.
    private void stopTakeInBackground() {
        if (!vosk.isRecording()) return;
        vosk.stopRecording(false, (saved, error) -> {
            JSObject data = new JSObject();
            if (saved != null) data.put("savedTo", saved);
            if (error != null) data.put("error", error);
            notifyListeners("recordingStopped", data);
        });
    }

    private void startVosk(PluginCall call) {
        JSArray lines = call.getArray("scriptLines");
        voskGrammar = VoskEngine.grammarFrom(lines);
        main.removeCallbacks(releaseVosk);
        if (recognizer != null) {
            try {
                recognizer.cancel();
            } catch (Exception ignored) {}
        }
        setBeepMuted(false);
        usingVosk = true;
        vosk.start(lang, voskGrammar); // "start" is emitted once audio runs
        call.resolve();
    }

    private class VoskListener implements VoskEngine.Listener {

        @Override
        public void onLevel(float db) {
            JSObject data = new JSObject();
            data.put("db", db);
            notifyListeners("micLevel", data);
        }

        @Override
        public void onRouted(android.media.AudioDeviceInfo device) {
            activeMic = device;
            JSObject data = new JSObject();
            data.put("active", device == null ? null : MicDevices.describe(device));
            notifyListeners("micRouted", data);
        }

        @Override
        public void onTakeEnded(String savedTo, String error) {
            JSObject data = new JSObject();
            if (savedTo != null) data.put("savedTo", savedTo);
            if (error != null) data.put("error", error);
            notifyListeners("recordingStopped", data);
        }

        @Override
        public void onModelProgress(int percent) {
            JSObject data = new JSObject();
            data.put("session", session);
            data.put("percent", percent);
            notifyListeners("modelProgress", data);
        }

        @Override
        public void onReady() {
            if (usingVosk && listening) emit("start", session, null);
        }

        @Override
        public void onPartial(String text) {
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "partial: " + text);
            if (usingVosk && listening) emitText(session, text, false);
        }

        @Override
        public void onFinal(String text) {
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "final: " + text);
            // Also sent while paused: lets the JS side close the utterance.
            if (usingVosk) emitText(session, text, true);
        }

        @Override
        public void onFailure(String reason, boolean modelProblem) {
            Log.w(TAG, "Vosk failed (" + reason + "), falling back to Android recognizer");
            if (modelProblem) voskUnavailable.add(lang);
            vosk.release();
            if (!usingVosk) return;
            usingVosk = false;
            if (!listening) return;
            if (!modelProblem || !SpeechRecognizer.isRecognitionAvailable(getContext())) {
                emit("error", session, "audio-capture");
                finish(session);
                return;
            }
            // Same session continues with the system recognizer.
            onModelProgress(100);
            setBeepMuted(true);
            listen();
            emit("start", session, null);
        }
    }

    private void startSession(PluginCall call) {
        main.post(() -> {
            String requestedLang = call.getString("lang");
            String nextLang = requestedLang != null && !requestedLang.isEmpty() ? requestedLang : "en-US";
            boolean voskPossible = VoskEngine.supports(nextLang) && !voskUnavailable.contains(nextLang);
            if (!voskPossible && !SpeechRecognizer.isRecognitionAvailable(getContext())) {
                call.reject("Speech recognition is not available on this device");
                return;
            }
            // A new session silently replaces any running one. The recognizer
            // itself is reused: re-creating it right away often fails with
            // ERROR_RECOGNIZER_BUSY while the old instance shuts down.
            session = call.getInt("session", session + 1);
            if (recognizer != null) {
                try {
                    recognizer.cancel();
                } catch (Exception ignored) {}
                recognizer.setRecognitionListener(new Listener(session));
            }
            String requested = call.getString("lang");
            lang = requested != null && !requested.isEmpty() ? requested : "en-US";
            continuous = call.getBoolean("continuous", true);
            interimResults = call.getBoolean("interimResults", true);
            listening = true;
            pausedInBackground = false;
            quickFailures = 0;
            if (voskPossible) {
                startVosk(call);
                return;
            }
            if (usingVosk) {
                usingVosk = false;
                vosk.release();
            }
            setBeepMuted(true);
            listen();
            emit("start", session, null);
            call.resolve();
        });
    }

    private void listen() {
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(getContext());
            recognizer.setRecognitionListener(new Listener(session));
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, interimResults);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getContext().getPackageName());
        // Ask for long pauses before the recognizer gives up (not every
        // recognizer honours these, the restart loop covers the rest).
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000);
        turnStartedAt = SystemClock.elapsedRealtime();
        recognizer.startListening(intent);
    }

    // Delay before the next turn after a silent/failed one: grows while turns
    // keep failing within a second of starting, up to 3 s.
    private long retryDelay(long baseMs) {
        if (SystemClock.elapsedRealtime() - turnStartedAt < 1000) {
            quickFailures = Math.min(quickFailures + 1, 6);
        } else {
            quickFailures = 0;
        }
        return quickFailures == 0 ? baseMs : Math.min(3000, baseMs << quickFailures);
    }

    private void restart(int s, long delayMs, boolean recreate) {
        main.postDelayed(() -> {
            if (s != session || !listening || pausedInBackground) return;
            if (recreate) destroyRecognizer();
            try {
                listen();
            } catch (Exception e) {
                emit("error", s, "audio-capture");
                finish(s);
            }
        }, delayMs);
    }

    private void finish(int s) {
        if (s != session) return;
        listening = false;
        pausedInBackground = false;
        if (usingVosk) {
            // Keep the microphone open briefly: the web app often restarts
            // right away, and a resume is then instant and seamless.
            vosk.pause();
            main.removeCallbacks(releaseVosk);
            main.postDelayed(releaseVosk, VOSK_RELEASE_DELAY_MS);
        } else if (recognizer != null) {
            try {
                recognizer.cancel();
            } catch (Exception ignored) {}
        }
        setBeepMuted(false);
        emit("end", s, null);
    }

    private void destroyRecognizer() {
        if (recognizer == null) return;
        try {
            recognizer.cancel();
        } catch (Exception ignored) {}
        try {
            recognizer.destroy();
        } catch (Exception ignored) {}
        recognizer = null;
    }

    // Recording is not allowed in the background; pause and resume quietly so
    // the web app keeps its "listening" state.
    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        main.post(() -> {
            stopTakeInBackground();
            vosk.setMonitoring(false);
            if (usingVosk) vosk.release();
            if (!listening) return;
            pausedInBackground = true;
            destroyRecognizer();
            setBeepMuted(false);
        });
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        main.post(() -> {
            if (micTestWanted) vosk.setMonitoring(true);
            if (!listening || !pausedInBackground) return;
            pausedInBackground = false;
            if (usingVosk) {
                vosk.start(lang, voskGrammar);
                return;
            }
            setBeepMuted(true);
            restart(session, 0, false);
        });
    }

    @Override
    protected void handleOnDestroy() {
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.unregisterAudioDeviceCallback(micDeviceCallback);
        listening = false;
        destroyRecognizer();
        if (vosk != null) vosk.destroy();
        setBeepMuted(false);
        super.handleOnDestroy();
    }

    private void emit(String event, int s, String error) {
        JSObject data = new JSObject();
        data.put("session", s);
        if (error != null) data.put("error", error);
        notifyListeners(event, data);
    }

    private void emitResult(int s, Bundle bundle, boolean isFinal) {
        if (bundle == null) return;
        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches == null || matches.isEmpty()) return;
        emitText(s, matches.get(0), isFinal);
    }

    private void emitText(int s, String text, boolean isFinal) {
        if (text == null || text.trim().isEmpty()) return;
        JSObject data = new JSObject();
        data.put("session", s);
        data.put("text", text);
        data.put("isFinal", isFinal);
        notifyListeners("result", data);
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void setBeepMuted(boolean mute) {
        if (mute == streamsMuted) return;
        AudioManager audio = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return;
        for (int stream : BEEP_STREAMS) {
            try {
                audio.adjustStreamVolume(stream, mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception ignored) {
                // e.g. Do Not Disturb forbids changing the notification stream
            }
        }
        streamsMuted = mute;
        prefs().edit().putBoolean(PREF_MUTED, mute).apply();
    }

    private static String mapError(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
            case SpeechRecognizer.ERROR_SERVER:
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                return "network";
            case SpeechRecognizer.ERROR_AUDIO:
                return "audio-capture";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "not-allowed";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return "language-not-supported";
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "no-speech";
            default:
                return "aborted";
        }
    }

    private class Listener implements RecognitionListener {
        private final int s;

        Listener(int s) {
            this.s = s;
        }

        private boolean current() {
            return s == session && listening && !pausedInBackground;
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            if (!current()) return;
            quickFailures = 0;
            if (interimResults) emitResult(s, partialResults, false);
        }

        @Override
        public void onResults(Bundle results) {
            if (!current()) return;
            quickFailures = 0;
            emitResult(s, results, true);
            if (continuous) restart(s, 50, false);
            else finish(s);
        }

        @Override
        public void onError(int error) {
            Log.d(TAG, "onError " + error + " session=" + s + " current=" + current());
            if (!current()) return;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                case SpeechRecognizer.ERROR_CLIENT:
                    // Silence or a cancelled turn: in continuous mode just keep going.
                    if (continuous) restart(s, retryDelay(100), false);
                    else finish(s);
                    return;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS:
                    restart(s, retryDelay(400), true);
                    return;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_SERVER:
                case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                    // Usually temporary (bad reception): keep retrying with
                    // backoff instead of ending the session.
                    if (continuous) {
                        restart(s, retryDelay(400), true);
                        return;
                    }
                    emit("error", s, mapError(error));
                    finish(s);
                    return;
                default:
                    emit("error", s, mapError(error));
                    finish(s);
            }
        }

        @Override public void onReadyForSpeech(Bundle params) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}
    }
}
