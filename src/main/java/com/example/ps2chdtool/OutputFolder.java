package com.example.ps2chdtool;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Folder output SAF pilihan user. URI disimpan agar tetap dipakai antar sesi
 * selama izin persistable masih berlaku; jika izin dicabut, kembali otomatis.
 */
public final class OutputFolder {

    private static final String PREFS = "ps2chdtool_settings";
    private static final String KEY_TREE = "outputTreeUri";

    private static Uri memoryTree;

    private OutputFolder() {
    }

    public static void takeAndSave(Context context, Uri tree, Intent result) {
        memoryTree = tree;

        boolean persisted = false;
        try {
            int flags = result == null ? 0 : result.getFlags()
                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (flags == 0) {
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            }
            context.getContentResolver().takePersistableUriPermission(tree, flags);
            persisted = hasPersistedWrite(context, tree);
        } catch (Throwable ignored) {
            // Beberapa ROM menolak persistable grant. Tetap pakai memoryTree.
        }

        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (persisted) {
                prefs.edit().putString(KEY_TREE, tree.toString()).apply();
            } else {
                prefs.edit().remove(KEY_TREE).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Lupakan folder pilihan dan cabut izin persistable-nya. */
    public static void clearMemory(Context context) {
        Uri tree = memoryTree;
        memoryTree = null;
        try {
            if (context != null) {
                context.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().remove(KEY_TREE).apply();
                if (tree != null) {
                    int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    context.getContentResolver()
                            .releasePersistableUriPermission(tree, flags);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Hanya membersihkan memori; izin tersimpan tetap dipertahankan. */
    public static void clearMemoryOnly() {
        memoryTree = null;
    }

    public static Uri get(Context context) {
        if (memoryTree != null) {
            return memoryTree;
        }
        if (context == null) {
            return null;
        }
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_TREE, null);
            if (saved == null || saved.length() == 0) {
                return null;
            }
            Uri uri = Uri.parse(saved);
            if (hasPersistedWrite(context, uri)) {
                memoryTree = uri;
                return uri;
            }
            // Izin sudah tidak ada (dicabut / media dilepas): bersihkan.
            prefs.edit().remove(KEY_TREE).apply();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean hasPersistedWrite(Context context, Uri tree) {
        try {
            List<UriPermission> permissions =
                    context.getContentResolver().getPersistedUriPermissions();
            if (permissions == null) {
                return false;
            }
            for (UriPermission permission : permissions) {
                if (permission != null && tree.equals(permission.getUri())
                        && permission.isWritePermission()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Path relatif MediaStore yang aman untuk collection Downloads.
     * Android 10+ hanya mengizinkan top-level "Download" untuk collection ini,
     * jadi path seperti "PS2ISO" harus dipindahkan ke "Download/PS2ISO".
     */
    public static String mediaStoreRelativePath(String relativePath) {
        String path = relativePath == null ? "" : relativePath.trim().replace('\\', '/');
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.length() == 0) {
            return "Download";
        }
        if (path.equals("Download") || path.startsWith("Download/")) {
            return path;
        }
        return "Download/" + path;
    }

    /** Path relatif MediaStore untuk ISO di storage internal, misalnya Download/ADM. */
    public static String mediaRelativePath(Uri documentUri) {
        try {
            String docId = DocumentsContract.getDocumentId(documentUri);
            if (docId == null || !docId.startsWith("primary:")) {
                return null;
            }
            String path = docId.substring("primary:".length());
            int slash = path.lastIndexOf('/');
            if (slash <= 0) {
                return "Download";
            }
            String parent = path.substring(0, slash);
            return parent.length() == 0 ? "Download" : parent;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Cari subfolder (mis. DVD/CD) di dalam tree, buat bila belum ada.
     * Mengembalikan null bila provider tidak mendukung; pemanggil bisa pakai tree langsung.
     */
    public static Uri childDirectory(Context context, Uri tree, String name) {
        try {
            String treeDocId = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
            };
            Cursor cursor = context.getContentResolver().query(children, projection, null, null, null);
            if (cursor != null) {
                try {
                    while (cursor.moveToNext()) {
                        String displayName = cursor.getString(1);
                        String mime = cursor.getString(2);
                        if (name.equalsIgnoreCase(displayName)
                                && DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                            return DocumentsContract.buildDocumentUriUsingTree(
                                    tree, cursor.getString(0));
                        }
                    }
                } finally {
                    cursor.close();
                }
            }

            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId);
            return DocumentsContract.createDocument(
                    context.getContentResolver(), parent,
                    DocumentsContract.Document.MIME_TYPE_DIR, name);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Cari dokumen langsung di dalam tree berdasarkan nama. Null bila tidak ada. */
    public static Uri findChild(Context context, Uri tree, String name) {
        try {
            String treeDocId = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
            };
            Cursor cursor = context.getContentResolver().query(children, projection, null, null, null);
            if (cursor != null) {
                try {
                    while (cursor.moveToNext()) {
                        if (name.equals(cursor.getString(1))) {
                            return DocumentsContract.buildDocumentUriUsingTree(
                                    tree, cursor.getString(0));
                        }
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Cari dokumen di folder yang sama dengan `documentUri` berdasarkan nama.
     * Dipakai untuk mencari file .bin yang disebut di file .cue.
     */
    public static Uri findSibling(Context context, Uri documentUri, String name) {
        if (documentUri != null && "file".equals(documentUri.getScheme())
                && documentUri.getPath() != null && name != null) {
            try {
                File parent = new File(documentUri.getPath()).getParentFile();
                if (parent != null) {
                    File direct = new File(parent, name);
                    if (direct.isFile()) {
                        return Uri.fromFile(direct);
                    }
                    File flat = new File(parent, baseName(name));
                    if (flat.isFile()) {
                        return Uri.fromFile(flat);
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }
        String wanted = baseName(name);
        try {
            String docId = DocumentsContract.getDocumentId(documentUri);
            int slash = docId == null ? -1 : docId.lastIndexOf('/');
            String parentId = slash > 0 ? docId.substring(0, slash) : "";
            Uri tree = DocumentsContract.buildTreeDocumentUri(documentUri.getAuthority(), parentId);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
            };
            Cursor cursor = context.getContentResolver().query(
                    children, projection, null, null, null);
            if (cursor != null) {
                try {
                    while (cursor.moveToNext()) {
                        String display = cursor.getString(1);
                        if (display != null
                                && (display.equalsIgnoreCase(name)
                                || baseName(display).equalsIgnoreCase(wanted))) {
                            return DocumentsContract.buildDocumentUriUsingTree(
                                    tree, cursor.getString(0));
                        }
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) {
        }

        // MediaStore (file di /sdcard) tidak selalu mendukung DocumentsContract.
        // relative_path disimpan provider dengan trailing slash. Bila CUE menyebut
        // subfolder (mis. "sub/game.bin"), coba juga path subfolder tersebut.
        try {
            String relative = mediaRelativePath(documentUri);
            if (relative != null) {
                List<String> paths = new ArrayList<String>();
                addPathVariant(paths, relative);
                addPathVariant(paths, mediaStoreRelativePath(relative));
                String namePath = name == null ? "" : name.replace('\\', '/');
                int dirSlash = namePath.lastIndexOf('/');
                if (dirSlash > 0) {
                    String sub = namePath.substring(0, dirSlash);
                    addPathVariant(paths, relative + "/" + sub);
                    addPathVariant(paths, mediaStoreRelativePath(relative + "/" + sub));
                }

                StringBuilder selection = new StringBuilder("relative_path IN (");
                String[] args = new String[paths.size()];
                for (int i = 0; i < paths.size(); i++) {
                    selection.append(i == 0 ? "?" : ",?");
                    args[i] = paths.get(i);
                }
                selection.append(")");

                Uri[] collections = new Uri[]{
                        Uri.parse("content://media/external/downloads"),
                        Uri.parse("content://media/external/file")
                };
                for (Uri collection : collections) {
                    Cursor cursor = null;
                    try {
                        cursor = context.getContentResolver().query(
                                collection,
                                new String[]{"_id", "_display_name"},
                                selection.toString(),
                                args,
                                null);
                        if (cursor != null) {
                            while (cursor.moveToNext()) {
                                String display = cursor.getString(1);
                                if (display != null && wanted.equalsIgnoreCase(display)) {
                                    long id = cursor.getLong(0);
                                    return android.content.ContentUris.withAppendedId(
                                            collection, id);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (cursor != null) {
                            cursor.close();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void addPathVariant(List<String> paths, String base) {
        String path = base == null ? "" : base;
        if (!paths.contains(path)) {
            paths.add(path);
        }
        if (!path.endsWith("/")) {
            String withSlash = path + "/";
            if (!paths.contains(withSlash)) {
                paths.add(withSlash);
            }
        }
    }

    private static String baseName(String path) {
        if (path == null) {
            return "";
        }
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    public static Uri createDocument(Context context, Uri tree, String displayName)
            throws Exception {
        // DocumentsContract.createDocument() menerima URI DOKUMEN INDUK, bukan tree URI mentah.
        // AOSP generated URI kadang bisa langsung, tapi externalstorage MIUI menolaknya.
        List<Uri> parents = parentCandidates(tree);
        String[] mimes = new String[]{"application/octet-stream", null};
        StringBuilder errors = new StringBuilder();

        for (Uri parent : parents) {
            for (String mime : mimes) {
                try {
                    Uri uri = DocumentsContract.createDocument(
                            context.getContentResolver(), parent, mime, displayName);
                    if (uri != null) {
                        return uri;
                    }
                    appendError(errors, parent, mime, "URI kosong");
                } catch (Throwable t) {
                    appendError(errors, parent, mime, String.valueOf(t));
                }
            }
        }

        throw new IOException("Gagal membuat dokumen '" + displayName + "'. Detail: "
                + truncate(errors.toString(), 2000));
    }

    private static List<Uri> parentCandidates(Uri tree) {
        LinkedHashSet<Uri> result = new LinkedHashSet<Uri>();
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            if (docId != null) {
                // Ini yang paling benar untuk provider Android/externalstorage.
                result.add(DocumentsContract.buildDocumentUriUsingTree(tree, docId));

                Uri normalized = DocumentsContract.buildTreeDocumentUri(
                        tree.getAuthority(), docId);
                result.add(DocumentsContract.buildDocumentUriUsingTree(normalized, docId));
                result.add(DocumentsContract.buildDocumentUri(tree.getAuthority(), docId));
                result.add(normalized);
            }
        } catch (Throwable ignored) {
        }
        // Kompatibilitas dengan provider yang menerima tree URI langsung.
        result.add(tree);
        return new ArrayList<Uri>(result);
    }

    private static void appendError(StringBuilder errors, Uri parent, String mime, String error) {
        if (errors.length() >= 2000) {
            return;
        }
        errors.append("\n- parent=").append(parent)
                .append(" mime=").append(mime)
                .append(" -> ").append(error);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + " ...";
    }

    public static String describe(Context context, Uri tree) {
        try {
            return name(context, tree) + "  [" + tree + "]";
        } catch (Throwable t) {
            return String.valueOf(tree);
        }
    }

    public static String name(Context context, Uri uri) {
        if (uri != null && "file".equals(uri.getScheme())) {
            String path = uri.getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                String name = slash >= 0 ? path.substring(slash + 1) : path;
                if (name.length() > 0) {
                    return name;
                }
            }
        }
        try {
            String[] projection = new String[]{OpenableColumns.DISPLAY_NAME};
            Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (index >= 0) {
                            String value = cursor.getString(index);
                            if (value != null && value.length() > 0) {
                                return value;
                            }
                        }
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String id = null;
            try {
                id = DocumentsContract.getTreeDocumentId(uri);
            } catch (Throwable ignored) {
                id = DocumentsContract.getDocumentId(uri);
            }
            if (id != null && id.startsWith("primary:")) {
                return "/sdcard/" + id.substring("primary:".length());
            }
            if (id != null && id.startsWith("raw:")) {
                return id.substring("raw:".length());
            }
            return id == null ? String.valueOf(uri) : id;
        } catch (Throwable t) {
            return String.valueOf(uri);
        }
    }
}
