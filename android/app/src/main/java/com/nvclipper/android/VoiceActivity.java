package com.nvclipper.android;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;


import java.io.File;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.Locale;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One push-to-talk exchange: record, ask OpenAI, speak the reply, start the song. Tap to send early or to cancel. */
public class VoiceActivity extends Activity {
    private static final int AFTER_GUIDANCE_MS = 1500;
    private static final int LINGER_MS = 5000;
    /** Answers that are not followed by another screen */
    private static final Set<String> STAYS = Set.of("none", "web", "shop", "where", "look", "nav_info", "memory_get", "memory_set");
    private static final String TAG = "NvVoice";
    private static final String VOICE = "ja-jp-x-jab-local";
    private static final float SPEECH_RATE = 1.25f;
    private static final String MUSIC = "com.google.android.apps.youtube.music";

    private static final int AFTER_FOCUS_MS = 700;
    private static final int POLL_MS = 100;
    private static final int PAUSE_MS = 1200;
    private static final int NO_SPEECH_MS = 6000;
    private static final int MAX_CLIP_MS = 15000;
    /** Less is a click or a cough */
    private static final int MIN_VOICE_MS = 180;
    private static final int WAIT_FOR_VOICE_MS = 4000;
    /** The user at arm's length peaks around 1500; with 1200 most of their recordings counted as silence */
    private static final int MIN_VOICE_LEVEL = 400;

    private static final List<String> PLAYS = Arrays.asList("playlist", "song", "songs", PlayerButtons.SHUFFLE_ON);
    /** 「アプリ開かなくていいから」「画面はそのままで」「音だけ」「裏で」 */
    private static final Pattern ONLY_SOUND = Pattern.compile(
            "(開|ひら)か(ない|なく|ず)|(出|だ)さ(ない|なく|ず)|表示し(ない|なく)|画面は?(その|この)まま|(音|曲|音楽)だけ(流|なが|で|鳴)|(裏|バックグラウンド)で");

    static final String EXTRA_MODE = "mode";
    /** Ends by itself after a pause in the speech */
    static final String MODE_TAP = "tap";
    /** The same, opened by「OK ナビ」: a tone says that it is listening */
    static final String MODE_WAKE = "wake";
    /** Listens until released() */
    static final String MODE_HOLD = "hold";
    private static final int MAX_HOLD_MS = 60000;
    /** Our own tone reaches the microphone and must not count as speech */
    private static final int TONE_MS = 700;
    /** People let go while still finishing the last sound */
    private static final int AFTER_RELEASE_MS = 200;

    private static int openCount;
    private static boolean fingerDown;
    private static VoiceActivity current;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private VoiceView view;
    private MediaRecorder recorder;
    private SpeechEnd speechEnd;
    private File clip;
    private long startedMs;
    private long lastVoiceMs;
    private int quietest;
    private int voicedPolls;
    private TextToSpeech speech;
    private boolean speechReady;
    private String waitingToSpeak;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private boolean spoken;
    private boolean searched;
    private boolean lingering;
    private String playQuery;
    private volatile Guidance.Order order;
    private MusicAssistant.Reply command;
    private volatile String side = "";
    private String problem;

    static boolean isOpen() {
        return openCount > 0;
    }

    /** How the button and「OK ナビ」start this. Add flags and a display as needed. */
    static Intent intent(Context context, String mode) {
        fingerDown = mode.equals(MODE_HOLD);
        return new Intent(context, VoiceActivity.class).putExtra(EXTRA_MODE, mode);
    }

    /** The finger left the talk button. */
    static void released() {
        fingerDown = false;
        if (current != null) {
            current.handler.postDelayed(current::sendHeld, AFTER_RELEASE_MS);
        }
    }

    private boolean isHold() {
        return MODE_HOLD.equals(getIntent().getStringExtra(EXTRA_MODE));
    }

