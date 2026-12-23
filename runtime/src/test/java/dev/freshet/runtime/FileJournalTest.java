package dev.freshet.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    /** Three batches, each synced, as one node would write them. */
    private byte[] threeBatches(Path f) throws Exception {
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            for (int i = 1; i <= 6; i++) {
                j.append(rec(i));
                if (i % 2 == 0) {
                    j.sync();
                }
            }
        }
        return Files.readAllBytes(f);
    }

    private static List<byte[]> loadCopy(Path f, byte[] bytes) throws Exception {
        Files.write(f, bytes);
        try (FileJournal j = new FileJournal(f)) {
            return j.load();
        }
    }

    /** A crash can leave the file longer than what was written, with anything in the rest. */
    @Test
    void whateverFollowsTheLastRecordIsCutOff() throws Exception {
        byte[] good = threeBatches(dir.resolve("j"));
        java.util.Random random = new java.util.Random(1);
        for (int round = 0; round < 200; round++) {
            byte[] longer = Arrays.copyOf(good, good.length + 1 + random.nextInt(5000));
            if (round % 2 == 1) {
                byte[] junk = new byte[longer.length - good.length];
                random.nextBytes(junk);
                System.arraycopy(junk, 0, longer, good.length, junk.length);
            }
            Path f = dir.resolve("longer");
            assertEquals(6, loadCopy(f, longer).size());
            assertEquals(good.length, Files.size(f));
        }
    }

    /** Flips every single bit. Whatever was synced before a later record is either read back or missed out loud. */
    @Test
    void damageToSyncedRecordsIsNeverMistakenForACrash() throws Exception {
        byte[] good = threeBatches(dir.resolve("j"));
        int lastBatch = good.length - (16 + 5) - (16 + 6);
        for (int bit = 0; bit < good.length * 8; bit++) {
            byte[] bad = good.clone();
            bad[bit / 8] ^= (byte) (1 << bit % 8);
            Path f = dir.resolve("bad");
            if (bit / 8 < lastBatch) {
                assertThrows(FileJournal.DamagedException.class, () -> loadCopy(f, bad), "bit " + bit);
                assertArrayEquals(bad, Files.readAllBytes(f), "a damaged file must be left alone");
            } else {
                assertEquals(bit / 8 < good.length - (16 + 6) ? 4 : 5, loadCopy(f, bad).size(), "bit " + bit);
            }
        }
    }

    /** Before a sync the system writes in any order, so a later record can arrive while an earlier one does not. */
    @Test
    void aHoleInWhatWasNeverSyncedIsNoDamage() throws Exception {
        Path f = dir.resolve("j");
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            j.append(rec(1));
            j.sync();
            j.append(rec(2));
            j.append(rec(3));
        }
        byte[] bytes = Files.readAllBytes(f);
        Arrays.fill(bytes, 16 + 1, 16 + 1 + 16 + 2, (byte) 0);
        assertEquals(1, loadCopy(dir.resolve("hole"), bytes).size());
    }

    @Test
    void damageToARewrittenJournalIsNoticedEvenAtTheEnd() throws Exception {
        Path f = dir.resolve("j");
        try (FileJournal j = new FileJournal(f)) {
            j.load();
            j.rewrite(List.of(rec(5), rec(6)));
        }
        byte[] bytes = Files.readAllBytes(f);
        for (int i = 0; i < bytes.length; i++) {
            byte[] bad = bytes.clone();
            bad[i] ^= 4;
            assertThrows(FileJournal.DamagedException.class, () -> loadCopy(dir.resolve("bad"), bad), "byte " + i);
        }
        assertThrows(FileJournal.DamagedException.class, () -> loadCopy(dir.resolve("bad"), Arrays.copyOf(bytes, bytes.length - 1)));
    }

    @Test
    void onlyOneAtATime() throws Exception {
        Path f = dir.resolve("deep/er/j");
        try (FileJournal first = new FileJournal(f)) {
            first.load();
            assertThrows(IllegalStateException.class, () -> new FileJournal(f));
        }
        new FileJournal(f).close();
    }
}
