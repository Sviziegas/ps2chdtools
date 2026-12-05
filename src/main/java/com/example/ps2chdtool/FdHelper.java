package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;

import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.Method;

/**
 * File descriptor yang diwariskan ke proses chdman lewat /proc/self/fd/N.
 *
 * Dipakai supaya file besar (ISO/CHD) bisa dibaca/ditulis langsung tanpa
 * menyalinnya ke cache terlebih dahulu. dup() menghasilkan deskriptor baru
 * tanpa FD_CLOEXEC; flag itu juga dimatikan lewat fcntl bila tersedia.
 */
final class FdHelper {

    private static Method fcntlInt;
    private static boolean fcntlLookedUp;

    final ParcelFileDescriptor pfd;
    final String path;

    private FdHelper(ParcelFileDescriptor original) throws IOException {
        // dup() menghasilkan deskriptor baru tanpa FD_CLOEXEC, sehingga
        // chdman (proses anak) bisa membukanya lewat /proc/self/fd/N.
        ParcelFileDescriptor duplicate = ParcelFileDescriptor.dup(
                original.getFileDescriptor());
        original.close();
        this.pfd = duplicate;
        this.path = "/proc/self/fd/" + duplicate.getFd();
        allowInherit();
    }

    static FdHelper openRead(Context context, Uri uri) throws Exception {
        return open(context, uri, "r");
    }

    static FdHelper openWrite(Context context, Uri uri) throws Exception {
        return open(context, uri, "w");
    }

    private static FdHelper open(Context context, Uri uri, String mode) throws Exception {
        ParcelFileDescriptor pfd;
        if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null) {
            int flags = "w".equals(mode)
                    ? ParcelFileDescriptor.MODE_WRITE_ONLY
                            | ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE
                    : ParcelFileDescriptor.MODE_READ_ONLY;
            pfd = ParcelFileDescriptor.open(new java.io.File(uri.getPath()), flags);
        } else {
            pfd = context.getContentResolver().openFileDescriptor(uri, mode);
        }
        if (pfd == null) {
            throw new IOException("Provider tidak mengembalikan file descriptor: " + uri);
        }
        try {
            return new FdHelper(pfd);
        } catch (Throwable t) {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
            throw t;
        }
    }

    /**
     * Pastikan FD_CLOEXEC mati bila API menyediakan fcntlInt(). Kalau gagal,
     * jalur langsung akan gagal dan pemanggil fallback ke salin cache.
     */
    private void allowInherit() {
        try {
            if (!fcntlLookedUp) {
                fcntlLookedUp = true;
                fcntlInt = Class.forName("android.system.Os").getMethod(
                        "fcntlInt", FileDescriptor.class, int.class, int.class);
            }
            if (fcntlInt == null) {
                return;
            }
            FileDescriptor fd = pfd.getFileDescriptor();
            Integer flags = (Integer) fcntlInt.invoke(null, fd,
                    Integer.valueOf(OsConstants.F_GETFD), Integer.valueOf(0));
            if (flags != null && (flags.intValue() & OsConstants.FD_CLOEXEC) != 0) {
                fcntlInt.invoke(null, fd,
                        Integer.valueOf(OsConstants.F_SETFD),
                        Integer.valueOf(flags.intValue() & ~OsConstants.FD_CLOEXEC));
            }
        } catch (Throwable ignored) {
            // Pemanggil akan mendeteksi kegagalan saat chdman membuka path.
        }
    }

    boolean isSeekable() {
        try {
            Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    long size() {
        try {
            return pfd.getStatSize();
        } catch (Throwable t) {
            return -1;
        }
    }

    void close() {
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }
}
