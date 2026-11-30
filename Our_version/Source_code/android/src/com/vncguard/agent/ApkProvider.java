package com.vncguard.agent;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Minimal read-only file provider for APKs (no AndroidX needed). */
public final class ApkProvider extends ContentProvider {
    public static final String AUTHORITY = "com.vncguard.agent.files";
    private static final String DIR = "apk";

    public static Uri uriFor(Context c, File f) {
        File dir = new File(c.getCacheDir(), DIR);
        if (!dir.exists()) dir.mkdirs();
        return Uri.parse("content://" + AUTHORITY + "/" + DIR + "/" + Uri.encode(f.getName()));
    }

    private File fileFor(Uri uri) throws FileNotFoundException {
        if (uri == null || uri.getPathSegments() == null || uri.getPathSegments().size() < 2) {
            throw new FileNotFoundException("bad uri");
        }
        if (!DIR.equals(uri.getPathSegments().get(0))) throw new FileNotFoundException("bad uri");
        String name = uri.getPathSegments().get(1);
        if (name.contains("/") || name.contains("..")) throw new FileNotFoundException("bad name");
        File dir = new File(getContext().getCacheDir(), DIR);
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                throw new FileNotFoundException("escape");
            }
        } catch (Exception e) {
            throw new FileNotFoundException("bad path");
        }
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.equals("r")) throw new FileNotFoundException("read only");
        File f = fileFor(uri);
        if (!f.isFile()) throw new FileNotFoundException("not found");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        try {
            File f = fileFor(uri);
            if (f.isFile()) c.addRow(new Object[]{f.getName(), f.length()});
        } catch (Exception ignored) {}
        return c;
    }

    @Override public String getType(Uri uri) { return "application/vnd.android.package-archive"; }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
