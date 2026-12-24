package com.osfans.trime.keyboard;

import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 按键 GIF 遮罩的全局播放名额。
 *
 * 每次按下申请一个名额，按开始时间排队；正在播放的数量超过上限，或最早的动画已经
 * 超过保留时长时，挤掉最靠前（最早开始）的那个，让最新的点击能用后续时间把动画播完整。
 * 被挤掉的播放器会收到 onEvicted()，由拥有者立即收尾。
 */
public final class GifMaskPool {
    public interface Player {
        void onEvicted();
    }

    public static final int DEFAULT_MAX_ACTIVE = 4;
    /** 上限保护：再大也会挤爆帧缓存，超过这个数量按这个数量算。 */
    public static final int MAX_ACTIVE_LIMIT = 16;

    private static final class Entry {
        final Player player;
        final long started;

        Entry(Player player, long started) {
            this.player = player;
            this.started = started;
        }
    }

    private static final ArrayDeque<Entry> ACTIVE = new ArrayDeque<>();

    private GifMaskPool() {}

    /**
     * @param maxActive 同时保留的动画数量上限（&lt;=0 使用默认值）
     * @param maxAgeMs  单个动画最长保留时间，毫秒；&lt;=0 表示不按时间淘汰
     */
    public static void acquire(Player player, int maxActive, int maxAgeMs) {
        if (player == null) return;
        if (maxActive <= 0) maxActive = DEFAULT_MAX_ACTIVE;
        List<Player> evicted = null;
        synchronized (ACTIVE) {
            for (Iterator<Entry> it = ACTIVE.iterator(); it.hasNext(); ) {
                if (it.next().player == player) {
                    it.remove();
                    break;
                }
            }
            long now = SystemClock.uptimeMillis();
            ACTIVE.addLast(new Entry(player, now));
            // 数量上限：多出来的从队首（最早开始）依次挤掉
            while (ACTIVE.size() > maxActive) {
                Entry oldest = ACTIVE.peekFirst();
                if (oldest == null || oldest.player == player) break;
                ACTIVE.pollFirst();
                if (evicted == null) evicted = new ArrayList<>(2);
                evicted.add(oldest.player);
            }
            // 时间上限：最早的动画存活超过阈值也挤掉，最新的当前动画不受影响
            if (maxAgeMs > 0) {
                while (ACTIVE.size() > 1) {
                    Entry oldest = ACTIVE.peekFirst();
                    if (oldest == null || oldest.player == player) break;
                    if (now - oldest.started <= maxAgeMs) break;
                    ACTIVE.pollFirst();
                    if (evicted == null) evicted = new ArrayList<>(2);
                    evicted.add(oldest.player);
                }
            }
        }
        // 回调放在锁外执行：被挤掉的一方会 stop() 并 release()，避免锁内重入
        if (evicted != null) {
            for (Player p : evicted) p.onEvicted();
        }
    }

    public static void release(Player player) {
        if (player == null) return;
        synchronized (ACTIVE) {
            for (Iterator<Entry> it = ACTIVE.iterator(); it.hasNext(); ) {
                if (it.next().player == player) {
                    it.remove();
                    break;
                }
            }
        }
    }
}
