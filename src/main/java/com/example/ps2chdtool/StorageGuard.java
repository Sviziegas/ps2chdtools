package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;

import java.io.File;
import java.util.UUID;

/**
 * Pemeriksaan ruang penyimpanan tujuan secara best-effort.
 *
 * Untuk folder SAF, volume ditebak dari document ID tree (mis. "primary:..."
 * atau "1A2B-3C4D:..."), lalu kapasitas yang bisa dialokasikan dibaca lewat
 * StorageManager. Jika volume tidak bisa dipetakan, pemeriksaan dilewati dan
 * penulisan tetap mencoba.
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
        if (outputBytes <= 0) {
            return null;
        }
        long available = outputTree != null
                ? safAvailableBytes(context, outputTree)
                : mediaStoreAvailableBytes();
        long need = outputBytes + MARGIN_BYTES;
        if (available > 0 && available < need) {
            return "Ruang penyimpanan tujuan tidak cukup. Butuh ~"
                    + (need / (1024L * 1024L)) + " MiB, tersedia "
                    + (available / (1024L * 1024L)) + " MiB.";
        }
        return null;
    }

    private static long mediaStoreAvailableBytes() {
        try {
            File root = Environment.getExternalStorageDirectory();
            return root == null ? -1 : root.getUsableSpace();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static long safAvailableBytes(Context context, Uri tree) {
        if (context == null || tree == null || Build.VERSION.SDK_INT < 26) {
            return -1;
        }
        try {
            String docId = DocumentsContract.getTreeDocumentId(tree);
            String volumeId = null;
            if (docId != null) {
                int colon = docId.indexOf(':');
                if (colon > 0) {
                    volumeId = docId.substring(0, colon);
                }
            }
            StorageManager manager = (StorageManager)
                    context.getSystemService(Context.STORAGE_SERVICE);
            if (manager == null) {
                return -1;
            }
            UUID target = null;
            if (volumeId == null || "primary".equalsIgnoreCase(volumeId)) {
                target = StorageManager.UUID_DEFAULT;
            } else {
                for (StorageVolume volume : manager.getStorageVolumes()) {
                    String uuid = volume.getUuid();
                    if (uuid != null && uuid.equalsIgnoreCase(volumeId)) {
                        // getStorageUuid() baru ada di API 29; pakai reflection
                        // agar tetap kompatibel dengan android.jar lama.
                        try {
                            target = (UUID) StorageVolume.class
                                    .getMethod("getStorageUuid")
                                    .invoke(volume);
                        } catch (Throwable ignored) {
                        }
                        break;
                    }
                }
            }
            if (target == null) {
                return -1;
            }
            return manager.getAllocatableBytes(target);
        } catch (Throwable t) {
            return -1;
        }
    }
}
