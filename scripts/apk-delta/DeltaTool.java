// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.net;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Offline CLI. The Android client and the verification command use exactly the same decoder. */
public final class DeltaTool {
    static final int MIN_CHUNK = 512;
    static final int MAX_CHUNK = 256 * 1024;
    private static final int MAX_RUN = 16 * 1024 * 1024;
    // Bound heap even for inputs containing an unusual density of markers.
    private static final int MAX_INDEX_ENTRIES = 1_200_000;
    private static final HexFormat HEX = HexFormat.of();

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long size(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("Expected a regular file: " + path);
        long size = Files.size(path);
        if (size <= 0 || size > ApkDelta.MAX_BYTES) throw new IOException("Invalid file length: " + size);
        return size;
    }

    private static byte[] hash(Path path, long size) throws IOException {
        MessageDigest sha = sha256();
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[MAX_CHUNK];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if ((size -= n) < 0) throw new IOException("Input grew while hashing");
                sha.update(buf, 0, n);
            }
            if (size != 0) throw new IOException("Truncated input");
        }
        return sha.digest();
    }

    private interface ChunkConsumer {
        void accept(ByteBuffer digest, long position, byte[] data, int offset, int length) throws IOException;
    }

    // Split at D3 30..4F after a 512-byte minimum. Insertions in a compressed file
    // shift offsets, but unchanged bytes can resynchronize at the next marker.
    private static byte[] scan(Path path, long size, ChunkConsumer consumer) throws IOException {
        MessageDigest whole = sha256(), chunk = sha256();
        byte[] buf = new byte[MAX_CHUNK * 4];
        int start = 0, end = 0;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(path))) {
            for (long pos = 0; pos < size;) {
                int limit = (int) Math.min(MAX_CHUNK, size - pos);
                if (end - start < limit) {
                    int left = end - start;
                    System.arraycopy(buf, start, buf, 0, left);
                    end = (int) Math.min(buf.length, size - pos);
                    start = 0;
                    in.readFully(buf, left, end - left);
                }
                int n = limit;
                for (int i = start + MIN_CHUNK; i + 1 < start + limit; i++) {
                    if (buf[i] == (byte) 0xd3 && buf[i + 1] >= 0x30 && buf[i + 1] <= 0x4f) {
                        n = i + 2 - start;
                        break;
                    }
                }
                whole.update(buf, start, n);
                chunk.update(buf, start, n);
                consumer.accept(ByteBuffer.wrap(chunk.digest()), pos, buf, start, n);
                pos += n;
                start += n;
            }
            if (in.read() != -1) throw new IOException("Input grew while chunking");
        }
        return whole.digest();
    }

    private static final class Commands {
        private final DataOutputStream out;
        private final ByteArrayOutputStream literal = new ByteArrayOutputStream();
        private int source = -1;
        private int length;
        private long copied;
        private int count;

        Commands(DataOutputStream out) { this.out = out; }

        void append(int next, byte[] bytes, int start, int n) throws IOException {
            boolean contiguous = source < 0 ? next < 0 : (long) source + length == next;
            if (!contiguous || length + n > MAX_RUN) flush();
            if (length == 0) source = next;
            if (next < 0) literal.write(bytes, start, n);
            length += n;
        }

        void flush() throws IOException {
            if (length == 0) return;
            if (++count > ApkDelta.MAX_COMMANDS) throw new IOException("Too many delta operations");
            if (source >= 0) {
                out.writeByte(1);
                out.writeLong(source);
                out.writeInt(length);
                copied += length;
            } else {
                out.writeByte(2);
                out.writeInt(length);
                literal.writeTo(out);
                literal.reset();
            }
            length = 0;
        }
    }

    static String make(Path old, Path target, Path patch) throws IOException {
        long start = System.nanoTime();
        long oldSize = size(old), newSize = size(target);
        if (Files.exists(patch)) throw new IOException("Output already exists");
        Map<ByteBuffer, Integer> index = new HashMap<>();
        byte[] oldHash = scan(old, oldSize, (digest, position, buf, offset, length) -> {
            if (index.size() < MAX_INDEX_ENTRIES) index.putIfAbsent(digest, Math.toIntExact(position));
        });
        byte[] newHash = hash(target, newSize);
        MessageDigest patchSha = sha256();
        boolean created = false, success = false;
        Commands commands;
        try {
            try (OutputStream stream = Files.newOutputStream(patch, StandardOpenOption.CREATE_NEW)) {
                created = true;
                OutputStream sink = new BufferedOutputStream(new DigestOutputStream(stream, patchSha), MAX_CHUNK);
                try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(sink, MAX_CHUNK))) {
                    out.writeBytes("SNDELTA1");
                    out.writeLong(oldSize);
                    out.writeLong(newSize);
                    out.write(oldHash);
                    out.write(newHash);
                    commands = new Commands(out);
                    byte[] scanned = scan(target, newSize, (digest, position, buf, offset, length) ->
                        commands.append(index.getOrDefault(digest, -1), buf, offset, length));
                    if (!MessageDigest.isEqual(scanned, newHash)) throw new IOException("Target changed during generation");
                    commands.flush();
                    out.writeByte(0);
                }
            }
            long patchSize = size(patch);
            success = true;
            return String.format(Locale.ROOT,
                "{\"old_sha256\":\"%s\",\"new_sha256\":\"%s\",\"patch_sha256\":\"%s\"," +
                "\"old_bytes\":%d,\"new_bytes\":%d,\"patch_bytes\":%d,\"copy_bytes\":%d," +
                "\"literal_bytes\":%d,\"instructions\":%d,\"generate_seconds\":%.3f}",
                HEX.formatHex(oldHash), HEX.formatHex(newHash), HEX.formatHex(patchSha.digest()),
                oldSize, newSize, patchSize, commands.copied, newSize - commands.copied, commands.count,
                (System.nanoTime() - start) / 1e9);
        } finally {
            if (created && !success) Files.deleteIfExists(patch);
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 4 && args[0].equals("make")) {
            System.out.println(make(Path.of(args[1]), Path.of(args[2]), Path.of(args[3])));
        } else if (args.length == 8 && args[0].equals("apply")) {
            long start = System.nanoTime();
            long size = Long.parseLong(args[7]);
            ApkDelta.apply(Path.of(args[1]).toFile(), Path.of(args[2]).toFile(), Path.of(args[3]).toFile(),
                args[4], args[5], args[6], size, () -> false);
            System.out.println("{\"verified\":true,\"new_bytes\":" + size + ",\"elapsed_ms\":" +
                ((System.nanoTime() - start) / 1_000_000) + "}");
        } else {
            throw new IllegalArgumentException("make old.apk new.apk patch.gz | " +
                "apply old.apk patch.gz out.apk oldSha newSha patchSha targetSize");
        }
    }
}