    private void sendHeld() {
        if (recorder == null || !isHold()) {
            return;
        }
        if (voicedPolls >= 2) {
            send();
        } else {
            finish();      // held without a word: changed their mind
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        openCount++;
        current = this;
        WakeListener.pause();
        SpeedLight.remember(this);
        EngineSound.setQuiet(this, true);
        AppVolume.setMuted(true);
        view = new VoiceView(this);
        view.setOnClickListener(v -> tapped());
        setContentView(view);
        if (MonitorGuardService.isClipperAlone()) {
            MainActivity.hideSystemBar(this);
        }

        PlaylistSync.refreshQuietly(this);

        // Pauses the music while we listen and talk.
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).build();
        audio.requestAudioFocus(focus);

        speech = new TextToSpeech(this, status -> handler.post(() -> prepareSpeech(status, attributes)));

        if (MusicAssistant.key(this, MusicAssistant.KEY_OPENAI).isEmpty()
                || MusicAssistant.key(this, MusicAssistant.KEY_YOUTUBE).isEmpty()) {
            sayAndClose("先に、スマホの画面でキーを入れてください");
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            listen();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            listen();
        } else {
            sayAndClose("マイクを使う許可が必要です");
        }
    }

    /** The others are heard again once the answer has been read out; onDestroy can come seconds later. */
    @Override
    public void finish() {
        AppVolume.setMuted(false);
        EngineSound.setQuiet(this, false);
        super.finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        stopRecording();
        speech.shutdown();
        audio.abandonAudioFocusRequest(focus);
        if (current == this) {
            current = null;
        }
        if (--openCount == 0) {
            WakeListener.resume();
            EngineSound.setQuiet(this, false);
            AppVolume.setMuted(false);
        }
        super.onDestroy();
    }

    // --- listening ---

    /** Test aid: a typed request left in the private cache folder (adb run-as) replaces one recording. */
    private boolean useTypedRequest() {
        File typed = new File(getCacheDir(), "request.txt");
        if (!typed.exists()) {
            return false;
        }
        worker.execute(() -> {
            try {
                String text = new String(Files.readAllBytes(typed.toPath()), StandardCharsets.UTF_8).trim();
                typed.delete();
                answer(text);
            } catch (Exception exc) {
                fail(exc);
            }
        });
        return true;
    }

