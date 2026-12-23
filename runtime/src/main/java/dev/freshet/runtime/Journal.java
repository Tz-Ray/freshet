package dev.freshet.runtime;

import java.util.List;

/** An append-only list of records that survives a crash up to the last {@link #sync()}. */
public interface Journal extends AutoCloseable {
    /** Records that survived, oldest first. */
    List<byte[]> load();

    /** Buffers a record. It may be lost, or half written, until {@link #sync()} returns. */
    void append(byte[] record);

    /** Returns once every appended record is durable. */
    void sync();

    /** Atomically and durably replaces the whole content: after a crash either the old or the new records exist. */
    void rewrite(List<byte[]> records);

    @Override
    default void close() {}
}
