// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.net;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

public final class ApkDeltaTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private File old, patch, output;
    private final byte[] source = new byte[650_000];
    private byte[] target;
    private String oldHash, targetHash, patchHash;

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Before public void buildFixture() throws Exception {
        old = folder.newFile("base.apk");
        patch = folder.newFile("delta.gz");
        output = new File(folder.getRoot(), "rebuilt.apk");
        new Random(1063).nextBytes(source);
        Files.write(old.toPath(), source);
        target = Arrays.copyOf(source, source.length + 1);
        target[source.length] = 97;
        oldHash = sha(source);
        targetHash = sha(target);
        // Construct the wire format without the encoder to detect incompatible decoder changes.
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(patch.toPath())))) {
            out.writeBytes("SNDELTA1");
            out.writeLong(source.length);
            out.writeLong(target.length);
            out.write(HexFormat.of().parseHex(oldHash));
            out.write(HexFormat.of().parseHex(targetHash));
            out.writeByte(1);
            out.writeLong(0);
            out.writeInt(source.length);
            out.writeByte(2);
            out.writeInt(1);
            out.writeByte(97);
            out.writeByte(0);
        }
        patchHash = sha(Files.readAllBytes(patch.toPath()));
    }

    private void apply(BooleanSupplier cancelled) throws IOException {
        ApkDelta.apply(old, patch, output, oldHash, targetHash, patchHash, target.length, cancelled);
    }

    @Test public void validPatchRebuildsExactBytesWithoutOverwriting() throws Exception {
        apply(() -> false);
        assertArrayEquals(target, Files.readAllBytes(output.toPath()));
        Files.write(output.toPath(), new byte[]{9});
        assertThrows(IOException.class, () -> apply(() -> false));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(output.toPath()));
        assertArrayEquals(source, Files.readAllBytes(old.toPath()));
    }

    @Test public void cancellationBeforeAndDuringCopyLeavesNoFile() throws Exception {
        assertThrows(InterruptedIOException.class, () -> apply(() -> true));
        assertFalse(output.exists());
        assertThrows(InterruptedIOException.class, () -> apply(() -> output.length() > 0));
        assertFalse(output.exists());
        apply(() -> false);
        assertArrayEquals(target, Files.readAllBytes(output.toPath()));
    }

    @Test public void wrongOrOutOfRangeTargetSizeNeverSucceeds() {
        for (long size : new long[]{-1, 0, target.length - 1, target.length + 1, Long.MAX_VALUE}) {
            assertThrows(IOException.class, () ->
                ApkDelta.apply(old, patch, output, oldHash, targetHash, patchHash, size, () -> false));
            assertFalse(output.exists());
        }
    }

    @Test public void ignoresUntrustedHashesEvenWhenHeaderIsSelfConsistent() {
        for (int i = 0; i < 3; i++) {
            String[] values = {oldHash, targetHash, patchHash};
            values[i] = "0".repeat(64);
            assertThrows(IOException.class, () ->
                ApkDelta.apply(old, patch, output, values[0], values[1], values[2], target.length, () -> false));
            assertFalse(output.exists());
        }
    }

    @Test public void rejectsTrailingBytesEvenIfTheirDigestMatches() throws Exception {
        byte[] bytes = Files.readAllBytes(patch.toPath());
        byte[] extended = Arrays.copyOf(bytes, bytes.length + 1);
        Files.write(patch.toPath(), extended);
        patchHash = sha(extended);
        assertThrows(IOException.class, () -> apply(() -> false));
        assertFalse(output.exists());
    }
}
