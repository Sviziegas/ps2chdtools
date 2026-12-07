package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Menyalin file CHD ke lokasi pilihan user lewat SAF (termasuk OTG). */
public final class ChdExporter {

    public interface Logger {
        void log(String message);
    }

    private ChdExporter() {
    }

    public static void copy(Context context, File source, Uri dest, Logger logger)
            throws IOException {
        copy(context, source, dest, logger, null);
    }

    public static void copy(Context context, File source, Uri dest, Logger logger,
                            ChdConverter.CancelToken token)
            throws IOException {
        if (source == null || !source.exists()) {
            throw new IOException("File CHD sumber tidak ditemukan");
        }
        long total = source.length();
        logger.log("Menyalin CHD: " + source.getAbsolutePath());
        logger.log("Tujuan: " + dest);
        logger.log("Ukuran: " + total + " byte (" + (total / (1024L * 1024L)) + " MiB)");

        InputStream rawIn = new FileInputStream(source);
        OutputStream rawOut = context.getContentResolver().openOutputStream(dest, "w");
        if (rawOut == null) {
            rawIn.close();
            throw new IOException("Gagal membuka output URI: " + dest);
        }

        BufferedInputStream in = new BufferedInputStream(rawIn, 1024 * 1024);
        BufferedOutputStream out = new BufferedOutputStream(rawOut, 1024 * 1024);
        long copied = 0;
        try {
            final ChdConverter.CancelToken t = token;
            final Logger l = logger;
            StreamCopy.Result r = StreamCopy.copy(in, out, new byte[1024 * 1024], total,
                    "Salin CHD: ",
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
                    "Konversi dibatalkan oleh user.");
            copied = r.copied;
        } finally {
            try { out.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
        }

        if (copied != total) {
            throw new IOException("Jumlah byte tersalin " + copied
                    + " tidak sama dengan sumber " + total);
        }
        logger.log("SALIN CHD SELESAI: " + dest + " (" + copied + " byte)");
    }
}
