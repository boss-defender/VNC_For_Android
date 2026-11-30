package com.vncguard.agent;

import android.content.Context;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Safe-ish file operations for the controller. */
public final class FileManager {
    private FileManager() {}

    public static File base(Context c) {
        File f = c.getExternalFilesDir(null);
        if (f == null) f = c.getFilesDir();
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File resolve(Context c, String path, boolean forWrite) throws IOException {
        if (path == null || path.trim().isEmpty() || "~".equals(path.trim())) return base(c);
        String p = path.trim();
        if (p.startsWith("~/")) p = Environment.getExternalStorageDirectory().getAbsolutePath() + p.substring(1);
        File f;
        if (p.startsWith("/")) {
            f = new File(p);
        } else {
            f = new File(base(c), p);
        }
        String canonical = f.getCanonicalPath();
        if (!p.startsWith("/")) {
            String root = base(c).getCanonicalPath();
            if (!canonical.equals(root) && !canonical.startsWith(root + File.separator)) {
                throw new IOException("path escapes the app folder");
            }
        }
        if (forWrite && f.getParentFile() != null && !f.getParentFile().exists()) {
            // caller may create parents explicitly
        }
        return f;
    }

    public static JSONObject stat(Context c, String path) {
        JSONObject o = new JSONObject();
        try {
            File f = resolve(c, path, false);
            o.put("path", f.getAbsolutePath());
            o.put("name", f.getName());
            o.put("exists", f.exists());
            o.put("dir", f.isDirectory());
            o.put("file", f.isFile());
            o.put("size", f.isFile() ? f.length() : 0);
            o.put("mtime", f.lastModified());
            o.put("readable", f.canRead());
            o.put("writable", f.canWrite());
            o.put("link", isSymlink(f));
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject list(Context c, String path, int limit) {
        JSONObject o = new JSONObject();
        try {
            File dir = resolve(c, path, false);
            if (!dir.exists()) throw new IOException("not found");
            if (!dir.isDirectory()) throw new IOException("not a directory");
            File[] files = dir.listFiles();
            if (files == null) files = new File[0];
            Arrays.sort(files, Comparator.comparing(f -> f.getName().toLowerCase()));
            JSONArray a = new JSONArray();
            int n = 0;
            for (File f : files) {
                if (n++ >= Math.max(1, Math.min(limit, 5000))) break;
                JSONObject e = new JSONObject();
                e.put("name", f.getName());
                e.put("path", f.getAbsolutePath());
                e.put("dir", f.isDirectory());
                e.put("size", f.isFile() ? f.length() : 0);
                e.put("mtime", f.lastModified());
                e.put("readable", f.canRead());
                e.put("writable", f.canWrite());
                e.put("link", isSymlink(f));
                a.put(e);
            }
            o.put("path", dir.getAbsolutePath());
            o.put("parent", dir.getParent());
            o.put("entries", a);
            o.put("count", a.length());
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static byte[] read(Context c, String path, long offset, int length) throws IOException {
        File f = resolve(c, path, false);
        if (!f.isFile()) throw new IOException("not a file");
        if (offset < 0) offset = 0;
        long size = f.length();
        if (offset > size) offset = size;
        int want = (int) Math.min(Math.max(0, length), size - offset);
        byte[] out = new byte[want];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(offset);
            raf.readFully(out);
        }
        return out;
    }

    public static void writeChunk(Context c, String path, long offset, byte[] data) throws IOException {
        File f = resolve(c, path, true);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("cannot create folder");
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.seek(Math.max(0, offset));
            raf.write(data);
        }
    }

    /**
     * Zip a folder into the app's external files dir so the controller can
     * download it as one stream.  Level 1 keeps it fast; entries preserve
     * the relative tree and empty directories.
     */
    public static JSONObject zip(Context c, String path, String dest) {
        JSONObject o = new JSONObject();
        try {
            File src = resolve(c, path, false);
            if (!src.isDirectory()) throw new IOException("not a folder");
            File baseDir = c.getExternalFilesDir(null);
            if (baseDir == null) baseDir = c.getCacheDir();
            File outDir = new File(baseDir, "zips");
            if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("cannot create zip folder");
            String base = src.getName().replaceAll("[^A-Za-z0-9._-]+", "_");
            if (base.isEmpty()) base = "folder";
            File out = (dest != null && !dest.trim().isEmpty())
                    ? resolve(c, dest, true)
                    : new File(outDir, base + "-" + System.currentTimeMillis() + ".zip");
            File parent = out.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("cannot create zip folder");
            }
            int[] counts = new int[]{0, 0};       // files, dirs
            long[] raw = new long[]{0};
            Set<String> seen = new HashSet<>();
            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(out), 1 << 16))) {
                zos.setLevel(1);
                addZipTree(zos, src, "", seen, counts, raw);
            }
            o.put("ok", true);
            o.put("path", out.getAbsolutePath());
            o.put("size", out.length());
            o.put("files", counts[0]);
            o.put("dirs", counts[1]);
            o.put("raw_size", raw[0]);
            o.put("source", src.getAbsolutePath());
            o.put("name", base + ".zip");
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", e.getMessage() == null ? "zip failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return o;
    }

