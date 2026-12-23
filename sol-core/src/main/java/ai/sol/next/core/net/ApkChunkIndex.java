/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.core.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.DigestException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/**
 * One target index can upgrade any base. No fingerprints of the installed APK
 * leave the device. The caller authenticates the index, restricts HTTP requests
 * to the target, and verifies package identity and signers before installation.
 * Truncated chunk digests only select candidates. The full digest is mandatory.
 */
public final class ApkChunkIndex {
    private static final long MAGIC = 0x534e494e44455831L; // SNINDEX1
    private static final int HEADER = 48, ROW = 20;
    private static final int MIN = 3072, MAX = 256 * 1024;
    private static final int MAX_REQUESTS = 192;

    private ApkChunkIndex() {}

    public interface RangeSource {
        /** May throw to decline an uneconomical plan, before any bytes are requested. */
        void plan(long bytes, int requests) throws IOException;
        /** Write exactly length bytes to sink, starting at offset in the target. */
        void copy(long offset, int length, OutputStream sink) throws IOException;
    }

    public static void apply(File base, File index, File output, String targetSha256,
                             long targetBytes, RangeSource source, BooleanSupplier cancelled)
            throws IOException {
        check(cancelled);
        require(base.isFile() && index.isFile() && !output.exists(), "Invalid APK paths");
        byte[] expected = digestBytes(targetSha256);
        Plan plan = new Plan(index, targetBytes, expected, cancelled);
        scan(base, plan::match, cancelled);
        plan.mergeAndReport(source);
        check(cancelled);
        File temp = File.createTempFile("sn-index-", ".partial", output.getAbsoluteFile().getParentFile());
        try {
            MessageDigest sha = sha256();
            try (RandomAccessFile old = new RandomAccessFile(base, "r");
                 OutputStream stream = new DigestOutputStream(
                         new BufferedOutputStream(new FileOutputStream(temp), 128 * 1024), sha)) {
                plan.rebuild(old, stream, source, cancelled);
            }
            require(temp.length() == targetBytes && MessageDigest.isEqual(expected, sha.digest()),
                    "Reconstructed APK SHA-256 mismatch");
            check(cancelled);
            // Same filesystem, no REPLACE_EXISTING. Never expose partially written data.
            Files.move(temp.toPath(), output.toPath());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    /** Publisher side. See scripts/apk-delta/IndexTool.java. */
    public static void writeIndex(File target, String targetSha256, OutputStream stream) throws IOException {
        DataOutputStream out = new DataOutputStream(stream);
        out.writeLong(MAGIC);
        out.writeLong(target.length());
        out.write(digestBytes(targetSha256));
        scan(target, (offset, length, first, second) -> {
            out.writeInt(length);
            out.writeLong(first);
            out.writeLong(second);
        }, () -> false);
        out.flush();
    }

    /** Primitive arrays keep memory bounded even with a large, highly fragmented installation. */
    private static final class Plan {
        final int[] start, local, head, next;
        final long[] first, second;

        Plan(File index, long size, byte[] expected, BooleanSupplier cancelled) throws IOException {
            long rows = index.length() - HEADER;
            require(size > 0 && size <= Integer.MAX_VALUE && rows > 0 && rows % ROW == 0 &&
                    rows / ROW <= (size - 1) / MIN + 1 && rows / ROW >= (size - 1) / MAX + 1,
                    "Invalid APK index size");
            int n = (int) (rows / ROW);
            start = new int[n + 1];
            local = new int[n];
            Arrays.fill(local, -1);
            first = new long[n];
            second = new long[n];
            next = new int[n];
            head = new int[Integer.highestOneBit(n) * 2];
            try (DataInputStream in = new DataInputStream(
                    new BufferedInputStream(new FileInputStream(index), 128 * 1024))) {
                require(in.readLong() == MAGIC && in.readLong() == size, "Wrong APK index target");
                byte[] sha = new byte[32];
                in.readFully(sha);
                require(MessageDigest.isEqual(expected, sha), "Wrong APK index digest");
                for (int i = 0; i < n; i++) {
                    if ((i & 1023) == 0) check(cancelled);
                    int length = in.readInt();
                    require(length > 0 && length <= MAX && (i == n - 1 || length >= MIN)
                            && length <= size - start[i], "Invalid APK chunk length");
                    start[i + 1] = start[i] + length;
                    first[i] = in.readLong();
                    second[i] = in.readLong();
                    int key = bucket(first[i], second[i]);
                    // One-based links leave zero as the terminator.
                    next[i] = head[key];
                    head[key] = i + 1;
                }
                require(start[n] == size && in.read() == -1, "Invalid APK index coverage");
            }
        }

        int bucket(long a, long b) {
            return (int) (a ^ b ^ (a >>> 32) ^ (b >>> 32)) & (head.length - 1);
        }

        void match(int offset, int length, long a, long b) {
            int key = bucket(a, b), previous = -1;
            for (int i = head[key] - 1; i >= 0; i = next[i] - 1) {
                if (a == first[i] && b == second[i] && length == start[i + 1] - start[i]) {
                    local[i] = offset;
                    // A single old chunk may supply many target chunks. Remove
                    // matched rows so a repeated pattern does not rescan them.
                    if (previous < 0) head[key] = next[i];
                    else next[previous] = next[i];
                } else {
                    previous = i;
                }
            }
        }

        void mergeAndReport(RangeSource source) throws IOException {
            // Sorted gaps let us coalesce the least extra traffic needed to
            // bound the request count. Preserve both leading and trailing runs.
            long[] gaps = new long[local.length / 2];
            int count = 0;
            for (int i = 0; i < local.length;) {
                if (local[i] < 0) { i++; continue; }
                int from = i;
                while (i < local.length && local[i] >= 0) i++;
                if (from > 0 && i < local.length) {
                    gaps[count++] = ((long) (start[i] - start[from]) << 32) | from;
                }
            }
            if (count >= MAX_REQUESTS) {
                Arrays.sort(gaps, 0, count);
                for (int g = 0; g <= count - MAX_REQUESTS; g++) {
                    for (int i = (int) gaps[g]; local[i] >= 0; i++) local[i] = -1;
                }
            }
            long bytes = 0;
            int requests = 0;
            for (int i = 0; i < local.length; i++) {
                if (local[i] < 0) {
                    bytes += start[i + 1] - start[i];
                    if (i == 0 || local[i - 1] >= 0) requests++;
                }
            }
            source.plan(bytes, requests);
        }

        void rebuild(RandomAccessFile old, OutputStream stream, RangeSource source,
                     BooleanSupplier cancelled) throws IOException {
            byte[] block = new byte[128 * 1024];
            for (int i = 0; i < local.length;) {
                check(cancelled);
                int from = i++;
                if (local[from] < 0) {
                    while (i < local.length && local[i] < 0) i++;
                    int length = start[i] - start[from];
                    RangeSink sink = new RangeSink(stream, length, cancelled);
                    source.copy(start[from], length, sink);
                    require(sink.remaining == 0, "Short APK range");
                } else {
                    while (i < local.length && local[i] - local[from] == start[i] - start[from]) i++;
                    old.seek(local[from]);
                    for (int left = start[i] - start[from]; left > 0;) {
                        check(cancelled);
                        int n = Math.min(block.length, left);
                        old.readFully(block, 0, n);
                        stream.write(block, 0, n);
                        left -= n;
                    }
                }
            }
        }
    }

    private static final class RangeSink extends OutputStream {
        final OutputStream out;
        final BooleanSupplier cancelled;
        int remaining;

        RangeSink(OutputStream out, int remaining, BooleanSupplier cancelled) {
            this.out = out;
            this.remaining = remaining;
            this.cancelled = cancelled;
        }

        @Override public void write(int b) throws IOException {
            check(cancelled);
            require(remaining > 0, "Excess APK range data");
            out.write(b);
            remaining--;
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            check(cancelled);
            require(len >= 0 && len <= remaining, "Excess APK range data");
            out.write(b, off, len);
            remaining -= len;
        }
    }

    private interface Visitor {
        void accept(int offset, int length, long first, long second) throws IOException;
    }

    private static void scan(File file, Visitor visitor, BooleanSupplier cancelled) throws IOException {
        long size = file.length();
        require(file.isFile() && size > 0 && size <= Integer.MAX_VALUE, "Unsupported APK length");
        MessageDigest sha = sha256();
        byte[] hash = new byte[32], window = new byte[4 * MAX];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            int from = 0, end = 0;
            for (int offset = 0; offset < size;) {
                check(cancelled);
                int limit = (int) Math.min(MAX, size - offset);
                if (end - from < limit) {
                    int kept = end - from;
                    System.arraycopy(window, from, window, 0, kept);
                    from = 0;
                    end = (int) Math.min(window.length, size - offset);
                    in.readFully(window, kept, end - kept);
                }
                // 0xd3 0x3? appears about every 4 KiB in compressed bytes.
                // Local edits shift offsets but subsequent boundaries resync.
                int stop = from + limit;
                for (int p = from + MIN; p + 1 < stop; p++) {
                    if (window[p] == (byte) 0xd3 && (window[p + 1] & 0xf0) == 0x30) {
                        stop = p + 2;
                        break;
                    }
                }
                int length = stop - from;
                sha.update(window, from, length);
                try { sha.digest(hash, 0, hash.length); }
                catch (DigestException e) { throw new IOException(e); }
                visitor.accept(offset, length, word(hash, 0), word(hash, 8));
                offset += length;
                from = stop;
            }
            require(in.read() == -1, "APK changed during scan");
        }
    }

    private static long word(byte[] hash, int from) {
        long v = 0;
        for (int i = from; i < from + 8; i++) v = (v << 8) | (hash[i] & 255);
        return v;
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static byte[] digestBytes(String value) throws IOException {
        require(value != null && value.matches("[a-fA-F0-9]{64}"), "Invalid APK SHA-256");
        byte[] result = new byte[32];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(value.substring(2 * i, 2 * i + 2), 16);
        }
        return result;
    }

    private static void check(BooleanSupplier cancelled) throws InterruptedIOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("APK reconstruction cancelled");
        }
    }

    private static void require(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }
}
