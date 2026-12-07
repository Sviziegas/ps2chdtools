package com.example.ps2chdtool;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Provider read-only untuk file hasil yang ditulis lewat path filesystem
 * (bukan MediaStore/SAF). Dipakai sebagai cadangan agar file hasil tetap
 * bisa dibuka lewat content:// tanpa FileUriExposedException.
 */
public class OutputShareProvider extends ContentProvider {

    public static final String AUTHORITY = "com.example.ps2chdtool.outputs";

    public static Uri uriFor(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("file")
                .appendQueryParameter("path", file.getAbsolutePath())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = resolve(uri);
        MatrixCursor cursor = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        if (file != null && file.isFile()) {
            cursor.addRow(new Object[]{file.getName(), file.length()});
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        File file = resolve(uri);
        return file == null ? "*/*" : mimeFor(file.getName());
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && mode.contains("w")) {
            throw new FileNotFoundException("File hasil hanya bisa dibaca");
        }
        File file = resolve(uri);
        if (file == null || !file.isFile()) {
            throw new FileNotFoundException("File hasil tidak ditemukan");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    private File resolve(Uri uri) {
        if (uri == null || getContext() == null) {
            return null;
        }
        String path = uri.getQueryParameter("path");
        if (path == null || path.length() == 0) {
            return null;
        }
        try {
            File file = new File(path).getCanonicalFile();
            return isAllowed(file) ? file : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Batasi ke storage bersama dan folder aplikasi agar tidak jadi celah baca. */
    private boolean isAllowed(File file) {
        if (file == null) {
            return false;
        }
        try {
            String path = file.getCanonicalPath();
            File external = Environment.getExternalStorageDirectory();
            if (external != null && isUnder(path, external.getCanonicalPath())) {
                return true;
            }
            // Media lepas/SD card biasanya di bawah /storage/<uuid>.
            if (path.startsWith("/storage/")) {
                return true;
            }
            if (getContext() != null) {
                if (isUnder(path, getContext().getFilesDir().getCanonicalPath())
                        || isUnder(path, getContext().getCacheDir().getCanonicalPath())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isUnder(String path, String root) {
        if (path == null || root == null) {
            return false;
        }
        return path.equals(root) || path.startsWith(root.endsWith("/") ? root : root + "/");
    }

    static String mimeFor(String name) {
        return OutputFolder.mimeFor(name);
    }
}
