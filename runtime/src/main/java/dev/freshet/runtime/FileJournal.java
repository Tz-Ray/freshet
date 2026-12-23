package dev.freshet.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * A journal in one file. Each record is {@code [length][crc32c][synced][bytes]}, where {@code synced} says how much of the
 * file was known to be on disk when the record was written.
 *
 * <p>A record that fails its checksum has one of two causes, and they call for opposite reactions. If a crash cut off a
 * write that was never synced, nobody was told that it is durable, and the journal ends there. If the disk damaged a
 * record that had been synced, dropping it would make the node forget a vote or an entry it had confirmed, so loading
 * fails and the file stays as it is. What later records say about {@code synced} tells the two apart (compare Alagappan et
 * al., "Protocol-Aware Recovery for Consensus-Based Storage", FAST 2018). Only damage to the last batch of records looks
 * like a crash, because nothing after it can tell.
 */
public final class FileJournal implements Journal {
    /** The disk lost or changed something it had confirmed. */
    public static final class DamagedException extends RuntimeException {
        DamagedException(Path file, long at) {
            super(file + " is damaged at byte " + at + ", in a part that had been synced. The node must not go on without it.");
        }
    }

    private static final int HEADER = 16;

    private final Path file;
    private final FileChannel lock;
    private FileChannel channel;
    private long synced;

    public FileJournal(Path file) {
        this.file = file.toAbsolutePath();
        try {
            createDirectory(this.file.getParent());
            lock = open(this.file.resolveSibling(this.file.getFileName() + ".lock"));
            if (!locked()) {
                lock.close();
                throw new IllegalStateException(this.file + " is in use by another process");
            }
            Files.deleteIfExists(next()); // left over if an earlier life ended during a rewrite
            channel = open(this.file);
            syncDirectory(this.file.getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Two processes writing one journal would each destroy what the other had promised. */
    private boolean locked() throws IOException {
        try {
            return lock.tryLock() != null;
        } catch (OverlappingFileLockException e) {
            return false; // held by this very process
        }
    }

    private Path next() {
        return file.resolveSibling(file.getFileName() + ".next");
    }

    /** A new directory survives a crash only once its parent is synced. */
    private static void createDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            createDirectory(dir.getParent());
            Files.createDirectories(dir);
            syncDirectory(dir.getParent());
        }
    }

    private static FileChannel open(Path p) throws IOException {
        return FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    /** @throws DamagedException if something that was synced can no longer be read */
    @Override
    public List<byte[]> load() {
        try {
            byte[] all = Files.readAllBytes(file);
            List<byte[]> records = new ArrayList<>();
            int good = 0;
            long promised = 0;
            while (intact(all, good)) {
                int length = ByteBuffer.wrap(all).getInt(good);
                promised = Math.max(promised, promise(all, good));
                records.add(java.util.Arrays.copyOfRange(all, good + HEADER, good + HEADER + length));
                good += HEADER + length;
            }
            for (int at = good + 1; at <= all.length - HEADER && promised <= good; at++) {
                long p = promise(all, at);
                if (p > good && p <= all.length && intact(all, at)) {
                    promised = p;
                }
            }
            if (promised > good) {
                throw new DamagedException(file, good);
            }
            channel.truncate(good);
            channel.position(good);
            channel.force(true);
            synced = good;
            return records;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long promise(byte[] all, int at) {
        return ByteBuffer.wrap(all).getLong(at + 8);
    }

    private static boolean intact(byte[] all, int at) {
        if (at > all.length - HEADER) {
            return false;
        }
        ByteBuffer header = ByteBuffer.wrap(all, at, HEADER);
        int length = header.getInt();
        int crc = header.getInt();
        return length >= 0 && length <= all.length - HEADER - at && crc == crc(length, header.getLong(), all, at + HEADER);
    }

    @Override
    public void append(byte[] record) {
        try {
            write(channel, record, synced);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void sync() {
        try {
            channel.force(false);
            synced = channel.position();
        } catch (IOException e) {
            // After a failed fsync the kernel may have dropped the dirty pages, so a retry could lie. Fail the node.
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void rewrite(List<byte[]> records) {
        try {
            long size = 0;
            for (byte[] record : records) {
                size += HEADER + record.length;
            }
            Files.deleteIfExists(next());
            FileChannel fresh = open(next());
            for (byte[] record : records) {
                write(fresh, record, size); // true by the time the file gets its name
            }
            fresh.force(true);
            Files.move(next(), file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(file.getParent());
            channel.close();
            channel = fresh;
            synced = size;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void syncDirectory(Path dir) throws IOException {
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
        }
    }

    private static void write(FileChannel out, byte[] record, long synced) throws IOException {
        ByteBuffer frame = ByteBuffer.allocate(HEADER + record.length);
        frame.putInt(record.length).putInt(crc(record.length, synced, record, 0)).putLong(synced).put(record).flip();
        while (frame.hasRemaining()) {
            out.write(frame);
        }
    }

    /** Covers the header too. A run of zeros, which a crash can leave behind, is therefore not a record. */
    private static int crc(int length, long synced, byte[] bytes, int at) {
        CRC32C crc = new CRC32C();
        crc.update(ByteBuffer.allocate(12).putInt(length).putLong(synced).flip());
        crc.update(bytes, at, length);
        return (int) crc.getValue();
    }

    @Override
    public void close() {
        try {
            channel.close();
            lock.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
