package com.osfans.trime.keyboard;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.File;

/** Small, transparent press effects. Decoded sources and frames are shared, playback is per key. */
@SuppressWarnings("deprecation")
public final class GifMaskDrawable extends Drawable implements Animatable, Runnable {
    private static final LruCache<String,Movie> SOURCES = new LruCache<>(4);
    private static final int FRAME_MS = 50;
    private static final int MAX_FRAME_SIDE = 384;
    private static final int FRAME_CACHE_BYTES = 8 * 1024 * 1024;
    // 同一 GIF 的同一帧被多个按键同时播放时只解码一次；淘汰时不 recycle，
    // 因为 RenderThread 可能仍在引用上一帧。
    private static final LruCache<FrameKey,Bitmap> FRAMES = new LruCache<FrameKey,Bitmap>(FRAME_CACHE_BYTES) {
        @Override protected int sizeOf(FrameKey key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final Movie movie;
    private final int duration;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private boolean running;
    private long started;
    private int frameTime = -1;
    private Bitmap frame;

    private static final class FrameKey {
        final Movie movie;
        final int time;

        FrameKey(Movie movie, int time) {
            this.movie = movie;
            this.time = time;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FrameKey)) return false;
            FrameKey other = (FrameKey) o;
            return movie == other.movie && time == other.time;
        }

        @Override public int hashCode() {
            return 31 * System.identityHashCode(movie) + time;
        }
    }

    private GifMaskDrawable(Movie source) {
        movie = source;
        duration = Math.max(FRAME_MS, source.duration());
    }

    public static GifMaskDrawable load(File file) {
        if (file == null) return null;
        String key = file.getAbsolutePath() + ":" + file.lastModified() + ":" + file.length();
        Movie source = SOURCES.get(key);
        if (source == null) {
            source = Movie.decodeFile(file.getAbsolutePath());
            if (source == null || source.width() <= 0 || source.height() <= 0) return null;
            SOURCES.put(key, source);
        }
        return new GifMaskDrawable(source);
    }

    @Override public void start() {
        unscheduleSelf(this);
        started = SystemClock.uptimeMillis();
        frameTime = -1;
        frame = null;
        running = true;
        invalidateSelf();
    }

    @Override public void stop() {
        running = false;
        unscheduleSelf(this);
        frame = null;
        frameTime = -1;
    }

    @Override public boolean isRunning() { return running; }

    /** 完整播放一轮的总时长，毫秒。 */
    public int duration() { return duration; }

    /** 当前这一轮剩余的播放时间；未运行时返回 0。 */
    public long remainingMs() {
        if (!running) return 0;
        long elapsed = Math.max(0, SystemClock.uptimeMillis() - started);
        long phase = elapsed % duration;
        return phase == 0 ? duration : duration - phase;
    }

    private static Bitmap frameAt(Movie movie, int time) {
        FrameKey key = new FrameKey(movie, time);
        Bitmap cached = FRAMES.get(key);
        if (cached != null) return cached;
        // Decode on a software canvas, then upload a bitmap on hardware canvases.
        float scale = Math.min(1f, MAX_FRAME_SIDE / (float) Math.max(movie.width(), movie.height()));
        Bitmap next = Bitmap.createBitmap(Math.max(1, Math.round(movie.width()*scale)),
                Math.max(1, Math.round(movie.height()*scale)), Bitmap.Config.ARGB_8888);
        Canvas decoded = new Canvas(next);
        decoded.scale((float)next.getWidth()/movie.width(), (float)next.getHeight()/movie.height());
        synchronized (movie) { movie.setTime(time); movie.draw(decoded, 0, 0); }
        FRAMES.put(key, next);
        return next;
    }

    @Override public void draw(Canvas canvas) {
        if (!running || !isVisible() || getBounds().isEmpty()) return;
        int time = (int)((SystemClock.uptimeMillis() - started) % duration);
        time = time / FRAME_MS * FRAME_MS;
        if (frame == null || frameTime != time) {
            frameTime = time;
            frame = frameAt(movie, time);
        }
        canvas.drawBitmap(frame, null, getBounds(), paint);
        unscheduleSelf(this);
        if (getCallback() != null) scheduleSelf(this, SystemClock.uptimeMillis() + FRAME_MS);
    }

    @Override public void run() { if (running && isVisible()) invalidateSelf(); }
    @Override public boolean setVisible(boolean visible, boolean restart) {
        boolean changed = super.setVisible(visible, restart);
        if (!visible) stop();
        else if (restart && running) start();
        return changed;
    }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public int getIntrinsicWidth() { return movie.width(); }
    @Override public int getIntrinsicHeight() { return movie.height(); }
}
