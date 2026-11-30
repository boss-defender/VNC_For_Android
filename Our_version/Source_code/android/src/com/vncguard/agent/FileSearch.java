package com.vncguard.agent;

import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Fast file / folder / content search.
 *
 *  - Name search: case-insensitive substring over file and folder names.
 *  - Content search: streaming Boyer-Moore-Horspool over bytes (ASCII
 *    folding) with the first hit per file, its 1-based line number and a
 *    bounded snippet.
 *  - Iterative BFS with a visited set, so symlink loops and bind mounts
 *    cannot hang the phone; pseudo filesystems are skipped.
 *  - Bounded by result count, file count and a wall-clock deadline, so a
 *    search over /sdcard always returns.
 */
public final class FileSearch {
    private static final int MAX_RESULTS_HARD = 2000;
    private static final int MAX_FILES_HARD = 400000;
    private static final long DEADLINE_MS = 25000;
    private static final long MAX_CONTENT_BYTES = 8L * 1024 * 1024;
    private static final int READ_CHUNK = 64 * 1024;
    private static final int SNIPPET_MAX = 220;

    private FileSearch() {}

    public static JSONObject search(Context c, String root, String query, boolean content,
                                    int limit, boolean ignoreCase, int maxSize) {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        try {
            String q = query == null ? "" : query.trim();
            if (q.isEmpty()) throw new Exception("empty query");
            int max = Math.max(1, Math.min(MAX_RESULTS_HARD, limit <= 0 ? 300 : limit));
            boolean ci = ignoreCase;
            String needleStr = ci ? q.toLowerCase(Locale.ROOT) : q;
            boolean ascii = isAscii(needleStr);
            byte[] needle = ascii ? needleStr.getBytes("UTF-8") : null;
            int[] shift = needle == null ? null : buildShift(needle);
            long cap = maxSize > 0 ? Math.min(MAX_CONTENT_BYTES, maxSize) : MAX_CONTENT_BYTES;

            File start = resolveRoot(c, root);
            if (start == null || !start.exists()) throw new Exception("not found: " + root);
            if (!start.isDirectory()) throw new Exception("not a folder: " + start.getAbsolutePath());

            JSONArray results = new JSONArray();
            ArrayDeque<File> queue = new ArrayDeque<>();
            Set<String> seen = new HashSet<>();
            queue.add(start);
            int scanned = 0;
            int dirs = 0;
            boolean truncated = false;
            long deadline = started + DEADLINE_MS;

            while (!queue.isEmpty()) {
                if (results.length() >= max) {
                    truncated = true;
                    break;
                }
                if (scanned >= MAX_FILES_HARD || System.currentTimeMillis() > deadline) {
                    truncated = true;
                    break;
                }
                File dir = queue.poll();
                String canon = canonical(dir);
                if (canon == null || !seen.add(canon)) continue;
                dirs++;
                File[] kids;
                try {
                    kids = dir.listFiles();
                } catch (Exception e) {
                    continue;
                }
                if (kids == null) continue;
                Arrays.sort(kids, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
                for (File f : kids) {
                    if (results.length() >= max) {
                        truncated = true;
                        break;
                    }
                    String name = f.getName();
                    String cmp = ci ? name.toLowerCase(Locale.ROOT) : name;
                    boolean nameHit = cmp.contains(needleStr);
                    if (isDir(f)) {
                        if (skipDir(f)) continue;
                        if (nameHit) {
                            JSONObject r = entry(f, true, "name", 0, "");
                            results.put(r);
                        }
                        queue.add(f);
                    } else if (f.isFile()) {
                        scanned++;
                        if (nameHit) {
                            results.put(entry(f, false, "name", 0, ""));
                        } else if (content && f.length() <= cap) {
                            Hit hit = searchFile(f, needle, shift, needleStr, ascii, ci);
                            if (hit != null) {
                                results.put(entry(f, false, "content", hit.line, hit.snippet));
                            }
                        }
                    }
                }
            }

            out.put("ok", true);
            out.put("root", start.getAbsolutePath());
            out.put("query", q);
            out.put("results", results);
            out.put("count", results.length());
            out.put("dirs", dirs);
            out.put("files", scanned);
            out.put("truncated", truncated);
            out.put("elapsed_ms", System.currentTimeMillis() - started);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "search failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static JSONObject entry(File f, boolean dir, String kind, int line, String snippet) {
        JSONObject o = new JSONObject();
        try {
            o.put("path", f.getAbsolutePath());
            o.put("name", f.getName());
            o.put("dir", dir);
            o.put("size", dir ? 0 : f.length());
            o.put("mtime", f.lastModified());
            o.put("kind", kind);
            if (line > 0) o.put("line", line);
            if (snippet != null && !snippet.isEmpty()) o.put("snippet", snippet);
        } catch (Exception ignored) {}
        return o;
    }

    private static File resolveRoot(Context c, String root) {
        String r = root == null ? "" : root.trim();
        if (!r.isEmpty()) {
            try {
                return FileManager.resolve(c, r, false);
            } catch (Exception e) {
                return null;
            }
        }
        File ext = Environment.getExternalStorageDirectory();
        if (ext != null && ext.exists()) return ext;
        return FileManager.base(c);
    }

    /** Skip pseudo filesystems and unreadable system trees. */
    private static boolean skipDir(File f) {
        String p = f.getAbsolutePath();
        return p.equals("/proc") || p.startsWith("/proc/")
                || p.equals("/sys") || p.startsWith("/sys/")
                || p.equals("/dev") || p.startsWith("/dev/")
                || p.equals("/acct") || p.startsWith("/acct/")
                || p.equals("/config") || p.startsWith("/config/")
                || p.equals("/d") || p.startsWith("/d/")
                || p.equals("/vendor") || p.startsWith("/vendor/")
                || p.startsWith("/data/app") || p.startsWith("/data/data")
                || p.startsWith("/data/dalvik-cache") || p.startsWith("/data/system");
    }

    private static boolean isDir(File f) {
        try {
            if (isSymlink(f)) return false;      // never follow directory symlinks
            return f.isDirectory();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isSymlink(File f) {
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            return OsConstants.S_ISLNK(st.st_mode);
        } catch (Exception e) {
            return false;
        }
    }

    private static String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Exception e) {
            return f.getAbsolutePath();
        }
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) return false;
        }
        return true;
    }

    // ----------------------------------------------------------- content scan
    private static final class Hit {
        final int line;
        final String snippet;
        Hit(int line, String snippet) {
            this.line = line;
            this.snippet = snippet;
        }
    }

    /**
     * Stream the file in 64 KiB chunks with a (needle-1) byte overlap, so a
     * match spanning two chunks is still found. One match per file.
     */
    private static Hit searchFile(File f, byte[] needle, int[] shift, String needleStr,
                                  boolean ascii, boolean ci) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[READ_CHUNK];
            int carry = 0;
            int line = 1;
            byte[] first = null;
            long total = 0;
            while (true) {
                int n = in.read(buf, carry, buf.length - carry);
                if (n <= 0) break;
                int len = carry + n;
                total += n;
                if (first == null) {
                    first = Arrays.copyOf(buf, Math.min(len, 8192));
                    if (isBinary(first)) return null;
                }
                byte[] hay = buf;
                if (ci) hay = asciiLower(buf, len);
                int idx = ascii
                        ? indexOf(hay, len, needle, shift)
                        : indexOfString(new String(buf, 0, len, "UTF-8"), needleStr);
                if (idx >= 0) {
                    int lineNo = line + countNewlines(buf, idx);
                    return new Hit(lineNo, snippet(buf, len, idx));
                }
                carry = Math.max(0, Math.min(needle.length - 1, len));
                // Count newlines only in the part that will NOT be re-scanned
                // as the next chunk's carry, so line numbers stay exact.
                line += countNewlines(buf, len - carry);
                if (carry > 0) System.arraycopy(buf, len - carry, buf, 0, carry);
                if (total > MAX_CONTENT_BYTES) break;
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {}
        }
    }

    private static boolean isBinary(byte[] head) {
        for (byte b : head) if (b == 0) return true;
        return false;
    }

    private static int countNewlines(byte[] b, int end) {
        int n = 0;
        int lim = Math.min(end, b.length);
        for (int i = 0; i < lim; i++) if (b[i] == '\n') n++;
        return n;
    }

    private static String snippet(byte[] b, int len, int hit) {
        int start = Math.max(0, hit - 80);
        int end = Math.min(len, start + SNIPPET_MAX);
        String s = new String(b, start, end - start, java.nio.charset.StandardCharsets.UTF_8)
                .replaceAll("[\\x00-\\x08\\x0B-\\x1F\\x7F]", " ")
                .replace('\n', ' ').replace('\r', ' ');
        return (start > 0 ? "..." : "") + s.trim() + (end < len ? "..." : "");
    }

    private static int indexOfString(String text, String needle) {
        return text.toLowerCase(Locale.ROOT).indexOf(needle);
    }

    private static byte[] asciiLower(byte[] b, int len) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            byte v = b[i];
            out[i] = (v >= 'A' && v <= 'Z') ? (byte) (v + 32) : v;
        }
        return out;
    }

    /** Boyer-Moore-Horspool over a byte buffer. */
    private static int indexOf(byte[] hay, int len, byte[] pat, int[] shift) {
        int m = pat.length;
        if (m == 0 || len < m) return -1;
        int i = 0;
        while (i <= len - m) {
            int j = m - 1;
            while (j >= 0 && hay[i + j] == pat[j]) j--;
            if (j < 0) return i;
            i += shift[hay[i + m - 1] & 0xff];
        }
        return -1;
    }

    private static int[] buildShift(byte[] pat) {
        int[] shift = new int[256];
        Arrays.fill(shift, pat.length);
        for (int i = 0; i < pat.length - 1; i++) {
            shift[pat[i] & 0xff] = pat.length - 1 - i;
        }
        return shift;
    }
}
