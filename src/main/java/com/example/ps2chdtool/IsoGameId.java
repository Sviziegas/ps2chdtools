package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Mendeteksi GAME ID PS2 dari ISO9660 (SYSTEM.CNF / BOOT2). */
public final class IsoGameId {

    private static final int SECTOR = 2048;
    private static final Pattern BOOT2 = Pattern.compile(
            "BOOT2\\s*=\\s*cdrom0:\\\\?([A-Z]{4}_[0-9]{3}\\.[0-9]{2})",
            Pattern.CASE_INSENSITIVE);

    private IsoGameId() {
    }

    public static String detect(Context context, Uri uri) {
        ParcelFileDescriptor pfd = null;
        FileInputStream fis = null;
        try {
            if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null) {
                fis = new FileInputStream(uri.getPath());
            } else {
                pfd = context.getContentResolver().openFileDescriptor(uri, "r");
                if (pfd == null) {
                    return null;
                }
                fis = new FileInputStream(pfd.getFileDescriptor());
            }
            FileChannel ch = fis.getChannel();
            long size = ch.size();

            String id = scanPvdRoot(context, ch, size);
            if (id != null) {
                return normalize(id);
            }
            // Fallback: scan awal file untuk string BOOT2.
            id = scanBoot2(ch, size, 0, Math.min(size, 2L * 1024L * 1024L));
            return normalize(id);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (fis != null) fis.close(); } catch (Throwable ignored) {}
            try { if (pfd != null) pfd.close(); } catch (Throwable ignored) {}
        }
    }

    private static String scanPvdRoot(Context context, FileChannel ch, long size)
            throws IOException {
        if (size < 17L * SECTOR) {
            return null;
        }
        byte[] sector = new byte[SECTOR];
        readFully(ch, 16L * SECTOR, sector);
        if (sector[0] != 1 || sector[1] != 'C' || sector[2] != 'D'
                || sector[3] != '0' || sector[4] != '0' || sector[5] != '1') {
            return null;
        }
        // Root directory record at PVD offset 156, extent at +2 (LE), size at +10 (LE)
        int rootRec = 156;
        int rootExtent = le32(sector, rootRec + 2);
        int rootSize = le32(sector, rootRec + 10);
        if (rootExtent <= 0 || rootSize <= 0) {
            return null;
        }
        int toRead = Math.min(rootSize, 64 * SECTOR);
        byte[] dir = new byte[toRead];
        readFully(ch, (long) rootExtent * SECTOR, dir);

        int pos = 0;
        while (pos < dir.length) {
            int len = dir[pos] & 0xff;
            if (len == 0) {
                int next = ((pos / SECTOR) + 1) * SECTOR;
                if (next <= pos) {
                    break;
                }
                pos = next;
                continue;
            }
            if (pos + len > dir.length) {
                break;
            }
            int nameLen = dir[pos + 32] & 0xff;
            if (nameLen > 0 && pos + 33 + nameLen <= dir.length) {
                String name = new String(dir, pos + 33, nameLen, "ISO-8859-1");
                String upper = name.toUpperCase(Locale.US);
                if (upper.startsWith("SYSTEM.CNF")) {
                    int extent = le32(dir, pos + 2);
                    int fsize = le32(dir, pos + 10);
                    String id = readSystemCnf(ch, size, extent, fsize);
                    if (id != null) {
                        return id;
                    }
                }
            }
            pos += len;
        }
        return null;
    }

    private static String readSystemCnf(FileChannel ch, long size, int extent, int fsize)
            throws IOException {
        if (extent <= 0 || fsize <= 0) {
            return null;
        }
        long off = (long) extent * SECTOR;
        int len = (int) Math.min(fsize, 4096);
        if (off + len > size) {
            len = (int) Math.max(0, size - off);
        }
        if (len <= 0) {
            return null;
        }
        byte[] buf = new byte[len];
        readFully(ch, off, buf);
        String text = new String(buf, "ISO-8859-1");
        Matcher m = BOOT2.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String scanBoot2(FileChannel ch, long size, long start, long end)
            throws IOException {
        byte[] buf = new byte[64 * 1024];
        long pos = start;
        String tail = "";
        while (pos < end) {
            int n = (int) Math.min(buf.length, end - pos);
            readFully(ch, pos, buf, n);
            String chunk = tail + new String(buf, 0, n, "ISO-8859-1");
            Matcher m = BOOT2.matcher(chunk);
            if (m.find()) {
                return m.group(1);
            }
            tail = chunk.length() > 64 ? chunk.substring(chunk.length() - 64) : chunk;
            pos += n;
        }
        return null;
    }

    private static void readFully(FileChannel ch, long offset, byte[] buf) throws IOException {
        readFully(ch, offset, buf, buf.length);
    }

    private static void readFully(FileChannel ch, long offset, byte[] buf, int len)
            throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, len);
        long pos = offset;
        while (bb.hasRemaining()) {
            int n = ch.read(bb, pos);
            if (n < 0) {
                throw new IOException("EOF saat membaca ISO di offset " + pos);
            }
            pos += n;
        }
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }

    private static String normalize(String id) {
        if (id == null) {
            return null;
        }
        String up = id.trim().toUpperCase(Locale.US).replace('-', '_');
        if (up.matches("[A-Z]{4}_[0-9]{3}\\.[0-9]{2}")) {
            return up;
        }
        return null;
    }
}