    private void listen() {
        if (useTypedRequest()) {
            return;
        }
        clip = new File(getCacheDir(), "voice.m4a");
        recorder = new MediaRecorder();
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioChannels(1);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(clip.getPath());
            recorder.setPreferredDevice(Mic.device(this));
            recorder.prepare();
            recorder.start();
        } catch (IOException | RuntimeException exc) {
            Log.w(TAG, "recording failed", exc);
            recorder.release();
            recorder = null;
            sayAndClose("マイクを使えませんでした");
            return;
        }
        view.setState(VoiceView.State.LISTENING);
        MonitorGuardService.showListening(true);
        Chime.listening(this);
        startedMs = SystemClock.elapsedRealtime();
        quietest = Integer.MAX_VALUE;
        voicedPolls = 0;
        speechEnd = isHold() ? null : new SpeechEnd(this, startedMs + TONE_MS);
        recorder.getMaxAmplitude();      // the first call only starts the measurement
        handler.postDelayed(this::checkLevel, POLL_MS);
    }

    /**
     * Ends the clip after a pause in the voice. Where SpeechEnd hears none, loudness decides: "quiet" is relative to
     * the quietest moment so far.
     */
    private void checkLevel() {
        if (recorder == null) {
            return;
        }
        int level = recorder.getMaxAmplitude();
        long now = SystemClock.elapsedRealtime();
        quietest = Math.min(quietest, Math.max(level, 1));
        view.setLoudness(level, quietest);
        boolean ownTone = now - startedMs < TONE_MS;
        if (!ownTone && level > Math.max(MIN_VOICE_LEVEL, quietest * 3)) {
            voicedPolls++;
            lastVoiceMs = now;
        }
        if (isHold()) {
            if (!fingerDown && now - startedMs > AFTER_RELEASE_MS * 2) {
                sendHeld();      // let go before the recording had started
            } else if (now - startedMs > MAX_HOLD_MS) {
                send();
            } else {
                handler.postDelayed(this::checkLevel, POLL_MS);
            }
            return;
        }
        boolean voice = speechEnd != null && speechEnd.isWorking() && speechEnd.voicedMs() >= MIN_VOICE_MS;
        boolean working = speechEnd != null && speechEnd.isWorking();
        boolean loud = (working ? speechEnd.loudTimes() : voicedPolls) >= 3;
        long lastLoudMs = working ? speechEnd.lastLoudMs() : lastVoiceMs;
        boolean waitForVoice = working && now - startedMs < WAIT_FOR_VOICE_MS;
        boolean paused = voice ? now - speechEnd.lastVoiceMs() > PAUSE_MS
                : loud && !waitForVoice && now - lastLoudMs > PAUSE_MS;
        if (paused || now - startedMs > MAX_CLIP_MS) {
            send();
        } else if (!voice && !loud && now - startedMs > NO_SPEECH_MS) {
            stopRecording();
            sayAndClose("聞き取れませんでした");
        } else {
            handler.postDelayed(this::checkLevel, POLL_MS);
        }
    }

    private boolean stopRecording() {
        MonitorGuardService.showListening(false);
        if (speechEnd != null) {
            speechEnd.stop();
            speechEnd = null;
        }
        if (recorder == null) {
            return false;
        }
        boolean usable = true;
        try {
            recorder.stop();
        } catch (RuntimeException exc) {
            usable = false;      // stopped before anything was recorded
        }
        recorder.release();
        recorder = null;
        return usable;
    }

    private void tapped() {
        if (recorder != null && SystemClock.elapsedRealtime() - startedMs > 700) {
            send();
        } else {
            finish();
        }
    }

    private void send() {
        if (!stopRecording()) {
            finish();
            return;
        }
        view.setState(VoiceView.State.THINKING);
        worker.execute(() -> {
            try {
                answer(MusicAssistant.transcribe(this, clip));
            } catch (Exception exc) {
                fail(exc);
            } finally {
                clip.delete();
            }
        });
    }

    // --- thinking (worker thread) ---

    private void answer(String heard) throws IOException {
        if (heard.isEmpty()) {
            handler.post(() -> sayAndClose("聞き取れませんでした"));
            return;
        }
        handler.post(() -> {
            view.setState(VoiceView.State.THINKING);
            view.showHeard(heard);
        });
        MusicAssistant.Reply reply = MusicAssistant.ask(this, heard);
        // The assistant overlooks this now and then
        side = PLAYS.contains(reply.kind) && ONLY_SOUND.matcher(heard).find() ? MonitorGuardService.HIDDEN : reply.side;
        Log.i(TAG, "side " + side);
        Log.i(TAG, reply.kind + " " + reply.songs.size() + " x" + reply.count + " stops " + reply.stops.size() + " avoid " + reply.avoid);
        if (reply.kind.equals("layout")) {
            MonitorLayout wanted = MonitorLayout.parse(this, reply.target, reply.count);
            String refusal = wanted == null ? "その並べ方はできません"
                    : !MonitorGuardService.canArrange() && wanted.onPhone.isEmpty() ? "モニターがつながっていません" : null;
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        if (reply.kind.equals("app_close") || reply.kind.equals("app_restart")) {
            String name = MonitorLayout.appIn(this, reply.target);
            String refusal = name == null ? "そのアプリは設定で追加されていません"
                    : name.equals(getPackageName()) ? null : MonitorGuardService.whyNotPress(this);
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        boolean mixes = reply.kind.equals(PlayerButtons.SHUFFLE_ON) && !reply.target.isEmpty();      // a playlist that has to start first
        if (PlayerButtons.knows(reply.kind) && !mixes) {      // before the reply, which may have to say that it failed
            String refusal = PlayerButtons.set(this, reply.kind);
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        if (reply.kind.startsWith("bluetooth_")) {
            boolean on = reply.kind.equals("bluetooth_on");
            boolean connect = reply.kind.equals("bluetooth_connect");
            String refusal = connect && !PhoneSettings.speakers(this).contains(reply.target) ? "そのスピーカーは、このスマホとペア設定されていません"
                    : !connect && PhoneSettings.isBluetoothOn(this) == on ? "ブルートゥースはもう" + (on ? "オンです" : "オフです")
                    : checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                    ? "ブルートゥースの許可がありません" : MonitorGuardService.whyNotPress(this);
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        if (reply.kind.startsWith("nav_") || reply.kind.equals("map_show")) {
            String refusal = prepareMaps(reply);
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        if (reply.kind.equals("engine_set") && EngineSound.named(this, reply.target) == null) {
            handler.post(() -> sayAndClose("そのエンジンは見つかりませんでした"));
            return;
        }
        if (reply.kind.equals("speed_set") || reply.kind.equals("speed_off")) {
            handler.post(() -> {
                if (reply.kind.equals("speed_set")) {
                    sayAndClose(SpeedLight.keep(this, reply.target.equals("今") ? 0 : reply.count));
                } else {
                    SpeedLight.end();
                    sayAndClose("速度の光を消しました");
                }
            });
            return;
        }
        if (reply.kind.equals("output")) {
            CompletableFuture<String> moved = new CompletableFuture<>();
            handler.post(() -> moved.complete(Output.choose(this, reply.target)));      // before the reply is heard
            String refusal = moved.join();
            if (refusal != null) {
                handler.post(() -> sayAndClose(refusal));
                return;
            }
        }
        if (reply.kind.startsWith("volume_") && !reply.target.isEmpty()
                && MusicAssistant.volumeKey(this, reply.target) == null) {
            handler.post(() -> sayAndClose("そのアプリの音量は変えられません"));      // not the volume of everything
            return;
        }
        if (reply.kind.startsWith("volume_")) {
            changeVolume(reply);      // before the reply, so that it is heard at the new level
        }
        handler.post(() -> say(reply.say));
        String found = null;
        String trouble = null;
        if (reply.kind.equals("playlist") || mixes) {
            String id = MusicAssistant.playlists(this).get(reply.target);
            found = id == null ? null : "list=" + Uri.encode(id);
            trouble = id == null ? "そのプレイリストは登録されていません" : null;
        } else if (reply.kind.equals("song")) {
            try {
                String id = MusicAssistant.findSong(this, reply.target, heard);
                Log.i(TAG, "search [" + reply.target + "] -> " + id);
                found = id == null ? null : "v=" + Uri.encode(id);
                trouble = id == null ? "曲が見つかりませんでした" : null;
            } catch (IOException exc) {
                Log.w(TAG, "song search failed", exc);
                trouble = "曲の検索に失敗しました";
            }
        } else if (reply.kind.equals("songs")) {
            List<String> ids = new ArrayList<>();
            for (YouTubeLibrary.Song song : reply.songs) {
                ids.add(song.id);
            }
            try {
                found = ids.isEmpty() ? null : YouTubeLibrary.queue(ids);
                trouble = ids.isEmpty() ? "曲が見つかりませんでした" : null;
            } catch (IOException exc) {
                Log.w(TAG, "queue failed", exc);
                trouble = "曲をまとめて流せませんでした";
            }
        }
        String query = found;
        String failure = trouble;
        handler.post(() -> {
            searched = true;
            playQuery = query;
            command = reply;
            problem = failure;
            if (STAYS.contains(reply.kind)) {
                WakeListener.listenOverSpeech();
            }
            finishWhenDone();
        });
    }

    /** Returns what to say when it can't be done. */
    private String prepareMaps(MusicAssistant.Reply reply) {
        if (reply.kind.equals("nav_end")) {
            return NavListener.isGuiding() ? null : "今は案内していません";
        }
        if (reply.kind.equals("nav_info")) {
            return null;
        }
        if (reply.target.isEmpty()) {
            return "場所が分かりませんでした";
        }
        if (reply.kind.equals("nav_start")) {
            order = Guidance.to(this, reply.target, reply.stops, reply.avoid);
        } else if (reply.kind.equals("nav_stop")) {
            order = NavListener.isGuiding() ? Guidance.withStop(this, reply.target)
                    : Guidance.to(this, reply.target, reply.stops, reply.avoid);
            return order == null ? "今の行き先が分からないので、行き先から言ってください" : null;
        }
        return null;
    }

    private void openMaps(Intent intent) {
        int display = getWindowManager().getDefaultDisplay().getDisplayId();
        MonitorGuardService.prepareSide(NavListener.MAPS, side);
        try {
            startActivity(intent, MonitorGuardService.optionsFor(NavListener.MAPS, display));
            MonitorGuardService.afterSong();
        } catch (ActivityNotFoundException exc) {
            Log.w(TAG, "no Maps", exc);
        }
    }

    private void changeVolume(MusicAssistant.Reply reply) {
        String key = MusicAssistant.volumeKey(this, reply.target);
        if (key != null) {
            int before = AppVolume.get(this, key);
            AppVolume.set(this, key, reply.kind.equals("volume_change") ? before + reply.count : reply.count);
            Log.i(TAG, "volume of " + key + " " + before + " -> " + AppVolume.get(this, key));
            return;
        }
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int steps = Math.round(reply.count * max / 100f);
        if (reply.kind.equals("volume_change")) {
            if (steps == 0) {
                steps = Integer.signum(reply.count);
            }
            steps += now;
        }
        int wanted = Math.max(0, Math.min(max, steps));
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, wanted, AudioManager.FLAG_SHOW_UI);
        Log.i(TAG, "volume " + now + " -> " + wanted + " of " + max);
    }

    private void fail(Exception exc) {
        Log.w(TAG, "request failed", exc);
        String message = "うまくいきませんでした";
        if (exc instanceof MusicAssistant.Trouble) {
            message = ((MusicAssistant.Trouble) exc).spoken;
        } else if (exc instanceof UnknownHostException || exc instanceof SocketException
                || exc instanceof SocketTimeoutException) {
            message = "ネットにつながりません";
        }
        String spokenMessage = message;
        handler.post(() -> sayAndClose(spokenMessage));
    }

    // --- talking ---

    private void prepareSpeech(int status, AudioAttributes attributes) {
        speechReady = true;
        if (status == TextToSpeech.SUCCESS) {
            speech.setLanguage(Locale.JAPAN);
            if (speech.getVoices() != null) {
                for (Voice voice : speech.getVoices()) {
                    if (voice.getName().equals(VOICE)) {
                        speech.setVoice(voice);
                    }
                }
            }
            speech.setSpeechRate(SPEECH_RATE);
            speech.setAudioAttributes(attributes);
            speech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onRangeStart(String id, int start, int end, int frame) {
                    handler.post(() -> view.follow(start));
                }

                @Override
                public void onDone(String id) {
                    handler.post(VoiceActivity.this::speechEnded);
                }

                @Override
                public void onError(String id) {
                    handler.post(VoiceActivity.this::speechEnded);
                }
            });
        }
        if (waitingToSpeak != null) {
            String text = waitingToSpeak;
            waitingToSpeak = null;
            say(text);
        }
    }

    private void sayAndClose(String text) {
        searched = true;
        playQuery = null;
        problem = null;
        say(text);
    }

    private void say(String text) {
        view.setState(VoiceView.State.TALKING);
        view.showAnswer(text);
        spoken = false;
        if (!speechReady) {
            waitingToSpeak = text;
        } else if (speech.speak(text, TextToSpeech.QUEUE_FLUSH, voiceLevel(), "reply") != TextToSpeech.SUCCESS) {
            handler.postDelayed(this::speechEnded, 3000);      // no voice: leave time to read
        }
    }

    private Bundle voiceLevel() {
        Bundle params = new Bundle();
        float level = AppVolume.get(this, AppVolume.VOICE) / 100f;
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, level * level);
        return params;
    }

    private void speechEnded() {
        spoken = true;
        finishWhenDone();
    }

    private void finishWhenDone() {
        if (!spoken || !searched || isFinishing()) {
            return;
        }
        if (problem != null) {
            sayAndClose(problem);
            return;
        }
        if (playQuery != null) {
            play(playQuery);
            if (command != null && command.kind.equals(PlayerButtons.SHUFFLE_ON)) {
                PlayerButtons.shuffleSoon(getApplicationContext());
            }
        } else if (command != null) {
            if (order != null && NavListener.end()) {
                // Maps would ask whether to end the running guidance
                command = null;
                searched = false;
                handler.postDelayed(() -> {
                    openMaps(order.send(this));
                    finish();
                }, AFTER_GUIDANCE_MS);
                return;
            }
            control(command);
            if (STAYS.contains(command.kind)) {
                linger();
                return;
            }
        }
        finish();
    }

    /** Question and answer stay readable for a moment, while the other apps are already heard again. */
    private void linger() {
        lingering = true;
        view.setState(VoiceView.State.DONE);
        AppVolume.setMuted(false);
        EngineSound.setQuiet(this, false);
        audio.abandonAudioFocusRequest(focus);
        handler.postDelayed(this::finish, LINGER_MS);
    }

    /** The talk button was pressed or「OK ナビ」said again while an answer was read out or still shown. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (lingering || command != null && STAYS.contains(command.kind)) {      // also cuts a long answer short
            setIntent(intent);
            recreate();
        }
    }

    /** Skips wait until our audio focus is gone; before that the player is still paused by us. */
    private void control(MusicAssistant.Reply reply) {
        switch (reply.kind) {
            case "layout":
                MonitorLayout wanted = MonitorLayout.parse(this, reply.target, reply.count);
                if (MonitorGuardService.canArrange()) {
                    MonitorGuardService.arrange(wanted);
                } else if (wanted != null && !wanted.onPhone.isEmpty()) {
                    MonitorGuardService.openOnPhone(this, wanted.onPhone.get(0));
                }
                break;
            case "bluetooth_on":
            case "bluetooth_off":
                MonitorGuardService.switchBluetooth(reply.kind.equals("bluetooth_on"));
                break;
            case "bluetooth_connect":
                MonitorGuardService.connectBluetooth(reply.target);
                break;
            case "app_close":
                MonitorGuardService.stopApp(getApplicationContext(), MonitorLayout.appIn(this, reply.target));
                break;
            case "app_restart":
                MonitorGuardService.restartApp(getApplicationContext(), MonitorLayout.appIn(this, reply.target),
                        MonitorLayout.namesPhone(reply.target));
                break;
            case "nav_start":
            case "nav_stop":
                openMaps(order.send(this));
                break;
            case "nav_end":
                NavListener.end();
                break;
            case "map_show":
                openMaps(Guidance.show(reply.target));
                break;
            case "engine_set":
                MainActivity.chooseEngine(this, EngineSound.named(this, reply.target));
                break;
            case "engine_on":
                if (!EngineSound.isOn()) {
                    MainActivity.chooseEngine(this, EngineSound.shown(this));
                }
                break;
            case "engine_off":
                MainActivity.chooseEngine(this, null);
                break;
            case "theme":
                MainActivity.setDark(this, !reply.target.contains("ライト"));
                break;
            case "drives":
                startActivity(new Intent(this, DriveLogActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                break;
            case "next":
                MediaKeys.send(this, KeyEvent.KEYCODE_MEDIA_NEXT, reply.count, AFTER_FOCUS_MS);
                break;
            case "previous":
                // The first press only returns to the start of the current song.
                MediaKeys.send(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS, reply.count + 1, AFTER_FOCUS_MS);
                break;
            case "restart":
                MediaKeys.send(this, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 1, AFTER_FOCUS_MS);
                break;
            case "pause":
                MediaKeys.send(this, KeyEvent.KEYCODE_MEDIA_PAUSE, 1, AFTER_FOCUS_MS);
                break;
            case "resume":
                MediaKeys.send(this, KeyEvent.KEYCODE_MEDIA_PLAY, 1, AFTER_FOCUS_MS);
                break;
            default:
                break;
        }
    }

    private void play(String query) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/watch?" + query))
                .setPackage(MUSIC)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Display display = getWindowManager().getDefaultDisplay();
        MonitorGuardService.prepareSide(MUSIC, side);
        startActivity(intent, MonitorGuardService.optionsFor(MUSIC, display.getDisplayId()));
        MonitorGuardService.afterSong();
    }
}
