// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Standalone checks for the CLI and the exact production decoder. Requires only JDK 17. */
public final class DeltaToolTest {
    private final Path old, target, patch, out;
    private final byte[] source = new byte[2_300_000];
    private final byte[] desired;
    private int checks;

    private DeltaToolTest(Path dir) {
        old = dir.resolve("base.apk");
        target = dir.resolve("new.apk");
        patch = dir.resolve("changes.snd.gz");
        out = dir.resolve("output.apk");
        new Random(1063).nextBytes(source);
        // Shift the content by different amounts on either side of two input-buffer boundaries.
        desired = concat(new byte[]{1, 2}, Arrays.copyOf(source, 1_200_000), new byte[]{3},
            Arrays.copyOfRange(source, 1_260_000, source.length), new byte[]{4, 5, 6});
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static byte[] gzip(byte[] input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) { gz.write(input); }
        return bytes.toByteArray();
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected delta result");
    }

    private void expectRejected(byte[] bytes, int wrongHash, long expectedSize) throws Exception {
        Files.write(patch, bytes);
        String[] hashes = { sha(source), sha(desired), sha(bytes) };
        if (wrongHash >= 0) hashes[wrongHash] = "0".repeat(64);
        try {
            ApkDelta.apply(old.toFile(), patch.toFile(), out.toFile(), hashes[0], hashes[1], hashes[2],
                expectedSize, () -> false);
            throw new AssertionError("Accepted invalid patch");
        } catch (IOException expected) {
            check(!Files.exists(out));
            checks++;
        }
    }

    private static byte[] copy(long offset, int length) {
        return ByteBuffer.allocate(13).put((byte) 1).putLong(offset).putInt(length).array();
    }

    private static byte[] literal(int length) {
        return ByteBuffer.allocate(5).put((byte) 2).putInt(length).array();
    }

    private void run() throws Exception {
        Files.write(old, source);
        Files.write(target, desired);
        String metadata = DeltaTool.make(old, target, patch);
        byte[] encoded = Files.readAllBytes(patch);
        String a = sha(source), b = sha(desired), p = sha(encoded);
        check(encoded.length < desired.length / 10 && metadata.contains(a) && metadata.contains(b)
            && metadata.contains(p) && metadata.contains("\"patch_bytes\":" + encoded.length + ","));
        ApkDelta.apply(old.toFile(), patch.toFile(), out.toFile(), a, b, p, desired.length, () -> false);
        check(Files.mismatch(target, out) == -1);
        System.out.println("PASS shifted chunks, metadata and exact round trip");

        try {
            DeltaTool.make(old, target, patch);
            throw new AssertionError("Overwrote patch");
        } catch (IOException expected) { check(Arrays.equals(Files.readAllBytes(patch), encoded)); }
        Files.write(out, new byte[]{42});
        try {
            ApkDelta.apply(old.toFile(), patch.toFile(), out.toFile(), a, b, p, desired.length, () -> false);
            throw new AssertionError("Overwrote output");
        } catch (IOException expected) { check(Arrays.equals(Files.readAllBytes(out), new byte[]{42})); }
        Files.delete(out);
        try {
            ApkDelta.apply(old.toFile(), patch.toFile(), out.toFile(), a, b, p, desired.length,
                () -> out.toFile().length() > 0);
            throw new AssertionError("Ignored cancellation");
        } catch (InterruptedIOException expected) { check(!Files.exists(out)); }
        System.out.println("PASS exclusive output creation and cancellation cleanup");

        for (int i = 0; i < 3; i++) expectRejected(encoded, i, desired.length);
        expectRejected(encoded, -1, desired.length - 1);
        expectRejected(encoded, -1, Long.MAX_VALUE);
        byte[] badCrc = encoded.clone();
        badCrc[badCrc.length - 8] ^= 1;
        for (byte[] invalid : new byte[][]{Arrays.copyOf(encoded, encoded.length - 2), badCrc,
                concat(encoded, new byte[]{42}), concat(encoded, gzip(new byte[0]))}) {
            expectRejected(invalid, -1, desired.length);
        }

        byte[] decoded;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(encoded))) {
            decoded = in.readAllBytes();
        }
        byte[] header = Arrays.copyOf(decoded, 88);
        for (byte[] op : new byte[][]{new byte[]{3}, copy(-1, 1), copy(source.length, 1), copy(Long.MAX_VALUE, 1),
                literal(-1), literal(0), literal(desired.length + 1), concat(literal(3), new byte[]{1, 2, 3}),
                concat(literal(desired.length), new byte[desired.length]), Arrays.copyOfRange(decoded, 88, decoded.length)}) {
            expectRejected(gzip(concat(header, op, new byte[]{0})), -1, desired.length);
        }
        check(Arrays.equals(Files.readAllBytes(old), source));
        System.out.println("PASS " + checks + " rejected size, hash, container, command and output errors");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("solnext-delta-test-");
        DeltaToolTest test = new DeltaToolTest(dir);
        try {
            test.run();
        } finally {
            for (Path p : new Path[]{test.old, test.target, test.patch, test.out, dir}) Files.deleteIfExists(p);
        }
    }
}
