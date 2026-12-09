package com.liskovsoft.smartyoutubetv2.common.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

public class DiagnosticLogFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static String line(int i) {
        return String.format(Locale.US, "12-09 13:%02d:%02d.000  4242  4243 D NetPath : line %d",
                (i / 60) % 60, i % 60, i);
    }

    private File file() {
        return new File(tmp.getRoot(), "logs/newtube-log.txt");
    }

    private DiagnosticLogFile sink(long maxBytes) {
        return new DiagnosticLogFile(file(), maxBytes, 1_000_000, 2_000, s -> s);
    }

    private List<String> read() throws IOException {
        return Files.readAllLines(file().toPath(), StandardCharsets.UTF_8);
    }

    @Test
    public void flush_appendsBufferedLinesInOrder_andNothingBefore() throws IOException {
        DiagnosticLogFile sink = sink(1_000_000);
        sink.offer(line(1));
        sink.offer(line(2));
        assertFalse("nothing is written before the flush", file().exists());

        sink.flush();
        sink.offer(line(3));
        sink.flush();

        assertEquals(List.of(line(1), line(2), line(3)), read());
        assertEquals(0, sink.pendingLines());
    }

    @Test
    public void flush_withNothingBuffered_writesNothing() throws IOException {
        sink(1_000).flush();
        assertFalse(file().exists());
    }

    @Test
    public void overTheCap_oldestLinesMakeRoomForNewOnes() throws IOException {
        long cap = 2_000;
        DiagnosticLogFile sink = sink(cap);
        for (int i = 0; i < 200; i++) {
            sink.offer(line(i));
            if (i % 7 == 0) {
                sink.flush();
            }
        }
        sink.flush();

        assertTrue("size " + file().length(), file().length() <= cap);
        List<String> lines = read();
        assertEquals("the newest line survives", line(199), lines.get(lines.size() - 1));
        assertFalse("the oldest line is gone", lines.contains(line(0)));
        for (String kept : lines) {
            assertTrue("whole lines only: " + kept, kept.startsWith("12-09 13:"));
        }
        // What is kept is a contiguous run ending at the newest line.
        int first = Integer.parseInt(lines.get(0).substring(lines.get(0).lastIndexOf(' ') + 1));
        for (int k = 0; k < lines.size(); k++) {
            assertEquals(line(first + k), lines.get(k));
        }
    }

    @Test
    public void oneFlushBiggerThanTheCap_keepsTheNewestLines() throws IOException {
        long cap = 1_000;
        DiagnosticLogFile sink = sink(cap);
        for (int i = 0; i < 100; i++) {
            sink.offer(line(i));
        }
        sink.flush();

        assertTrue("size " + file().length(), file().length() <= cap);
        List<String> lines = read();
        assertEquals(line(99), lines.get(lines.size() - 1));
        assertTrue(lines.get(0).startsWith("12-09 13:"));
    }

    @Test
    public void reopened_skipsReplayedLinesAlreadyInTheFile() throws IOException {
        DiagnosticLogFile first = sink(1_000_000);
        for (int i = 0; i < 5; i++) {
            first.offer(line(i));
        }
        first.flush();

        // Next process: logcat replays its buffer (the last lines of the previous process) first.
        DiagnosticLogFile second = sink(1_000_000);
        second.offer("==== session header ====");
        for (int i = 2; i < 8; i++) {
            second.offer(line(i));
        }
        second.flush();

        assertEquals(List.of(line(0), line(1), line(2), line(3), line(4), "==== session header ====",
                line(5), line(6), line(7)), read());
    }

    @Test
    public void pendingBuffer_isBounded_droppingTheOldest() {
        DiagnosticLogFile sink = new DiagnosticLogFile(file(), 1_000_000, 300, 2_000, s -> s);
        for (int i = 0; i < 50; i++) {
            sink.offer(line(i));
        }
        assertTrue(sink.pendingLines() < 50);
        assertTrue(sink.pendingLines() > 0);
    }

    @Test
    public void lines_areTransformedAndTruncatedBeforeWriting() throws IOException {
        DiagnosticLogFile sink = new DiagnosticLogFile(file(), 1_000_000, 1_000_000, 40,
                s -> s.replace("secret", "[x]"));
        sink.offer("12-09 13:00:00.000 secret token");
        sink.offer("12-09 13:00:01.000 " + "a".repeat(100));
        sink.flush();

        List<String> lines = read();
        assertEquals("12-09 13:00:00.000 [x] token", lines.get(0));
        assertTrue(lines.get(1).length() <= 41);
    }

    @Test
    public void delete_dropsBufferAndFile() throws IOException {
        DiagnosticLogFile sink = sink(1_000_000);
        sink.offer(line(1));
        sink.flush();
        sink.offer(line(2));
        sink.delete();

        assertFalse(file().exists());
        assertEquals(0, sink.pendingLines());
    }

    @Test
    public void isAfter_handlesTheYearWrap() {
        assertTrue(DiagnosticLogFile.isAfter("12-09 13:00:01.000", "12-09 13:00:00.999"));
        assertFalse(DiagnosticLogFile.isAfter("12-09 13:00:00.000", "12-09 13:00:00.000"));
        assertFalse(DiagnosticLogFile.isAfter("12-08 13:00:00.000", "12-09 13:00:00.000"));
        assertTrue(DiagnosticLogFile.isAfter("01-01 00:00:00.001", "12-31 23:59:59.999"));
    }
}
