package com.example.ps2chdtool;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Menyalin ISO apa adanya ke struktur OPL: subfolder DVD/ atau CD/.
 * Tidak mengubah isi file; CHD tidak dipakai OPL USB.
 */
public final class IsoCopier {

    public interface Logger {
        void log(String message);
    }

    private static final long DVD_THRESHOLD = 700L * 1024L * 1024L;
    private static final long FAT32_LIMIT = 4L * 1024L * 1024L * 1024L;
    private static final long UL_CHUNK_SIZE = 1024L * 1024L * 1024L;

    private IsoCopier() {
    }

    /**
     * @param mediaType 0 otomatis, 1 CD, 2 DVD
     * @param renameOpl format GAMEID.Judul.iso
     * @param splitFat32 pecah file >=4GiB ke USBExtreme (ul.* + ul.cfg) untuk FAT32
     */
    public static Uri copy(Context context, Uri isoUri, Uri outputTree,
                           String mediaRelativePath, int mediaType,
                           boolean renameOpl, boolean splitFat32,
                           ChdConverter.CancelToken token, Logger logger)
            throws Exception {
        String displayName = ChdConverter.displayName(context, isoUri);
        if (displayName == null
                || !displayName.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IOException("Mode OPL hanya mendukung file .iso");
        }

        long total = ChdConverter.fileSize(context, isoUri);
        String spaceError = StorageGuard.checkDestinationSpace(context, total, outputTree);
        if (spaceError != null) {
            throw new IOException(spaceError);
        }
        boolean dvd = mediaType == 2
                || (mediaType == 0 && total > DVD_THRESHOLD);
        String sub = dvd ? "DVD" : "CD";

        String outName = displayName;
        if (renameOpl) {
            String gameId = IsoGameId.detect(context, isoUri);
            if (gameId != null) {
                outName = buildOplName(gameId, displayName);
                logger.log("Game ID: " + gameId);
            } else {
                logger.log("Game ID tidak ditemukan, nama asli dipakai.");
            }
        }

        logger.log("OPL: " + outName + " -> " + sub + "/");

        boolean shouldSplit = splitFat32 && total >= FAT32_LIMIT;
        if (total >= FAT32_LIMIT && !shouldSplit) {
            logger.log("PERINGATAN: ukuran >= 4 GiB. Jika tujuan FAT32, aktifkan Pecah >4GiB.");
        }
        if (shouldSplit) {
            if (outputTree == null) {
                throw new IOException("USBExtreme butuh folder tujuan yang dipilih (root USB). "
                        + "Tekan Ganti lalu pilih root flashdisk.");
            }
            String treeName = OutputFolder.name(context, outputTree);
            if ("DVD".equalsIgnoreCase(treeName) || "CD".equalsIgnoreCase(treeName)) {
                throw new IOException("USBExtreme harus ditulis ke root flashdisk, bukan folder "
                        + treeName + "/. Tekan Ganti lalu pilih root USB.");
            }
            Uri result = copyUsbExtreme(context, isoUri, outputTree, dvd, outName,
                    total, token, logger);
            logger.log("SELESAI OPL: " + outName + " tersimpan sebagai USBExtreme di root folder.");
            return result;
        }

        Uri parent;
        String relative = null;
        if (outputTree != null) {
            if (sub.equalsIgnoreCase(OutputFolder.name(context, outputTree))) {
                parent = outputTree;
                logger.log("Folder terpilih sudah bernama " + sub + "/.");
            } else {
                Uri child = OutputFolder.childDirectory(context, outputTree, sub);
                if (child == null) {
                    logger.log("Catatan: subfolder " + sub + "/ tidak bisa dibuat, memakai folder terpilih.");
                    parent = outputTree;
                } else {
                    logger.log("Subfolder OPL siap: " + sub + "/");
                    parent = child;
                }
            }
        } else {
            if (mediaRelativePath == null) {
                throw new IOException("Folder tujuan tidak diketahui");
            }
            parent = null;
            relative = mediaRelativePath.length() == 0 ? sub : mediaRelativePath + "/" + sub;
        }

        Uri dest = createOutput(context, parent, relative, outName, logger);
        try {
            copyStream(context, isoUri, dest, total, token, logger);
        } catch (Exception e) {
            deleteQuietly(context, dest, logger);
            throw e;
        }
        clearPending(context, dest);

        logger.log("SELESAI OPL: " + outName + " ada di " + sub + "/");
        return dest;
    }

    private static Uri createOutput(Context context, Uri parent, String relative,
                                    String displayName, Logger logger) throws Exception {
        if (parent != null) {
            return createDocument(context, parent, displayName, logger);
        }
        return createMediaOutput(context, relative, displayName, logger);
    }

