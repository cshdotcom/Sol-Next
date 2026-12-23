// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Streaming SNDELTA1 reconstruction. All three trusted digests must come from outside the patch. */
public final class ApkDelta {
    private static final int BUFFER = 128 * 1024;
    static final int MAX_COMMANDS = 4_000_000;
    static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    private static final byte[] MAGIC = {'S', 'N', 'D', 'E', 'L', 'T', 'A', '1'};

    private ApkDelta() {}

    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new InterruptedIOException("APK reconstruction cancelled");
        }
    }

    private static void check(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }

    private static byte[] parseHash(String hex) throws IOException {
        check(hex != null && hex.matches("[0-9a-fA-F]{64}"), "Expected a 64-digit SHA-256 hex value");
        byte[] hash = new byte[32];
        for (int i = 0; i < hash.length; i++) {
            hash[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return hash;
    }

    private static int littleShort(DataInputStream in) throws IOException {
        return in.readUnsignedByte() | (in.readUnsignedByte() << 8);
    }

    // GZIPInputStream also accepts multiple members and can ignore trailing bytes.
    // Parse the wrapper explicitly so exactly one member covers the entire file.
    private static void readGzipHeader(FileInputStream file, BooleanSupplier cancelled) throws IOException {
        CRC32 crc = new CRC32();
        DataInputStream in = new DataInputStream(new CheckedInputStream(file, crc));
        check(in.readUnsignedShort() == 0x1f8b && in.readUnsignedByte() == 8, "Invalid gzip header");
        int flags = in.readUnsignedByte();
        check((flags & 0xe0) == 0, "Invalid gzip flags");
        in.readFully(new byte[6]); // MTIME, XFL, OS
        if ((flags & 4) != 0) in.readFully(new byte[littleShort(in)]);
        for (int mask = 8; mask <= 16; mask <<= 1) {
            if ((flags & mask) == 0) continue;
            int left = 65536;
            while (in.readUnsignedByte() != 0) {
                check(--left > 0, "Oversized gzip name or comment");
                if ((left & 255) == 0) checkCancelled(cancelled);
            }
        }
        if ((flags & 2) != 0) {
            int expected = (int) crc.getValue() & 0xffff;
            check(littleShort(in) == expected, "Invalid gzip header CRC");
        }
    }

    /**
     * Reconstruct a signed APK in a new, caller-owned staging path. The caller must
     * supply expected hashes and size independently of the file, keep the staging
     * directory private, and verify the APK identity and signer before installing.
     * Interrupt or cancel to abort with InterruptedIOException and discard output.
     */
    public static void apply(File oldApk, File patchFile, File output, String oldSha, String newSha,
                             String patchSha, long targetSize, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        check(targetSize > 0 && targetSize <= MAX_BYTES, "Invalid target size");
        Path path = output.toPath();
        byte[] oldHash = parseHash(oldSha);
        byte[] newHash = parseHash(newSha);
        byte[] patchHash = parseHash(patchSha);
        check(!Files.exists(path, LinkOption.NOFOLLOW_LINKS), "Output already exists");
        check(Files.isRegularFile(oldApk.toPath()) && Files.isRegularFile(patchFile.toPath()),
            "Expected regular input files");
        byte[] buf = new byte[BUFFER];
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        long written = 0;
        int commands = 0;
        boolean created = false, success = false;
        try {
            try (RandomAccessFile old = new RandomAccessFile(oldApk, "r");
                 FileInputStream patch = new FileInputStream(patchFile)) {
                long oldSize = old.length();
                long patchSize = patch.getChannel().size();
                check(oldSize > 0 && oldSize <= MAX_BYTES, "Invalid old APK size");
                check(patchSize >= 18 && patchSize <= MAX_BYTES, "Invalid patch size");
                for (long remaining = oldSize; remaining > 0;) {
                    checkCancelled(cancelled);
                    int n = (int) Math.min(remaining, BUFFER);
                    old.readFully(buf, 0, n);
                    sha.update(buf, 0, n);
                    remaining -= n;
                }
                check(old.read() == -1 && MessageDigest.isEqual(sha.digest(), oldHash), "Old APK SHA-256 mismatch");
                DataInputStream raw = new DataInputStream(patch);
                for (long remaining = patchSize; remaining > 0;) {
                    checkCancelled(cancelled);
                    int n = (int) Math.min(remaining, BUFFER);
                    raw.readFully(buf, 0, n);
                    sha.update(buf, 0, n);
                    remaining -= n;
                }
                check(raw.read() == -1 && MessageDigest.isEqual(sha.digest(), patchHash), "Patch SHA-256 mismatch");
                patch.getChannel().position(0);
                readGzipHeader(patch, cancelled);
                long compressedStart = patch.getChannel().position();
                Inflater inflater = new Inflater(true);
                try {
                    CRC32 crc = new CRC32();
                    InflaterInputStream body = new InflaterInputStream(patch, inflater, BUFFER);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(new CheckedInputStream(body, crc), BUFFER));
                    byte[] magic = new byte[8];
                    in.readFully(magic);
                    check(Arrays.equals(magic, MAGIC), "Invalid SNDELTA1 magic");
                    check(in.readLong() == oldSize, "Old APK size mismatch");
                    check(in.readLong() == targetSize, "New APK size mismatch");
                    byte[] hash = new byte[32];
                    in.readFully(hash);
                    check(MessageDigest.isEqual(hash, oldHash), "Old hash in header disagrees with trusted hash");
                    in.readFully(hash);
                    check(MessageDigest.isEqual(hash, newHash), "New hash in header disagrees with trusted hash");

                    // CREATE_NEW remains exclusive even if another process wins the race after the initial check.
                    try (OutputStream file = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        created = true;
                        BufferedOutputStream out = new BufferedOutputStream(file, BUFFER);
                        while (true) {
                            int op = in.readUnsignedByte();
                            if (op == 0) break;
                            check(op == 1 || op == 2, "Unknown delta operation");
                            check(++commands <= MAX_COMMANDS, "Too many delta operations");
                            long offset = op == 1 ? in.readLong() : 0;
                            int length = in.readInt();
                            check(length > 0 && length <= targetSize - written, "Invalid operation length");
                            if (op == 1) {
                                check(offset >= 0 && offset <= oldSize - length, "COPY outside old APK");
                                old.seek(offset);
                            }
                            for (int left = length; left > 0;) {
                                checkCancelled(cancelled);
                                int n = Math.min(left, BUFFER);
                                if (op == 1) old.readFully(buf, 0, n);
                                else in.readFully(buf, 0, n);
                                sha.update(buf, 0, n);
                                out.write(buf, 0, n);
                                left -= n;
                            }
                            written += length;
                        }
                        check(written == targetSize, "Incomplete output");
                        check(in.read() == -1 && inflater.finished(), "Trailing or incomplete delta data");
                        check(compressedStart + inflater.getBytesRead() == patchSize - 8, "Expected exactly one gzip member");
                        patch.getChannel().position(patchSize - 8);
                        check(Integer.reverseBytes(raw.readInt()) == (int) crc.getValue(), "Gzip CRC mismatch");
                        check(Integer.reverseBytes(raw.readInt()) == (int) inflater.getBytesWritten() && raw.read() == -1,
                            "Gzip size or EOF mismatch");
                        check(MessageDigest.isEqual(sha.digest(), newHash), "New APK SHA-256 mismatch");
                        out.flush();
                    }
                } finally {
                    inflater.end();
                }
            }
            checkCancelled(cancelled);
            check(Files.size(path) == written, "Output size mismatch");
            success = true;
        } finally {
            if (created && !success) Files.deleteIfExists(path);
        }
    }
}
