/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
import ai.sol.next.core.net.ApkChunkIndex;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/** Run after compiling this file, IndexTool.java and ApkChunkIndex.java with --release 8. */
public final class IndexTest {
    private final File dir, base, index, target, output;
    private String sha;

    private IndexTest(File dir) {
        this.dir = dir;
        base = new File(dir, "old.apk");
        index = new File(dir, "new.idx");
        target = new File(dir, "new.apk");
        output = new File(dir, "result.apk");
    }

    private void prepare(byte[] oldBytes, byte[] newBytes) throws Exception {
        Files.write(base.toPath(), oldBytes);
        Files.write(target.toPath(), newBytes);
        sha = IndexTool.sha(target);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(index.toPath()))) {
            ApkChunkIndex.writeIndex(target, sha, out);
        }
    }

    private void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private IndexTool.LocalRanges roundtrip() throws Exception {
        IndexTool.LocalRanges remote = new IndexTool.LocalRanges(target);
        ApkChunkIndex.apply(base, index, output, sha, target.length(), remote, () -> false);
        check(remote.planned == remote.copied && remote.requests == remote.calls);
        check(Arrays.equals(Files.readAllBytes(output.toPath()), Files.readAllBytes(target.toPath())));
        Files.delete(output.toPath());
        return remote;
    }

    private void reject(ApkChunkIndex.RangeSource source, AtomicBoolean stop, boolean cancelled)
            throws Exception {
        try {
            ApkChunkIndex.apply(base, index, output, sha, target.length(), source, stop::get);
            throw new AssertionError("Expected rejection");
        } catch (IOException expected) {
            check(cancelled == (expected instanceof InterruptedIOException));
            check(!output.exists() && dir.list().length == 3);
        }
    }

    private void exercise() throws Exception {
        byte[] oldBytes = new byte[3 * 1024 * 1024];
        new Random(42).nextBytes(oldBytes);
        prepare(oldBytes, oldBytes);
        check(roundtrip().calls == 0);

        byte[] shifted = new byte[oldBytes.length + 17];
        System.arraycopy(oldBytes, 0, shifted, 17, oldBytes.length);
        prepare(oldBytes, shifted);
        IndexTool.LocalRanges shiftedPlan = roundtrip();
        check(shiftedPlan.calls == 1 && shiftedPlan.copied < 1024 * 128);

        // One old block supplies all equal target blocks. Over 192 isolated
        // changes force small local gaps to merge into the adjacent requests.
        int chunk = 3074;
        byte[] atom = new byte[chunk];
        atom[chunk - 2] = (byte) 0xd3;
        atom[chunk - 1] = 0x30;
        byte[] many = new byte[chunk * 800];
        for (int i = 0; i < many.length; i += chunk) System.arraycopy(atom, 0, many, i, chunk);
        prepare(atom, many);
        check(roundtrip().calls == 0);
        for (int i = 0; i < many.length; i += 2 * chunk) many[i] = 1;
        prepare(atom, many);
        IndexTool.LocalRanges fragmented = roundtrip();
        check(fragmented.calls == 192 && fragmented.copied == (400 + 208) * chunk);

        prepare(new byte[] {9}, new byte[] {1, 2, 3});
        IndexTool.LocalRanges incompatible = roundtrip();
        check(incompatible.calls == 1 && incompatible.copied == 3);
        AtomicBoolean stop = new AtomicBoolean();
        reject(new IndexTool.LocalRanges(target), new AtomicBoolean(true), true);
        reject(new IndexTool.LocalRanges(target) {
            public void copy(long offset, int length, OutputStream out) throws IOException {
                stop.set(true);
                out.write(1);
            }
        }, stop, true);
        stop.set(false);
        for (byte[] invalid : new byte[][] {{1, 2}, {1, 2, 3, 4}, {0, 0, 0}}) {
            reject(new IndexTool.LocalRanges(target) {
                public void copy(long offset, int length, OutputStream out) throws IOException {
                    out.write(invalid);
                }
            }, stop, false);
        }
        reject(new IndexTool.LocalRanges(target) {
            public void plan(long total, int ranges) throws IOException {
                throw new IOException("No savings");
            }
        }, stop, false);

        byte[] good = Files.readAllBytes(index.toPath());
        for (int pos : new int[] {0, 15, 16, 47, 48, 51}) {
            byte[] bad = good.clone();
            bad[pos] ^= 1;
            Files.write(index.toPath(), bad);
            reject(new IndexTool.LocalRanges(target), stop, false);
        }
        for (int length : new int[] {-1, 0, Integer.MAX_VALUE}) {
            byte[] bad = good.clone();
            ByteBuffer.wrap(bad).putInt(48, length);
            Files.write(index.toPath(), bad);
            reject(new IndexTool.LocalRanges(target), stop, false);
        }
        for (int size : new int[] {0, 48, good.length - 1, good.length + 1, good.length + 20}) {
            Files.write(index.toPath(), Arrays.copyOf(good, size));
            reject(new IndexTool.LocalRanges(target), stop, false);
        }
        Files.write(index.toPath(), good);
        Files.write(output.toPath(), new byte[] {42});
        try {
            ApkChunkIndex.apply(base, index, output, sha, target.length(), incompatible, () -> false);
            throw new AssertionError("Output was overwritten");
        } catch (IOException expected) {
            check(Arrays.equals(new byte[] {42}, Files.readAllBytes(output.toPath())));
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("sol-index-test-").toFile();
        try {
            new IndexTest(dir).exercise();
            System.out.println("PASS identity, offset shift, duplicate chunks, 192-request cap, "
                    + "single full range, cancellation, rejection, corrupt data, cleanup, overwrite");
        } finally {
            for (File f : dir.listFiles()) Files.delete(f.toPath());
            Files.delete(dir.toPath());
        }
    }
}
