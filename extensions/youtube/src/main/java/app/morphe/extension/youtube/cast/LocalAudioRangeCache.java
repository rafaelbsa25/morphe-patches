/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads a remote stream in blocks, keeping the last few blocks in memory.
 * <p>
 * The media framework reads a few kilobytes at a time; fetching each read from YouTube would make
 * one request per read. Blocks are fetched whole and reused, and old blocks are dropped,
 * so memory stays bounded however long the video is. Has no Android dependencies, so it is unit tested.
 */
final class LocalAudioRangeCache {

    /**
     * Writes a byte range of the stream, like {@link CastStreamServer.Source#write}.
     */
    interface Fetcher {
        void write(OutputStream output, long start, long count) throws IOException;
    }

    static final int DEFAULT_BLOCK_BYTES = 256 * 1024;
    static final int DEFAULT_MAX_BLOCKS = 16;

    private final Fetcher fetcher;
    private final long length;
    private final int blockBytes;
    private final Map<Long, byte[]> blocks;
    private volatile boolean closed;
    private int fetchCount;

    LocalAudioRangeCache(Fetcher fetcher, long length) {
        this(fetcher, length, DEFAULT_BLOCK_BYTES, DEFAULT_MAX_BLOCKS);
    }

    LocalAudioRangeCache(Fetcher fetcher, long length, int blockBytes, int maxBlocks) {
        this.fetcher = fetcher;
        this.length = length;
        this.blockBytes = blockBytes;
        // Access order: least recently used first.
        this.blocks = new LinkedHashMap<>(maxBlocks + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
                return size() > maxBlocks;
            }
        };
    }

    long length() {
        return length;
    }

    /**
     * Same contract as {@code MediaDataSource.readAt}.
     *
     * @return Bytes read, which can be fewer than asked for, or -1 at the end of the stream.
     */
    synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) {
            throw new IOException("Closed");
        }
        if (position < 0) {
            throw new IOException("Negative position");
        }
        if (position >= length) {
            return -1;
        }
        if (size <= 0) {
            return 0;
        }
        int copied = 0;
        long current = position;
        while (copied < size && current < length) {
            final long blockIndex = current / blockBytes;
            byte[] block = block(blockIndex);
            final int inBlock = (int) (current - blockIndex * blockBytes);
            final int count = Math.min(size - copied, block.length - inBlock);
            if (count <= 0) {
                break; // Short block from upstream.
            }
            System.arraycopy(block, inBlock, buffer, offset + copied, count);
            copied += count;
            current += count;
        }
        return copied == 0 ? -1 : copied;
    }

    private byte[] block(long blockIndex) throws IOException {
        byte[] block = blocks.get(blockIndex);
        if (block != null) {
            return block;
        }
        final long start = blockIndex * blockBytes;
        final long count = Math.min(blockBytes, length - start);
        ByteArrayOutputStream output = new ByteArrayOutputStream((int) count);
        fetcher.write(output, start, count);
        fetchCount++;
        block = output.toByteArray();
        if (block.length == 0) {
            throw new IOException("Empty range " + start + " of " + length);
        }
        blocks.put(blockIndex, block);
        return block;
    }

    synchronized int fetchCount() {
        return fetchCount;
    }

    synchronized int cachedBlocks() {
        return blocks.size();
    }

    /**
     * Does not wait for a read in progress, which ends at its network timeout at the latest.
     * The blocks are freed with this object.
     */
    void close() {
        closed = true;
    }
}
