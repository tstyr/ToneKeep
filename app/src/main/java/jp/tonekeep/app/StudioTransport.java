package jp.tonekeep.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;

final class StudioTransport implements AutoCloseable {
    private static final long CROSSFADE_MS = 35;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final Runnable change;
    private final java.util.function.IntConsumer ended;
    private final java.util.function.Consumer<Exception> error;
    private StudioTasks.Clip clip;
    private MediaPlayer current, incoming;
    private boolean processed = true, match = true, wanted;
    private int position, ticket;

    StudioTransport(Context context, Runnable change, java.util.function.IntConsumer ended,
                    java.util.function.Consumer<Exception> error) {
        this.change = change;
        this.ended = ended;
        this.error = error;
        audio = context.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(event -> { if (event < 0) pause(); }, handler).build();
    }

    void clip(StudioTasks.Clip clip, int position, boolean play) {
        this.clip = clip;
        this.position = position;
        wanted = play;
        if (play) transition();
        else releasePlayers();
    }

    void select(boolean processed) {
        if (this.processed == processed) return;
        position = position();
        this.processed = processed;
        if (wanted) transition();
        else releasePlayers();
    }

    void match(boolean match) {
        this.match = match;
        if (current != null && incoming == null) current.setVolume(volume(processed), volume(processed));
    }

    void play(int start) {
        if (clip == null) return;
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            error.accept(new IllegalStateException("音声再生に必要なオーディオフォーカスを取得できません。"));
            return;
        }
        position = start;
        wanted = true;
        transition();
        change.run();
    }

    void pause() {
        position = position();
        wanted = false;
        releasePlayers();
        audio.abandonAudioFocusRequest(focus);
        change.run();
    }

    int position() {
        if (current == null) return position;
        return Math.min(currentEnd, currentStart + (int) Math.round(current.getCurrentPosition() * currentSpeed));
    }
    boolean playing() { return wanted; }
    private int currentStart, currentEnd;
    private double currentSpeed = 1;
    private float currentVolume = 1;

    private void transition() {
        if (clip == null) return;
        int token = ++ticket;
        release(incoming);
        incoming = null;
        MediaPlayer next = new MediaPlayer();
        incoming = next;
        StudioTasks.Clip target = clip;
        boolean wet = processed;
        File file = wet ? target.processed() : target.original();
        try {
            next.setAudioAttributes(attributes);
            next.setDataSource(file.getAbsolutePath());
            next.setVolume(0, 0);
            next.setOnPreparedListener(player -> {
                if (ticket != token || incoming != player) return;
                int timeline = current == null ? position : position();
                if (timeline < target.start() || timeline >= target.end()) timeline = position;
                double offset = (timeline - target.start()) / (wet ? target.speed() : 1);
                long ms = Math.max(0, Math.min(player.getDuration() - 1, Math.round(offset)));
                player.setOnSeekCompleteListener(ignored -> begin(player, target, wet, token));
                if (ms > 0) player.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
                else begin(player, target, wet, token);
            });
            next.setOnCompletionListener(player -> {
                if (player != current || incoming != null) return;
                position = currentEnd;
                wanted = false;
                releasePlayers();
                audio.abandonAudioFocusRequest(focus);
                ended.accept(position);
            });
            next.setOnErrorListener((player, what, extra) -> {
                if (player == current || player == incoming) fail(new java.io.IOException("プレビューを再生できません。"));
                return true;
            });
            next.prepareAsync();
        } catch (Exception failure) { fail(failure); }
    }

    private void begin(MediaPlayer next, StudioTasks.Clip target, boolean wet, int token) {
        if (ticket != token || incoming != next || !wanted) return;
        MediaPlayer old = current;
        float oldVolume = currentVolume;
        incoming = null;
        current = next;
        currentStart = target.start();
        currentEnd = target.end();
        currentSpeed = wet ? target.speed() : 1;
        currentVolume = volume(wet);
        next.start();
        long started = SystemClock.uptimeMillis();
        fade(next, old, oldVolume, token, started);
        change.run();
    }

    private void fade(MediaPlayer next, MediaPlayer old, float oldVolume, int token, long started) {
        if (ticket != token || next != current) { release(old); return; }
        float x = Math.min(1, (SystemClock.uptimeMillis() - started) / (float) CROSSFADE_MS);
        float level = x * currentVolume;
        next.setVolume(level, level);
        if (old != null) old.setVolume((1 - x) * oldVolume, (1 - x) * oldVolume);
        if (x < 1) handler.postDelayed(() -> fade(next, old, oldVolume, token, started), 7);
        else release(old);
    }

    private float volume(boolean wet) {
        if (!match || !Double.isFinite(clip.originalLufs()) || !Double.isFinite(clip.processedLufs())) return 1;
        double delta = Math.min(0, wet ? clip.originalLufs() - clip.processedLufs() : clip.processedLufs() - clip.originalLufs());
        return (float) Math.pow(10, delta / 20);
    }

    private void fail(Exception failure) { pause(); error.accept(failure); }
    private static void release(MediaPlayer player) { if (player != null) player.release(); }
    private void releasePlayers() {
        ticket++;
        release(incoming);
        release(current);
        incoming = current = null;
    }
    @Override public void close() { pause(); }
}