    private static String buildOplName(String gameId, String displayName) {
        String title = displayName;
        int dot = title.lastIndexOf('.');
        if (dot > 0) {
            title = title.substring(0, dot);
        }
        String upper = title.toUpperCase(Locale.US);
        if (upper.startsWith(gameId)) {
            title = title.substring(gameId.length());
            if (title.startsWith(".")) {
                title = title.substring(1);
            }
        }
        title = title.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (title.length() > 32) {
            title = title.substring(0, 32).trim();
        }
        if (title.length() == 0) {
            title = "game";
        }
        return gameId + "." + title + ".iso";
    }

    /**
     * USBExtreme: pecah ISO menjadi part 1 GiB bernama ul.<CRC>.<GAMEID>.<XX>
     * di root folder terpilih, lalu perbarui ul.cfg.
     */
    private static Uri copyUsbExtreme(Context context, Uri source, Uri tree,
                                      boolean dvd, String outName, long total,
                                      ChdConverter.CancelToken token, Logger logger)
            throws Exception {
        String gameId = IsoGameId.detect(context, source);
        String title = outName;
        int dot = title.lastIndexOf('.');
        if (dot > 0) {
            title = title.substring(0, dot);
        }
        if (gameId != null) {
            String upper = title.toUpperCase(Locale.US);
            if (upper.startsWith(gameId)) {
                title = title.substring(gameId.length());
                if (title.startsWith(".") || title.startsWith("_")) {
                    title = title.substring(1);
                }
            }
        }
        String display = asciiTitle(title);
        String crc = OplCrc32.computeHex(display);
        if (gameId == null) {
            gameId = "UL_" + crc;
            logger.log("PERINGATAN: GAME ID tidak ditemukan, memakai " + gameId + ".");
        } else {
            logger.log("Game ID: " + gameId);
        }

        int chunkCount = (int) ((total + UL_CHUNK_SIZE - 1) / UL_CHUNK_SIZE);
        if (chunkCount < 1 || chunkCount > 255) {
            throw new IOException("Jumlah part USBExtreme tidak valid: " + chunkCount);
        }
        logger.log("USBExtreme: " + display + " (" + gameId + ", " + chunkCount
                + " part x 1 GiB)");

        java.util.List<Uri> parts = new java.util.ArrayList<Uri>();
        for (int i = 0; i < chunkCount; i++) {
            String partName = "ul." + crc + "." + gameId + "."
                    + String.format(Locale.US, "%02X", i);
            Uri existing = OutputFolder.findChild(context, tree, partName);
            if (existing != null) {
                deleteQuietly(context, existing, logger);
            }
            Uri dest = OutputFolder.createDocument(context, tree, partName);
            parts.add(dest);
        }

        InputStream rawIn = context.getContentResolver().openInputStream(source);
        if (rawIn == null) {
            throw new IOException("Gagal membuka ISO: " + source);
        }
        BufferedInputStream in = new BufferedInputStream(rawIn, 1024 * 1024);
        long remaining = total;
        long copiedTotal = 0;
        long started = System.currentTimeMillis();
        long nextReport = Transfer.interval(total);
        try {
            byte[] buf = new byte[1024 * 1024];
            for (int i = 0; i < chunkCount; i++) {
                Uri dest = parts.get(i);
                java.io.OutputStream rawOut =
                        context.getContentResolver().openOutputStream(dest, "w");
                if (rawOut == null) {
                    throw new IOException("Gagal membuka output part: " + dest);
                }
                BufferedOutputStream out = new BufferedOutputStream(rawOut, 1024 * 1024);
                long partRemaining = Math.min(UL_CHUNK_SIZE, remaining);
                try {
                    while (partRemaining > 0) {
                        if (token != null && token.isCancelled()) {
                            throw new ChdConverter.CancelledException(
                                    "Salin OPL dibatalkan oleh user.");
                        }
                        int want = (int) Math.min(buf.length, partRemaining);
                        int n = in.read(buf, 0, want);
                        if (n < 0) {
                            throw new IOException("ISO berakhir lebih awal saat memecah part");
                        }
                        out.write(buf, 0, n);
                        partRemaining -= n;
                        remaining -= n;
                        copiedTotal += n;
                        if (copiedTotal >= nextReport && total > 0) {
                            logger.log(Transfer.report("Copy ISO: ", copiedTotal, total, started));
                            nextReport = copiedTotal + Transfer.interval(total);
                        }
                    }
                    out.flush();
                } finally {
                    try { out.close(); } catch (Throwable ignored) {}
                }
                clearPending(context, dest);
                logger.log("Part " + i + "/" + (chunkCount - 1) + " selesai: "
                        + OutputFolder.name(context, dest));
            }
        } catch (Throwable t) {
            for (Uri uri : parts) {
                deleteQuietly(context, uri, logger);
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("Gagal memecah ISO: " + t, t);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }

        // Verifikasi total byte agar part yang terpotong tidak dicatat ke ul.cfg.
        if (total > 0 && copiedTotal != total) {
            for (Uri uri : parts) {
                deleteQuietly(context, uri, logger);
            }
            throw new IOException("Jumlah byte USBExtreme tersalin " + copiedTotal
                    + " != sumber " + total + "; dibatalkan.");
        }

        updateUlCfg(context, tree, display, gameId, chunkCount, dvd, logger);
        logger.log("Copy ISO selesai: " + copiedTotal + " byte dalam " + chunkCount + " part");
        return parts.get(parts.size() - 1);
    }

    private static String asciiTitle(String title) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < title.length() && sb.length() < 32; i++) {
            char c = title.charAt(i);
            if (c >= 32 && c < 127) {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String result = sb.toString().trim();
        return result.length() == 0 ? "game" : result;
    }

    private static void updateUlCfg(Context context, Uri tree, String display,
                                    String gameId, int chunkCount, boolean dvd,
                                    Logger logger) throws Exception {
        byte[] record = new byte[64];
        byte[] nameBytes = display.getBytes("US-ASCII");
        System.arraycopy(nameBytes, 0, record, 0, Math.min(nameBytes.length, 32));

        String idField = "ul." + gameId;
        byte[] idBytes = idField.getBytes("US-ASCII");
        System.arraycopy(idBytes, 0, record, 0x20, Math.min(idBytes.length, 15));

        record[0x2F] = (byte) chunkCount;
        record[0x30] = (byte) (dvd ? 0x14 : 0x12);
        record[0x35] = (byte) 0x08;

        Uri cfg = OutputFolder.findChild(context, tree, "ul.cfg");
        if (cfg == null) {
            cfg = OutputFolder.createDocument(context, tree, "ul.cfg");
            if (cfg == null) {
                throw new IOException("Gagal membuat ul.cfg");
            }
        }

        byte[] existing;
        try {
            existing = readAll(context, cfg);
        } catch (IOException e) {
            throw new IOException("ul.cfg ada tetapi tidak bisa dibaca ("
                    + e.getMessage() + "); dibatalkan agar tidak merusak data.");
        }
        java.io.ByteArrayOutputStream merged = new java.io.ByteArrayOutputStream();
        int offset = 0;
        while (offset + 64 <= existing.length) {
            boolean same = true;
            for (int i = 0; i < idField.length() && i < 15; i++) {
                if (existing[offset + 0x20 + i] != (byte) idField.charAt(i)) {
                    same = false;
                    break;
                }
            }
            if (!same) {
                merged.write(existing, offset, 64);
            }
            offset += 64;
        }
        merged.write(record);

        byte[] mergedBytes = merged.toByteArray();
        // "wt" memaksa truncate; "w" tidak selalu memotong file di sebagian provider,
        // sehingga record lama bisa tertinggal saat ul.cfg baru lebih pendek.
        java.io.OutputStream out;
        try {
            out = context.getContentResolver().openOutputStream(cfg, "wt");
        } catch (Throwable t) {
            out = null;
        }
        if (out == null) {
            throw new IOException("Gagal membuka ul.cfg untuk ditulis");
        }
        try {
            out.write(mergedBytes);
            out.flush();
        } catch (Throwable t) {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
            out = null;
            // Coba kembalikan isi lama agar ul.cfg tidak rusak separuh.
            restoreUlCfg(context, cfg, existing);
            throw new IOException("Gagal menulis ul.cfg; isi lama dicoba dipulihkan: " + t, t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        logger.log("ul.cfg diperbarui: " + display + " (" + chunkCount + " part)");
    }

    /** Tulis ulang isi ul.cfg lama setelah kegagalan tulis. Best effort. */
    private static void restoreUlCfg(Context context, Uri cfg, byte[] existing) {
        java.io.OutputStream out = null;
        try {
            out = context.getContentResolver().openOutputStream(cfg, "wt");
            if (out != null) {
                out.write(existing == null ? new byte[0] : existing);
                out.flush();
            }
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Baca seluruh isi file; gagal keras bila tidak terbaca atau terlalu besar. */
    private static byte[] readAll(Context context, Uri uri) throws IOException {
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new IOException("tidak bisa membuka " + uri);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 4 * 1024 * 1024) {
                    throw new IOException("file lebih dari 4 MiB");
                }
            }
            return out.toByteArray();
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    private static Uri createDocument(Context context, Uri parent, String displayName,
                                      Logger logger) throws Exception {
        Throwable lastError = null;
        String stem = displayName;
        String ext = "";
        int dot = displayName.lastIndexOf('.');
        if (dot > 0) {
            stem = displayName.substring(0, dot);
            ext = displayName.substring(dot);
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = attempt == 0 ? displayName : stem + "_" + attempt + ext;
            try {
                Uri uri = OutputFolder.createDocument(context, parent, candidate);
                if (uri != null) {
                    return uri;
                }
                lastError = new IOException("URI kosong untuk " + candidate);
            } catch (Throwable t) {
                lastError = t;
            }
        }
        throw new IOException("Gagal membuat file ISO di tujuan", lastError);
    }

    private static Uri createMediaOutput(Context context, String relative,
                                         String displayName, Logger logger)
            throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            throw new IOException("Output otomatis lewat MediaStore membutuhkan "
                    + "Android 10 (API 29) atau lebih baru. Pilih folder output dulu.");
        }
        String storePath = OutputFolder.mediaStoreRelativePath(relative);
        if (relative != null && !storePath.equals(relative)) {
            logger.log("MediaStore: output disesuaikan ke /sdcard/" + storePath);
        }
        Uri collection = Uri.parse("content://media/external/downloads");
        Throwable lastError = null;
        String stem = displayName;
        String ext = "";
        int dot = displayName.lastIndexOf('.');
        if (dot > 0) {
            stem = displayName.substring(0, dot);
            ext = displayName.substring(dot);
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = attempt == 0 ? displayName : stem + "_" + attempt + ext;
            String[] mimes = new String[]{OutputFolder.mimeFor(candidate),
                    "application/octet-stream"};
            for (String mime : mimes) {
                ContentValues values = new ContentValues();
                values.put("_display_name", candidate);
                values.put("mime_type", mime);
                values.put("relative_path", storePath);
                values.put("is_pending", 1);
                try {
                    Uri uri = context.getContentResolver().insert(collection, values);
                    if (uri == null) {
                        throw new IOException("MediaStore insert mengembalikan URI kosong");
                    }
                    logger.log("File OPL dibuat (MediaStore): " + storePath + "/" + candidate);
                    return uri;
                } catch (Throwable t) {
                    lastError = t;
                }
            }
        }
        throw new IOException("Gagal membuat file via MediaStore di " + storePath, lastError);
    }

    private static void copyStream(Context context, Uri source, Uri dest, long total,
                                   ChdConverter.CancelToken token, Logger logger)
            throws IOException {
        InputStream rawIn = context.getContentResolver().openInputStream(source);
        if (rawIn == null) {
            throw new IOException("Gagal membuka ISO: " + source);
        }
        java.io.OutputStream rawOut = context.getContentResolver().openOutputStream(dest, "w");
        if (rawOut == null) {
            try { rawIn.close(); } catch (Throwable ignored) {}
            throw new IOException("Gagal membuka output: " + dest);
        }
        BufferedInputStream in = new BufferedInputStream(rawIn, 1024 * 1024);
        BufferedOutputStream out = new BufferedOutputStream(rawOut, 1024 * 1024);
        long copied = 0;
        try {
            final ChdConverter.CancelToken t = token;
            final Logger l = logger;
            StreamCopy.Result r = StreamCopy.copy(in, out, new byte[1024 * 1024], total,
                    "Copy ISO: ",
                    new StreamCopy.Logger() {
                        @Override
                        public void log(String message) {
                            l.log(message);
                        }
                    },
                    new StreamCopy.Cancel() {
                        @Override
                        public boolean isCancelled() {
                            return t != null && t.isCancelled();
                        }
                    },
                    "Salin OPL dibatalkan oleh user.");
            copied = r.copied;
        } finally {
            try { out.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
        }

        if (copied == 0) {
            throw new IOException("File ISO kosong");
        }
        if (total > 0 && copied != total) {
            throw new IOException("Jumlah byte tersalin " + copied + " != sumber " + total);
        }
        logger.log("Copy ISO selesai: " + copied + " byte");
    }

    private static void clearPending(Context context, Uri uri) {
        try {
            ContentValues values = new ContentValues();
            values.put("is_pending", 0);
            context.getContentResolver().update(uri, values, null, null);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteQuietly(Context context, Uri uri, Logger logger) {
        try {
            if (uri == null) {
                return;
            }
            if (!android.provider.DocumentsContract.deleteDocument(
                    context.getContentResolver(), uri)) {
                context.getContentResolver().delete(uri, null, null);
            }
            logger.log("File OPL parsial dihapus: " + uri);
        } catch (Throwable t) {
            logger.log("WARNING: gagal hapus file parsial: " + t);
        }
    }
}
