package dev.freshet.runtime;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * A journal in one file. Each record is {@code [length][crc32c][bytes]}.
 *
 * <p>A crash can leave a torn record at the end; loading stops at the first record that fails its checksum and cuts the
 * file there. That is safe because a torn record was never synced, so nobody was told it is durable.
 */
public final class FileJournal implements Journal, Closeable {
    private static final int HEADER = 8;

    private final Path file;
    private FileChannel channel;

    public FileJournal(Path file) {
        this.file = file.toAbsolutePath();
        try {
            Files.createDirectories(this.file.getParent());
            channel = open(this.file);
            syncDirectory();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static FileChannel open(Path p) throws IOException {
        return FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    @Override
    public List<byte[]> load() {
        try {
            ByteBuffer all = ByteBuffer.wrap(Files.readAllBytes(file));
            List<byte[]> records = new ArrayList<>();
            int good = 0;
            while (all.remaining() >= HEADER) {
                int length = all.getInt();
                int crc = all.getInt();
                if (length < 0 || length > all.remaining()) {
                    break;
                }
                byte[] record = new byte[length];
                all.get(record);
                if (crc(record) != crc) {
                    break;
                }
                records.add(record);
                good = all.position();
            }
            channel.truncate(good);
            channel.position(good);
            channel.force(true);
            return records;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void append(byte[] record) {
        try {
            write(channel, record);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void sync() {
        try {
            channel.force(false);
        } catch (IOException e) {
            // After a failed fsync the kernel may have dropped the dirty pages, so a retry could lie. Fail the node.
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void rewrite(List<byte[]> records) {
        Path next = file.resolveSibling(file.getFileName() + ".next");
        try {
            Files.deleteIfExists(next);
            FileChannel fresh = open(next);
            for (byte[] record : records) {
                write(fresh, record);
            }
            fresh.force(true);
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory();
            channel.close();
            channel = fresh;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void syncDirectory() throws IOException {
        try (FileChannel dir = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            dir.force(true);
        }
    }

    private static void write(FileChannel out, byte[] record) throws IOException {
        ByteBuffer frame = ByteBuffer.allocate(HEADER + record.length);
        frame.putInt(record.length).putInt(crc(record)).put(record).flip();
        while (frame.hasRemaining()) {
            out.write(frame);
        }
    }

    private static int crc(byte[] record) {
        CRC32C crc = new CRC32C();
        crc.update(record);
        return (int) crc.getValue();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
