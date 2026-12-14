package com.newtube.mobile.player;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.common.misc.NetPath;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NEWTUBE(diag-stuck-loading): rate-limited NetPath counters for events that may run in a hot loop.
 *
 * <p>Why: on 2026-12-12 a video (1080p60, Xiaomi garnet) stayed in loading forever while the
 * playback thread re-ran track selection every ~3.7 ms; the only trace was ~1000/s media3
 * {@code MediaCodecInfo NoSupport} lines, whose volume made logd drop the open itself. Each probe
 * key logs its first {@link #VERBOSE_PER_WINDOW} hits of every second verbatim (with a short stack
 * when asked), then mutes and reports {@code loop-probe key= rate=N/Ms} once the window closes - so a
 * normal open costs a few lines and a hot loop costs ~5 lines per second instead of thousands.</p>
 *
 * <p>Thread-safe; called from the main and playback threads.</p>
 */
final class LoopProbe {
    static final long WINDOW_MS = 1_000;
    static final int VERBOSE_PER_WINDOW = 4;
    private static final int STACK_FRAMES = 12;

    private static final Map<String, Counter> sCounters = new ConcurrentHashMap<>();

    private LoopProbe() {
    }

    static void hit(String key, @Nullable String detail) {
        hit(key, detail, false);
    }

    static void hit(String key, @Nullable String detail, boolean withStack) {
        Counter counter = sCounters.get(key);
        if (counter == null) {
            sCounters.putIfAbsent(key, new Counter());
            counter = sCounters.get(key);
        }
        long now = SystemClock.elapsedRealtime();
        String summary = null;
        String line = null;
        synchronized (counter) {
            if (now - counter.windowStartMs >= WINDOW_MS) {
                summary = closeWindow(key, counter, now);
            }
            counter.count++;
            counter.total++;
            counter.lastDetail = detail;
            if (counter.count <= VERBOSE_PER_WINDOW) {
                line = "loop-probe " + key + " #" + counter.total + " " + thread()
                        + (detail != null ? " " + detail : "")
                        + (withStack ? " stack=" + stack() : "");
            } else if (withStack && counter.mutedStack == null) {
                counter.mutedStack = stack(); // what the loop looks like, for the summary
            }
        }
        if (summary != null) {
            NetPath.log(summary);
        }
        if (line != null) {
            NetPath.log(line);
        }
    }

    /** Reports every key still holding muted hits (a loop that stopped, or one still running). */
    static void flush() {
        long now = SystemClock.elapsedRealtime();
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, Counter> entry : sCounters.entrySet()) {
            Counter counter = entry.getValue();
            synchronized (counter) {
                if (counter.count > VERBOSE_PER_WINDOW) {
                    lines.add(closeWindow(entry.getKey(), counter, now));
                }
            }
        }
        for (String line : lines) {
            NetPath.log(line);
        }
    }

    /** Caller holds the counter's lock. Returns null when the window had nothing muted. */
    @Nullable
    private static String closeWindow(String key, Counter counter, long now) {
        String summary = null;
        if (counter.count > VERBOSE_PER_WINDOW) {
            summary = "loop-probe " + key + " rate=" + counter.count + "/"
                    + (now - counter.windowStartMs) + "ms total=" + counter.total
                    + (counter.lastDetail != null ? " last=" + counter.lastDetail : "")
                    + (counter.mutedStack != null ? " stack=" + counter.mutedStack : "");
        }
        counter.windowStartMs = now;
        counter.count = 0;
        counter.mutedStack = null;
        return summary;
    }

    private static String thread() {
        return "thread=" + Thread.currentThread().getName();
    }

    /** {@code Class.method:line} of the app's and media3's own frames, innermost first. */
    static String stack() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        StringBuilder out = new StringBuilder();
        int kept = 0;
        for (StackTraceElement frame : frames) {
            String cls = frame.getClassName();
            if (cls.equals(LoopProbe.class.getName()) || cls.startsWith("java.")
                    || cls.startsWith("dalvik.") || cls.startsWith("com.android.")) {
                continue;
            }
            if (!cls.startsWith("androidx.media3.") && !cls.startsWith("com.newtube.")
                    && !cls.startsWith("com.liskovsoft.") && !cls.startsWith("android.os.")) {
                continue;
            }
            if (kept > 0) {
                out.append('<');
            }
            String simple = cls.substring(cls.lastIndexOf('.') + 1);
            out.append(simple).append('.').append(frame.getMethodName())
                    .append(':').append(frame.getLineNumber());
            if (++kept >= STACK_FRAMES) {
                break;
            }
        }
        return out.toString();
    }

    private static final class Counter {
        long windowStartMs;
        int count;
        long total;
        @Nullable String lastDetail;
        @Nullable String mutedStack;
    }
}
