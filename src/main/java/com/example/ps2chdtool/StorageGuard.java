package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;

import java.io.File;

/**
 * Pemeriksaan ruang penyimpanan tujuan secara best-effort.
 *
 * Untuk folder SAF kita tidak bisa mengetahui kapasitas volume dengan andal,
 * jadi pemeriksaan hanya dilakukan pada output MediaStore (folder Download).
 * Tujuannya menolak lebih awal sebelum menulis file besar, sehingga tidak
 * meninggalkan file parsial karena penyimpanan penuh.
 */
final class StorageGuard {

    /** Margin aman agar metadata/overhead tidak membuat penulisan gagal. */
    private static final long MARGIN_BYTES = 64L * 1024L * 1024L;

    private StorageGuard() {
    }

    /**
     * @return pesan kesalahan bila ruang jelas tidak cukup, atau null bila
     *         aman / tidak bisa diperiksa.
     */
    static String checkDestinationSpace(Context context, long outputBytes, Uri outputTree) {
        if (outputTree != null || outputBytes <= 0) {
            return null;
        }
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) {
                return null;
            }
            long avail = root.getUsableSpace();
            long need = outputBytes + MARGIN_BYTES;
            if (avail > 0 && avail < need) {
                return "Ruang penyimpanan tujuan tidak cukup. Butuh ~"
                        + (need / (1024L * 1024L)) + " MiB, tersedia "
                        + (avail / (1024L * 1024L)) + " MiB.";
            }
        } catch (Throwable ignored) {
            // Kapasitas tidak diketahui; biarkan penulisan mencoba dan gagal
            // dengan pesan dari provider bila memang penuh.
        }
        return null;
    }
}
