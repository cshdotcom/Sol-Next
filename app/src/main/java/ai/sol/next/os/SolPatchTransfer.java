// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os;

import ai.sol.next.core.net.ApkChunkIndex;
import ai.sol.next.core.net.ApkDelta;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Shared by the ARM64 public client and the optional migration app. No identifiers or
 * hashes of local files are sent to the server. Callers must still verify APK signing
 * lineage, package, build and flags before passing the result to Android.
 */
public final class SolPatchTransfer {
    private static final String HOST = "https://dl.solnext.app/";
    private static final int BLOCK = 128 * 1024;
    private static final int FEED_MAX = 512 * 1024;
    private static final int INDEX_MAX = 16 * 1024 * 1024;

    public interface Listener {
        void progress(String phase, long bytes, long total);
        boolean cancelled();
    }

    private final Listener listener;
    private final byte[] buffer = new byte[BLOCK];
    private long planned, transferred;
    private String phase;
    private SolPatchTransfer(Listener listener) { this.listener = listener; }

    /** Optional helper uses only the official feed and does not need a user account. */
    public static File fetch(File base, int installedCode, File directory, Listener listener) throws IOException {
        SolPatchTransfer self = new SolPatchTransfer(listener);
        self.start("检查更新", 0);
        String raw = self.feed();
        try {
            JSONObject root = new JSONObject(raw);
            int code = root.getInt("versionCode");
            if (code <= installedCode) throw new IOException("当前已是最新版本");
            return self.build(base, installedCode, directory, root, code,
                root.getString("arm64Sha256"), root.getLong("arm64SizeBytes"), root.getString("arm64Url"));
        } catch (JSONException e) {
            throw new IOException("更新信息无效，请稍后重试", e);
        }
    }

    /** Keep the APK selection pinned to the exact public release accepted by the app. */
    public static File fetchPinned(File base, int installedCode, File directory, Listener listener,
            String feed, int version, String sha, long bytes, String url) throws IOException {
        try {
            return new SolPatchTransfer(listener).build(base, installedCode, directory,
                    new JSONObject(feed), version, sha, bytes, url);
        } catch (JSONException e) {
            throw new IOException("补丁信息无效", e);
        }
    }

    private void start(String stage, long total) {
        phase = stage;
        planned = total;
        transferred = 0;
        listener.progress(stage, 0, total);
    }

    private void checkActive() throws IOException {
        if (listener.cancelled() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("已暂停更新");
    }

    private static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("更新文件与公开版本不匹配");
    }

    private static String digest(JSONObject obj, String key) throws JSONException, IOException {
        String hash = obj.getString(key);
        check(hash.matches("[a-f0-9]{64}"));
        return hash;
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(64);
        for (byte b : bytes) result.append(Integer.toHexString(256 + (b & 255)), 1, 3);
        return result.toString();
    }

    private String hash(File base) throws IOException {
        MessageDigest md = sha256();
        try (InputStream in = new FileInputStream(base)) {
            for (int n; (n = in.read(buffer)) >= 0;) {
                checkActive();
                md.update(buffer, 0, n);
            }
        }
        return hex(md.digest());
    }

    private HttpURLConnection connect(String address) throws IOException {
        checkActive();
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("Cache-Control", "no-cache");
        return c;
    }

