package com.vncguard.agent;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Upload (controller -> app) and download (app -> controller) with resume.
 *
 * Upload: JSON file_put -> app replies offset -> binary T_FILE_UP chunks ->
 * app acks each chunk -> JSON file_end verifies size/hash.
 * Download: JSON file_get -> app replies tid/size -> binary T_FILE_DOWN chunks
 * with a 4-chunk window -> controller acks each chunk -> JSON file_done.
 */
public final class TransferManager {
    private static final int CHUNK = 256 * 1024;
    private static final int WINDOW = 4;

    private final Context app;
    private final Link link;
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "transfer");
        t.setDaemon(true);
        return t;
    });

    public TransferManager(Context c, Link link) {
        this.app = c.getApplicationContext();
        this.link = link;
    }

    private static final class Upload {
        String tid;
        File file;      // final destination
        File part;      // "<dest>.vncguard-part" while in flight
        RandomAccessFile raf;
        long size;
        long written;
        String sha;
        long last;
        final AtomicBoolean closed = new AtomicBoolean(false);
    }

    private static final class Download {
        String tid;
        File file;
        RandomAccessFile raf;
        long size;
        long start;
        long sent;
        long last;
        final AtomicLong sentChunks = new AtomicLong();
        final AtomicLong ackedChunks = new AtomicLong();
        final Semaphore window = new Semaphore(WINDOW);
        final AtomicBoolean canceled = new AtomicBoolean(false);
    }

    // ------------------------------------------------------------------ upload
    public JSONObject beginUpload(JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            String tid = args.optString("tid", UUID.randomUUID().toString());
            String path = args.getString("path");
            long size = args.optLong("size", -1);
            long offset = args.optLong("offset", -1);
            File f = FileManager.resolve(app, path, true);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) throw new Exception("cannot create folder");
            // Write to a side file and rename on success: a failed or
            // interrupted upload must never destroy the file already there,
            // and the partial file is what a resume continues from.
            File part = new File(parent, f.getName() + ".vncguard-part");
            RandomAccessFile raf = new RandomAccessFile(part, "rw");
            long start;
            if (offset < 0) start = raf.length();
            else start = Math.min(offset, raf.length());
            if (offset == 0) { raf.setLength(0); start = 0; }
            raf.seek(start);
            Upload u = new Upload();
            u.tid = tid;
            u.file = f;
            u.part = part;
            u.raf = raf;
            u.size = size;
            u.written = start;
            u.sha = args.optString("sha256", "");
            u.last = System.currentTimeMillis();
            Upload old = uploads.put(tid, u);
            if (old != null) closeUpload(old);
            out.put("tid", tid);
            out.put("offset", start);
            out.put("path", f.getAbsolutePath());
            out.put("ok", true);
        } catch (Exception e) {
            try { out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    public void onChunk(int type, byte[] payload) {
        if (type != Wire.T_FILE_UP || payload.length < 10) return;
        try {
            int tl = payload[0] & 0xff;
            if (payload.length < 1 + tl + 8) return;
            String tid = new String(payload, 1, tl, StandardCharsets.UTF_8);
            long offset = readLong(payload, 1 + tl);
            int dataOff = 1 + tl + 8;
            int dataLen = payload.length - dataOff;
            Upload u = uploads.get(tid);
            if (u == null) return;
            synchronized (u) {
                if (u.closed.get()) return;
                u.raf.seek(Math.max(0, offset));
                u.raf.write(payload, dataOff, dataLen);
                u.written = Math.max(u.written, offset + dataLen);
                u.last = System.currentTimeMillis();
            }
            JSONObject ack = new JSONObject();
            ack.put("t", "ack");
            ack.put("kind", "up");
            ack.put("tid", tid);
            ack.put("offset", offset + dataLen);
            link.sendJson(ack);
        } catch (Exception e) {
            Logx.w("Transfer", "upload chunk: " + e.getMessage());
        }
    }

    public JSONObject endUpload(String tid, JSONObject args) {
        JSONObject out = new JSONObject();
        Upload u = uploads.remove(tid);
        if (u == null) {
            try { out.put("error", "unknown transfer"); } catch (Exception ignored) {}
            return out;
        }
        try {
            synchronized (u) {
                u.raf.getFD().sync();
                u.raf.close();
                u.closed.set(true);
            }
            long size = u.part.length();
            String sha = FileManager.sha256(u.part);
            String want = args.optString("sha256", u.sha);
            if (want != null && !want.isEmpty() && !want.equalsIgnoreCase(sha)) {
                // Keep the destination untouched; drop the bad side file so a
                // retry starts from zero rather than resuming corrupt bytes.
                u.part.delete();
                out.put("ok", false);
                out.put("error", "sha256 mismatch");
                return out;
            }
            if (!u.part.renameTo(u.file)) {
                // renameTo does not always replace on every filesystem.
                if (u.file.exists() && !u.file.delete()) throw new Exception("cannot replace " + u.file.getName());
                if (!u.part.renameTo(u.file)) throw new Exception("cannot finalize upload");
            }
            out.put("ok", true);
            out.put("path", u.file.getAbsolutePath());
            out.put("size", u.file.length());
            out.put("sha256", sha);
        } catch (Exception e) {
            try { out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    // ---------------------------------------------------------------- download
    public JSONObject beginDownload(String id, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            String path = args.getString("path");
            long offset = args.optLong("offset", 0);
            File f = FileManager.resolve(app, path, false);
            if (!f.isFile()) throw new Exception("not a file");
            long size = f.length();
            if (offset < 0 || offset > size) offset = 0;
            String tid = id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            raf.seek(offset);
            Download d = new Download();
            d.tid = tid;
            d.file = f;
            d.raf = raf;
            d.size = size;
            d.start = offset;
            d.sent = offset;
            d.last = System.currentTimeMillis();
            Download old = downloads.put(tid, d);
            if (old != null) cancel(old);
            out.put("tid", tid);
            out.put("name", f.getName());
            out.put("path", f.getAbsolutePath());
            out.put("size", size);
            out.put("offset", offset);
            out.put("ok", true);
            pool.execute(() -> runDownload(d));
        } catch (Exception e) {
            try { out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    private void runDownload(Download d) {
        String err = null;
        try {
            byte[] buf = new byte[CHUNK];
            while (!d.canceled.get() && d.sent < d.size) {
                if (!d.window.tryAcquire(30, TimeUnit.SECONDS)) throw new Exception("ack timeout");
                if (d.canceled.get()) break;
                int want = (int) Math.min(buf.length, d.size - d.sent);
                int n = d.raf.read(buf, 0, want);
                if (n <= 0) break;
                byte[] tid = d.tid.getBytes(StandardCharsets.UTF_8);
                if (tid.length > 255) throw new Exception("transfer id too long");
                byte[] payload = new byte[1 + tid.length + 8 + n];
                payload[0] = (byte) tid.length;
                System.arraycopy(tid, 0, payload, 1, tid.length);
                writeLong(payload, 1 + tid.length, d.sent);
                System.arraycopy(buf, 0, payload, 1 + tid.length + 8, n);
                d.sentChunks.incrementAndGet();
                if (!link.send(Wire.T_FILE_DOWN, payload, false)) throw new Exception("link closed");
                d.sent += n;
                d.last = System.currentTimeMillis();
            }
            if (d.canceled.get()) {
                JSONObject o = new JSONObject();
                o.put("t", "file_error");
                o.put("tid", d.tid);
                o.put("error", "canceled");
                link.sendJson(o);
            } else {
                JSONObject done = new JSONObject();
                done.put("t", "file_done");
                done.put("tid", d.tid);
                done.put("size", d.size);
                done.put("path", d.file.getAbsolutePath());
                link.sendJson(done);
            }
        } catch (Exception e) {
            err = e.getMessage();
            Logx.w("Transfer", "download " + d.tid + ": " + err);
            try {
                JSONObject o = new JSONObject();
                o.put("t", "file_error");
                o.put("tid", d.tid);
                o.put("error", err == null ? "error" : err);
                link.sendJson(o);
            } catch (Exception ignored) {}
        } finally {
            downloads.remove(d.tid, d);
            try { d.raf.close(); } catch (Exception ignored) {}
        }
    }

    public void onAck(JSONObject o) {
        String kind = o.optString("kind");
        String tid = o.optString("tid");
        if (!"down".equals(kind)) return;
        Download d = downloads.get(tid);
        if (d == null) return;
        long n = d.ackedChunks.incrementAndGet();
        if (n <= d.sentChunks.get()) d.window.release();
        d.last = System.currentTimeMillis();
    }

    public boolean onJson(JSONObject o) {
        String t = o.optString("t");
        if ("ack".equals(t)) { onAck(o); return true; }
        return false;
    }

    public void cancel(String tid) {
        Upload u = uploads.remove(tid);
        if (u != null) {
            closeUpload(u);
            if (u.part != null) u.part.delete();
        }
        Download d = downloads.remove(tid);
        if (d != null) cancel(d);
    }

    public void cancelAll() {
        for (Upload u : uploads.values()) closeUpload(u);
        uploads.clear();
        for (Download d : downloads.values()) cancel(d);
        downloads.clear();
    }

    private void closeUpload(Upload u) {
        if (u == null || !u.closed.compareAndSet(false, true)) return;
        try { u.raf.close(); } catch (Exception ignored) {}
    }

    private void cancel(Download d) {
        d.canceled.set(true);
        d.window.release(WINDOW);
        try { d.raf.close(); } catch (Exception ignored) {}
    }

    public void shutdown() {
        cancelAll();
        pool.shutdownNow();
    }

    private static long readLong(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[off + i] & 0xffL);
        return v;
    }

    private static void writeLong(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) (v >>> (56 - 8 * i));
    }
}
