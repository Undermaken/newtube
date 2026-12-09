package com.liskovsoft.smartyoutubetv2.common.misc;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * NEWTUBE(diagnostics): the "Save log to file" half of {@link DiagnosticLog}.
 *
 * <p>Lines are buffered in memory as the recorder reads them and written to the file in one
 * append per flush, every {@link #FLUSH_INTERVAL_MS} on the dedicated {@code diagnostic-log-file}
 * thread, so the logcat reader never touches the disk. The file never grows past its cap: a flush
 * that would cross it first drops the oldest whole lines, down to {@link #TRIM_TO_PERCENT} of the
 * cap, so trimming (a rewrite of the kept part) happens once per several MB of log, not per flush.
 *
 * <p>A new process's recorder starts by replaying what logcat still buffers, which includes the
 * previous process's last lines (a crash among them). Lines not newer than the file's last
 * timestamp are skipped until the first newer one, so the file gets each line once.
 *
 * <p>{@link #offer} may be called from any thread; {@link #flush} and {@link #delete} only on the
 * file thread (tests call them directly).
 */
final class DiagnosticLogFile {
    static final long MAX_BYTES = 15L * 1024 * 1024;
    static final long FLUSH_INTERVAL_MS = 30_000;
    /** Memory bound for 30 s of log; only a flush that keeps failing can fill it. */
    static final int MAX_PENDING_CHARS = 4_000_000;
    static final int TRIM_TO_PERCENT = 75;
    private static final int TAIL_PROBE_BYTES = 16 * 1024;

    private final File mFile;
    private final long mMaxBytes;
    private final int mMaxPendingChars;
    private final int mMaxLineChars;
    private final UnaryOperator<String> mTransform;

    private final ArrayDeque<String> mPending = new ArrayDeque<>();
    private int mPendingChars;
    /** Last timestamp already in the file: replayed lines up to it are skipped. Null once past it. */
    @Nullable private String mSkipThrough;
    private boolean mSkipChecked;

    @Nullable private ScheduledFuture<?> mFlushing;

    /**
     * One file thread for every sink, so a switch-off's delete always runs before a later
     * switch-on's first write.
     */
    private static ScheduledExecutorService sFileThread;

    private static synchronized ScheduledExecutorService fileThread() {
        if (sFileThread == null) {
            sFileThread = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "diagnostic-log-file");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
        }
        return sFileThread;
    }

    DiagnosticLogFile(File file, long maxBytes, int maxPendingChars, int maxLineChars,
                      UnaryOperator<String> transform) {
        mFile = file;
        mMaxBytes = maxBytes;
        mMaxPendingChars = maxPendingChars;
        mMaxLineChars = maxLineChars;
        mTransform = transform;
    }

    File getFile() {
        return mFile;
    }

    /** Starts the periodic flush on the file thread. */
    synchronized void startFlushing() {
        if (mFlushing != null) {
            return;
        }
        mFlushing = fileThread().scheduleWithFixedDelay(this::flushQuietly, FLUSH_INTERVAL_MS,
                FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** Flushes now on the file thread; the future completes once the file holds every offered line. */
    @Nullable
    synchronized Future<?> flushSoon() {
        return mFlushing != null ? fileThread().submit(this::flushQuietly) : null;
    }

    /** Stops flushing and, on the file thread, drops the buffer and deletes the file. */
    synchronized void stopAndDelete() {
        if (mFlushing == null) {
            return;
        }
        mFlushing.cancel(false);
        mFlushing = null;
        fileThread().execute(this::delete);
    }

    /** Buffers one log line. Any thread. */
    void offer(String line) {
        if (line == null) {
            return;
        }
        if (line.length() > mMaxLineChars) {
            line = line.substring(0, mMaxLineChars) + "…";
        }
        synchronized (mPending) {
            mPending.addLast(line);
            mPendingChars += line.length();
            while (mPendingChars > mMaxPendingChars && mPending.size() > 1) {
                mPendingChars -= mPending.removeFirst().length();
            }
        }
    }

    int pendingLines() {
        synchronized (mPending) {
            return mPending.size();
        }
    }

    private List<String> drain() {
        synchronized (mPending) {
            List<String> lines = new ArrayList<>(mPending);
            mPending.clear();
            mPendingChars = 0;
            return lines;
        }
    }

    private void flushQuietly() {
        try {
            flush();
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("DiagnosticLog", "log file flush failed: " + e);
        }
    }

    /** Appends everything buffered. File thread only. */
    void flush() throws IOException {
        List<String> lines = drain();
        if (!mSkipChecked) {
            mSkipChecked = true;
            mSkipThrough = lastTimestampIn(mFile);
        }
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            if (mSkipThrough != null) {
                String stamp = DiagnosticLog.timestampOf(line);
                if (stamp != null) {
                    if (!isAfter(stamp, mSkipThrough)) {
                        continue;
                    }
                    mSkipThrough = null;
                }
            }
            text.append(mTransform.apply(line)).append('\n');
        }
        if (text.length() == 0) {
            return;
        }
        append(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Drops the buffer and the file. File thread only. */
    void delete() {
        drain();
        //noinspection ResultOfMethodCallIgnored
        mFile.delete();
        mSkipChecked = false;
        mSkipThrough = null;
    }

    private void append(byte[] bytes) throws IOException {
        File dir = mFile.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("can't create " + dir);
        }
        long existing = mFile.length();
        if (existing + bytes.length <= mMaxBytes) {
            try (OutputStream out = new FileOutputStream(mFile, true)) {
                out.write(bytes);
            }
            return;
        }
        // Over the cap: keep the newest part of the old file and of the new text, whole lines only.
        long target = mMaxBytes * TRIM_TO_PERCENT / 100;
        int newStart = 0;
        if (bytes.length > target) {
            newStart = afterNewline(bytes, bytes.length - (int) target);
        }
        int newLength = bytes.length - newStart;
        long keepOld = Math.min(existing, Math.max(0, target - newLength));
        byte[] old = keepOld > 0 ? readTail(mFile, keepOld) : new byte[0];
        int oldStart = old.length < existing ? afterNewline(old, 0) : 0;

        File temp = new File(mFile.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(temp, false)) {
            out.write(old, oldStart, old.length - oldStart);
            out.write(bytes, newStart, newLength);
        }
        if (!temp.renameTo(mFile)) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
            throw new IOException("can't replace " + mFile);
        }
    }

    /** Index just past the first '\n' at or after {@code from} (the length if there is none). */
    private static int afterNewline(byte[] bytes, int from) {
        for (int i = Math.max(0, from); i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                return i + 1;
            }
        }
        return bytes.length;
    }

    private static byte[] readTail(File file, long count) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long length = in.length();
            int size = (int) Math.min(count, length);
            byte[] tail = new byte[size];
            in.seek(length - size);
            in.readFully(tail);
            return tail;
        }
    }

    @Nullable
    private static String lastTimestampIn(File file) {
        if (!file.isFile() || file.length() == 0) {
            return null;
        }
        try {
            String tail = new String(readTail(file, TAIL_PROBE_BYTES), StandardCharsets.UTF_8);
            String[] lines = tail.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String stamp = DiagnosticLog.timestampOf(lines[i]);
                if (stamp != null) {
                    return stamp;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    /**
     * Whether logcat timestamp {@code stamp} ({@code MM-DD HH:MM:SS.mmm}, no year) is later than
     * {@code last}. December to January counts as later: a log never spans most of a year.
     */
    static boolean isAfter(String stamp, String last) {
        if (stamp.startsWith("01-") && last.startsWith("12-")) {
            return true;
        }
        if (stamp.startsWith("12-") && last.startsWith("01-")) {
            return false;
        }
        return stamp.compareTo(last) > 0;
    }
}
