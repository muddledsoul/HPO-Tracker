package io.github.muddledsoul.hpotracker;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Spoken cues and tones played by the phone itself, so they are heard with the screen off.
 * Speech uses whatever voice is installed on the phone; if there is none, say() reports false
 * and the page falls back to tones.
 */
final class Sound implements TextToSpeech.OnInitListener {

    private static final int RATE = 44100;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final AudioFocusRequest duck;
    private final List<String> waiting = new ArrayList<>();
    private TextToSpeech tts;
    private boolean ready;
    private boolean failed;

    Sound(Context c) {
        ctx = c.getApplicationContext();
        audio = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        AudioAttributes voice = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        duck = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(voice).build();
    }

    /** Start loading the voice so the first cue is not lost. */
    synchronized void warm() {
        if (tts != null || failed) return;
        try {
            tts = new TextToSpeech(ctx, this);
        } catch (Exception e) {
            failed = true;
        }
    }

    @Override
    public synchronized void onInit(int status) {
        if (status != TextToSpeech.SUCCESS || tts == null) {
            failed = true;
            waiting.clear();
            return;
        }
        try {
            int r = tts.setLanguage(Locale.US);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                r = tts.setLanguage(Locale.getDefault());
            }
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                failed = true;
                waiting.clear();
                return;
            }
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onDone(String id) {
                    release();
                }

                @Override
                public void onError(String id) {
                    release();
                }
            });
            ready = true;
            for (String t : waiting) speak(t);
            waiting.clear();
        } catch (Exception e) {
            failed = true;
            waiting.clear();
        }
    }

    /** Speak a short cue. False means this phone has no usable voice. */
    synchronized boolean say(String text) {
        if (text == null || text.isEmpty()) return true;
        warm();
        if (failed) return false;
        if (!ready) {
            if (waiting.size() < 3) waiting.add(text);
            return true;
        }
        return speak(text);
    }

    private boolean speak(String text) {
        try {
            audio.requestAudioFocus(duck); // lowers music while the cue plays
            return tts.speak(text, TextToSpeech.QUEUE_ADD, null, "hpo" + System.nanoTime()) == TextToSpeech.SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    private void release() {
        try {
            if (tts == null || !tts.isSpeaking()) audio.abandonAudioFocusRequest(duck);
        } catch (Exception ignored) {
        }
    }

    /** A short sine beep, the same shape the page plays on screen. */
    void tone(final double freq, final int ms, int delayMs, final double vol) {
        if (freq < 50 || freq > 8000 || ms < 10 || ms > 3000) return;
        main.postDelayed(() -> play(freq, ms, vol), Math.max(0, Math.min(delayMs, 5000)));
    }

    private void play(double freq, int ms, double vol) {
        try {
            int n = RATE * ms / 1000;
            short[] pcm = new short[n];
            double amp = Math.max(0.05, Math.min(vol, 1.0)) * 0.9 * Short.MAX_VALUE;
            int attack = RATE / 100; // 10 ms
            for (int i = 0; i < n; i++) {
                double env = i < attack ? (double) i / attack : Math.pow(1.0 - (double) (i - attack) / Math.max(1, n - attack), 2);
                pcm[i] = (short) (Math.sin(2 * Math.PI * freq * i / RATE) * amp * env);
            }
            final AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(n * 2)
                    .build();
            track.write(pcm, 0, n);
            track.play();
            main.postDelayed(() -> {
                try {
                    track.release();
                } catch (Exception ignored) {
                }
            }, ms + 300);
        } catch (Exception ignored) {
        }
    }

    synchronized void shutdown() {
        try {
            if (tts != null) tts.shutdown();
        } catch (Exception ignored) {
        }
        tts = null;
        ready = false;
    }
}