    private static void addZipTree(ZipOutputStream zos, File dir, String rel,
                                   Set<String> seen, int[] counts, long[] raw)
            throws IOException {
        String canon = dir.getCanonicalPath();
        if (!seen.add(canon)) return;             // symlink loop guard
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, Comparator.comparing(File::getName));
        for (File k : kids) {
            String name = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
            if (k.isDirectory()) {
                ZipEntry e = new ZipEntry(name + "/");
                e.setTime(k.lastModified());
                zos.putNextEntry(e);
                zos.closeEntry();
                counts[1]++;
                addZipTree(zos, k, name, seen, counts, raw);
            } else if (k.isFile()) {
                ZipEntry e = new ZipEntry(name);
                e.setTime(k.lastModified());
                zos.putNextEntry(e);
                try (BufferedInputStream in =
                             new BufferedInputStream(new FileInputStream(k), 1 << 16)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
                counts[0]++;
                raw[0] += k.length();
            }
        }
    }

    public static JSONObject mkdirs(Context c, String path) {
        JSONObject o = new JSONObject();
        try {
            File f = resolve(c, path, true);
            boolean ok = f.exists() || f.mkdirs();
            o.put("ok", ok);
            o.put("path", f.getAbsolutePath());
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject delete(Context c, String path, boolean recursive, boolean confirm) {
        JSONObject o = new JSONObject();
        try {
            File f = resolve(c, path, true);
            String abs = f.getAbsolutePath();
            if (isProtected(abs) && !confirm) throw new IOException("protected path; pass confirm=true");
            boolean ok = deleteRecursive(f, recursive);
            o.put("ok", ok);
            o.put("path", abs);
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static boolean deleteRecursive(File f, boolean recursive) throws IOException {
        if (!f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null && kids.length > 0 && !recursive) throw new IOException("directory is not empty");
            if (kids != null) for (File k : kids) deleteRecursive(k, true);
        }
        if (!f.delete()) throw new IOException("cannot delete " + f);
        return true;
    }

    public static JSONObject rename(Context c, String from, String to) {
        JSONObject o = new JSONObject();
        try {
            File a = resolve(c, from, true);
            File b = resolve(c, to, true);
            File parent = b.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            boolean ok = a.renameTo(b);
            o.put("ok", ok);
            o.put("from", a.getAbsolutePath());
            o.put("to", b.getAbsolutePath());
        } catch (Exception e) {
            try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static String sha256(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return Crypto.hex(md.digest());
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    public static boolean isProtected(String abs) {
        String p = abs == null ? "" : abs;
        return p.equals("/") || p.equals("/system") || p.equals("/data") || p.equals("/vendor")
                || p.equals("/proc") || p.equals("/sys") || p.equals("/dev") || p.equals("/sdcard")
                || p.equals("/storage") || p.equals("/storage/emulated") || p.equals("/storage/emulated/0")
                || p.startsWith("/data/app") || p.startsWith("/data/data") || p.startsWith("/system/");
    }

    public static boolean isSymlink(File f) {
        try {
            File parent = f.getParentFile();
            if (parent == null) return false;
            File inCanonical = new File(parent.getCanonicalFile(), f.getName());
            return !inCanonical.getCanonicalFile().equals(inCanonical.getAbsoluteFile());
        } catch (Exception e) {
            return false;
        }
    }

    public static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double v = bytes;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(java.util.Locale.US, "%.1f %s", v, u[i]);
    }

    public static List<File> roots(Context c) {
        List<File> out = new ArrayList<>();
        out.add(base(c));
        File ext = Environment.getExternalStorageDirectory();
        if (ext != null) out.add(ext);
        out.add(new File("/"));
        return out;
    }
}
