package dev.freshet.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileJournalTest {
    @TempDir
    Path dir;

    private static byte[] rec(int i) {
        byte[] b = new byte[i % 7];
        Arrays.fill(b, (byte) i);
        return b;
    }

    @Test
    void survivesReopen() throws Exception {
        Path f = dir.resolve("j");
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            for (int i = 0; i < 20; i++) {
                j.append(rec(i));
            }
            j.sync();
        }
        try (FileJournal j = new FileJournal(f)) {
            List<byte[]> got = j.load();
            assertEquals(20, got.size());
            assertArrayEquals(rec(13), got.get(13));
        }
    }

    /** Cuts the file at every possible byte: what loads must always be a prefix, and appending must still work. */
    @Test
    void anyTornTailLoadsAsAPrefix() throws Exception {
        Path whole = dir.resolve("whole");
        try (FileJournal j = new FileJournal(whole)) {
            j.load();
            for (int i = 1; i <= 5; i++) {
                j.append(rec(i));
            }
            j.sync();
        }
        byte[] bytes = Files.readAllBytes(whole);
        for (int cut = 0; cut <= bytes.length; cut++) {
            Path f = dir.resolve("cut" + cut);
            Files.write(f, Arrays.copyOf(bytes, cut));
            int kept;
            try (FileJournal j = new FileJournal(f)) {
                List<byte[]> got = j.load();
                kept = got.size();
                for (int i = 0; i < kept; i++) {
                    assertArrayEquals(rec(i + 1), got.get(i));
                }
                j.append(rec(6));
                j.sync();
            }
            try (FileJournal j = new FileJournal(f)) {
                List<byte[]> got = j.load();
                assertEquals(kept + 1, got.size(), "cut at " + cut);
                assertArrayEquals(rec(6), got.get(kept));
            }
        }
    }

    @Test
    void corruptionStopsTheLoadBeforeTheBadRecord() throws Exception {
        Path f = dir.resolve("j");
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            j.append(rec(5));
            j.append(rec(6));
            j.sync();
        }
        byte[] bytes = Files.readAllBytes(f);
        bytes[bytes.length - 1] ^= 1;
        Files.write(f, bytes);
        try (FileJournal j = new FileJournal(f)) {
            assertEquals(1, j.load().size());
        }
    }

    @Test
    void rewriteReplacesEverythingAndKeepsAppending() throws Exception {
        Path f = dir.resolve("j");
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            j.append(rec(1));
            j.sync();
            j.rewrite(List.of(rec(2), rec(3)));
            j.append(rec(4));
            j.sync();
        }
        try (FileJournal j = new FileJournal(f)) {
            List<byte[]> got = j.load();
            assertEquals(3, got.size());
            assertArrayEquals(rec(2), got.get(0));
            assertArrayEquals(rec(4), got.get(2));
        }
    }
}