    private String feed() throws IOException {
        HttpURLConnection c = connect(HOST + "latest.json");
        try {
            check(c.getResponseCode() == 200);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream stream = c.getInputStream()) {
                for (int n; (n = stream.read(buffer)) >= 0;) {
                    checkActive();
                    check(data.size() + n <= FEED_MAX);
                    data.write(buffer, 0, n);
                }
            }
            return new String(data.toByteArray(), StandardCharsets.UTF_8);
        } finally { c.disconnect(); }
    }

    /** A failed stream can resume at the exact next byte, including inside an APK range. */
    private void read(String url, long offset, long count, long assetSize, OutputStream out) throws IOException {
        long pos = offset, end = offset + count;
        check(offset >= 0 && count > 0 && end > offset && end <= assetSize);
        for (int attempt = 0; pos < end; attempt++) {
            HttpURLConnection c = connect(url);
            try {
                boolean range = pos > 0 || end != assetSize;
                if (range) c.setRequestProperty("Range", "bytes=" + pos + "-" + (end - 1));
                int status = c.getResponseCode();
                check(status == (range ? 206 : 200));
                if (range) check(("bytes " + pos + "-" + (end - 1) + "/" + assetSize)
                        .equals(c.getHeaderField("Content-Range")));
                long length = c.getContentLengthLong();
                check(length == -1 || length == end - pos);
                try (InputStream stream = c.getInputStream()) {
                    while (pos < end) {
                        checkActive();
                        int n = stream.read(buffer, 0, (int)Math.min(end - pos, buffer.length));
                        if (n <= 0) throw new EOFException("下载中断");
                        out.write(buffer, 0, n);
                        pos += n;
                        transferred += n;
                        listener.progress(phase, transferred, planned);
                    }
                    check(stream.read() == -1);
                }
            } catch (IOException e) {
                checkActive();
                if (pos == end || attempt >= 1) throw e;
            } finally { c.disconnect(); }
        }
    }

    private void getSmall(JSONObject file, String suffix, long limit, File output, String label)
            throws JSONException, IOException {
        String name = file.getString("name");
        long bytes = file.getLong("size");
        check(bytes > 0 && bytes <= limit && name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,128}")
            && name.endsWith(suffix) && !name.contains(".."));
        String sha = digest(file, "sha256");
        start(label, bytes);
        try (OutputStream out = new FileOutputStream(output)) {
            read(HOST + "fast/" + name, 0, bytes, bytes, out);
        }
        check(output.length() == bytes && sha.equals(hash(output)));
    }

    private File build(File base, int installed, File dir, JSONObject root, int version,
            String sha, long size, String url) throws JSONException, IOException {
        checkActive();
        check("ai.sol.next".equals(root.getString("packageName")) && !root.getBoolean("draft")
                && !root.getBoolean("prerelease") && version > installed && installed > 0
                && version == root.getInt("versionCode") && sha.equals(digest(root, "arm64Sha256"))
                && size == root.getLong("arm64SizeBytes") && size >= 1000000 && size <= Integer.MAX_VALUE
                && url.equals(root.getString("arm64Url")) && url.startsWith(HOST)
                && url.substring(HOST.length()).matches("v[0-9.]+/Sol-Next-v[0-9.]+-build\\." + version + "-arm64\\.apk"));
        JSONObject cfg = root.optJSONObject("patchV1");
        if (cfg == null) throw new IOException("当前版本暂未提供补丁，可在应用内更新");
        check(base.isFile() && base.length() > 0 && (dir.isDirectory() || dir.mkdirs()));
        File tmp = new File(dir, "part.bin");
        File output = new File(dir, "rebuilt.apk");
        // Caller serializes work and supplies a private directory dedicated to this transfer.
        check(!tmp.exists() || tmp.delete());
        check(!output.exists() || output.delete());
        File[] orphaned = dir.listFiles((folder, name) -> name.startsWith("sn-index-") && name.endsWith(".partial"));
        if (orphaned != null) for (File part : orphaned) part.delete();
        if (dir.getUsableSpace() < size + 32L * 1024 * 1024)
            throw new IOException("空间不足，请清理存储后重试");
        boolean complete = false;
        try {
            start("检查本机版本", 0);
            JSONArray patches = cfg.optJSONArray("from");
            String baseSha = null;
            if (patches != null && patches.length() <= 128) {
                for (int i = 0; i < patches.length(); i++) {
                    JSONObject row = patches.getJSONObject(i);
                    if (installed != row.optInt("versionCode") || row.optLong("size") >= size
                            || row.optLong("size") + size + 16777216 > dir.getUsableSpace()) continue;
                    if (baseSha == null) baseSha = hash(base);
                    if (!baseSha.equals(digest(row, "baseSha256"))) continue;
                    getSmall(row, ".snd.gz", size - 1, tmp, "下载补丁");
                    listener.progress("合成安装包", transferred, planned);
                    ApkDelta.apply(base, tmp, output, baseSha, sha, digest(row, "sha256"), size,
                        listener::cancelled);
                    complete = true;
                    break;
                }
            }
            if (!complete) {
                getSmall(cfg.getJSONObject("index"), ".sidx", INDEX_MAX, tmp, "下载分块索引");
                long overhead = tmp.length();
                listener.progress("计算变化", overhead, 0);
                ApkChunkIndex.apply(base, tmp, output, sha, size, new ApkChunkIndex.RangeSource() {
                    @Override public void plan(long bytes, int requests) throws IOException {
                        check(bytes >= 0 && bytes <= size && requests >= 0 && requests <= 512);
                        phase = "下载变化部分";
                        planned = bytes + overhead;
                        listener.progress(phase, transferred, planned);
                    }
                    @Override public void copy(long offset, int length, OutputStream sink) throws IOException {
                        read(url, offset, length, size, sink);
                    }
                }, listener::cancelled);
            }
            checkActive();
            check(output.length() == size);
            listener.progress("校验更新", transferred, planned);
            complete = true;
            return output;
        } catch (IOException | RuntimeException e) {
            complete = false;
            throw e;
        } finally {
            tmp.delete();
            if (!complete) output.delete();
        }
    }
}
