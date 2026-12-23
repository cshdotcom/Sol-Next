/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
import ai.sol.next.core.net.ApkChunkIndex;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;

/** Offline publisher and verifier, using exactly the Android reconstruction code. */
public final class IndexTool {
    static String sha(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[128 * 1024];
            for (int n; (n = in.read(bytes)) >= 0;) md.update(bytes, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format("%02x", b & 255));
        return hex.toString();
    }

    static void make(File target, File index) throws Exception {
        String sha = sha(target);
        try (OutputStream out = new BufferedOutputStream(
                Files.newOutputStream(index.toPath(), StandardOpenOption.CREATE_NEW))) {
            ApkChunkIndex.writeIndex(target, sha, out);
        }
        System.out.printf("{\"target_sha256\":\"%s\",\"target_bytes\":%d,"
                        + "\"index_sha256\":\"%s\",\"index_bytes\":%d}%n",
                sha, target.length(), sha(index), index.length());
    }

    static class LocalRanges implements ApkChunkIndex.RangeSource {
        private final File target;
        long planned, copied;
        int requests, calls;
        long previousEnd = -1;

        LocalRanges(File target) { this.target = target; }

        @Override public void plan(long bytes, int requests) throws IOException {
            if (bytes < 0 || bytes > target.length() || requests > 192 || requests < 0)
                throw new IOException("Invalid plan");
            planned = bytes;
            this.requests = requests;
        }

        @Override public void copy(long offset, int length, OutputStream out) throws IOException {
            if (offset <= previousEnd || length <= 0 || offset + length > target.length())
                throw new IOException("Invalid range");
            previousEnd = offset + length;
            byte[] bytes = new byte[128 * 1024];
            try (RandomAccessFile file = new RandomAccessFile(target, "r")) {
                file.seek(offset);
                for (int left = length; left > 0;) {
                    int n = Math.min(bytes.length, left);
                    file.readFully(bytes, 0, n);
                    out.write(bytes, 0, n);
                    left -= n;
                }
            }
            copied += length;
            calls++;
        }
    }

    private static class PlanOnly extends IOException {
        private static final long serialVersionUID = 1L;
    }

    static void plan(File base, File target, File index) throws Exception {
        String hash = sha(target);
        File tmp = Files.createTempDirectory("solnext-index-plan-").toFile();
        File output = new File(tmp, "unused.apk");
        try {
            ApkChunkIndex.apply(base, index, output, hash, target.length(), new LocalRanges(target) {
                @Override public void plan(long bytes, int requests) throws IOException {
                    super.plan(bytes, requests);
                    System.out.printf("{\"plan_only\":true,\"target_sha256\":\"%s\",\"target_bytes\":%d,"
                                    + "\"index_bytes\":%d,\"requested_bytes\":%d,\"requests\":%d,"
                                    + "\"total_download_bytes\":%d}%n", hash, target.length(),
                            index.length(), bytes, requests, index.length() + bytes);
                    throw new PlanOnly();
                }
            }, () -> false);
            throw new IOException("No plan received");
        } catch (PlanOnly expected) {
            // Stopped before transfer and reconstruction.
        } finally {
            Files.deleteIfExists(output.toPath());
            Files.delete(tmp.toPath());
        }
    }

    static void verify(File base, File target, File index) throws Exception {
        String hash = sha(target);
        File tmp = Files.createTempDirectory("solnext-index-").toFile();
        File restored = new File(tmp, "verified.apk");
        try {
            LocalRanges ranges = new LocalRanges(target);
            ApkChunkIndex.apply(base, index, restored, hash, target.length(), ranges, () -> false);
            if (ranges.calls != ranges.requests || ranges.planned != ranges.copied ||
                    !hash.equals(sha(restored))) throw new IOException("Verification failed");
            System.out.printf("{\"verified\":true,\"target_sha256\":\"%s\",\"target_bytes\":%d,"
                            + "\"index_bytes\":%d,\"requested_bytes\":%d,\"requests\":%d,"
                            + "\"total_download_bytes\":%d}%n",
                    hash, target.length(), index.length(), ranges.copied, ranges.calls,
                    index.length() + ranges.copied);
        } finally {
            Files.deleteIfExists(restored.toPath());
            Files.delete(tmp.toPath());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("make")) {
            make(new File(args[1]), new File(args[2]));
        } else if (args.length == 4 && args[0].equals("plan")) {
            plan(new File(args[1]), new File(args[2]), new File(args[3]));
        } else if (args.length == 4 && args[0].equals("verify")) {
            verify(new File(args[1]), new File(args[2]), new File(args[3]));
        } else {
            throw new IllegalArgumentException("make NEW.apk NEW.idx | plan|verify OLD.apk NEW.apk NEW.idx");
        }
    }
}
