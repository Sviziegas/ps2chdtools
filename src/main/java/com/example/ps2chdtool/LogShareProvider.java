package com.example.ps2chdtool;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Provider minimal untuk membagikan file log lewat ACTION_SEND tanpa
 * menambahkan dependensi AndroidX/FileProvider.
 */
public class LogShareProvider extends ContentProvider {

    public static final String AUTHORITY = "com.example.ps2chdtool.logs";
    public static final String FILE_NAME = "ps2chdtool.log";
    public static final Uri CONTENT_URI =
            Uri.parse("content://" + AUTHORITY + "/" + FILE_NAME);

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = logFile();
        MatrixCursor cursor = new MatrixCursor(new String[]{
                OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        if (file != null && file.exists()) {
            cursor.addRow(new Object[]{FILE_NAME, file.length()});
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "text/plain";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = logFile();
        if (file == null || !file.exists()) {
            throw new FileNotFoundException("Log belum tersedia");
        }
        if (mode != null && mode.contains("w")) {
            throw new FileNotFoundException("Log hanya bisa dibaca");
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

    private File logFile() {
        return getContext() == null ? null : new File(getContext().getFilesDir(), FILE_NAME);
    }
}
