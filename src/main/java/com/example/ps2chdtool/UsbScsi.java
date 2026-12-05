package com.example.ps2chdtool;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;

/**
 * Lapisan block device untuk USB flashdisk lewat USB Host API.
 * Tidak butuh root: memakai USB Mass Storage Bulk-Only Transport + SCSI.
 */
public class UsbScsi {

    private static final int TIMEOUT_MS = 10000;
    // Ukuran awal sengaja kecil supaya kompatibel dengan semua flashdisk.
    // Setelah beberapa transfer sukses ukuran naik otomatis sampai 64 KiB;
    // kalau device menolak, ukuran diturunkan dan tidak dicoba lagi.
    private static final int MIN_BULK_CHUNK = 4096;
    private static final int MAX_BULK_CHUNK = 64 * 1024;
    private static final int CBW_SIGNATURE = 0x43425355; // "USBC"
    private static final int CSW_SIGNATURE = 0x53425355; // "USBS"

    private static final int CLASS_MASS_STORAGE = 0x08;
    private static final int SUBCLASS_SCSI = 0x06;
    private static final int PROTOCOL_BULK_ONLY = 0x50;

    public interface BlockDevice {
        void read(long lba, int blockCount, byte[] buffer);
        void write(long lba, int blockCount, byte[] buffer);
        /** @return true jika perangkat mendukung flush, false jika tidak. */
        boolean flush();
        long blockSize();
        long blockCount();
    }

    /** Kegagalan di fase data; command boleh diulang dengan potongan lebih kecil. */
    private static final class DataPhaseException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DataPhaseException(String message) {
            super(message);
        }
    }

    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final UsbInterface usbInterface;
    private final UsbEndpoint bulkIn;
    private final UsbEndpoint bulkOut;
    private final long blockSize;
    private final long lastLba;
    private int tag = 1;
    private int bulkChunk = MIN_BULK_CHUNK;
    private int bulkChunkCap = MAX_BULK_CHUNK;
    private boolean closed = false;

    public UsbScsi(UsbManager manager, UsbDevice device) {
        this.device = device;
        this.connection = manager.openDevice(device);
        if (connection == null) {
            throw new IllegalStateException("Gagal openDevice. Izin USB belum diberikan?");
        }

        this.usbInterface = findMassStorageInterface(device);
        if (usbInterface == null) {
            connection.close();
            throw new IllegalArgumentException("Device bukan USB Mass Storage SCSI");
        }
        if (!connection.claimInterface(usbInterface, true)) {
            connection.close();
            throw new IllegalStateException("Gagal claim USB interface");
        }

        this.bulkIn = findEndpoint(usbInterface, UsbConstants.USB_DIR_IN);
        this.bulkOut = findEndpoint(usbInterface, UsbConstants.USB_DIR_OUT);
        if (bulkIn == null || bulkOut == null) {
            releaseAndClose();
            throw new IllegalStateException("Endpoint bulk IN/OUT tidak ditemukan");
        }

        long[] capacity;
        try {
            // Sebagian flashdisk butuh waktu beberapa ratus ms setelah dicolok.
            testUnitReady();
            capacity = readCapacity();
        } catch (RuntimeException t) {
            releaseAndClose();
            throw t;
        }
        this.lastLba = capacity[0];
        this.blockSize = capacity[1];
    }

    public UsbDevice getDevice() {
        return device;
    }

    public long blockSize() {
        return blockSize;
    }

    public long blockCount() {
        return lastLba + 1;
    }

    public long capacityBytes() {
        return blockCount() * blockSize;
    }

    /** Ukuran potongan bulk yang sedang dipakai (untuk diagnostik/log). */
    public synchronized int bulkChunkSize() {
        return bulkChunk;
    }

    public synchronized String inquiry() {
        byte[] data = new byte[36];
        byte[] cdb = new byte[10];
        cdb[0] = 0x12;                 // INQUIRY
        cdb[4] = (byte) data.length;   // allocation length
        transfer(cdb, data, true);

        int start = 8;
        int end = data.length;
        while (end > start && (data[end - 1] == 0x20 || data[end - 1] == 0)) {
            end--;
        }
        return new String(data, start, end - start, Charset.forName("US-ASCII")).trim();
    }

    /**
     * TEST UNIT READY dengan retry. Banyak flashdisk mengembalikan
     * "unit attention" beberapa saat setelah dihubungkan.
     */
    public synchronized void testUnitReady() {
        RuntimeException last = null;
        for (int i = 0; i < 10; i++) {
            if (closed) throw new IllegalStateException("Koneksi USB sudah ditutup");
            try {
                transfer(new byte[6], null, false); // TEST UNIT READY
                return;
            } catch (RuntimeException t) {
                last = t;
                if (i < 9) sleepQuietly(100);
            }
        }
        if (last != null) throw last;
    }

    /** true kalau device melaporkan write-protect (MODE SENSE). */
    public synchronized boolean isWriteProtected() {
        byte[] cdb = new byte[6];
        cdb[0] = 0x1A;              // MODE SENSE(6)
        cdb[2] = 0x3F;              // semua halaman
        cdb[4] = 0x04;              // allocation length
        byte[] data = new byte[4];
        transfer(cdb, data, true);
        return (data[2] & 0x80) != 0;
    }

    /**
     * Pastikan cache internal flashdisk sudah ditulis sebelum dilepas.
     * Banyak flashdisk tidak mendukung SYNCHRONIZE CACHE dan menjawab
     * ILLEGAL REQUEST; itu bukan kegagalan, jadi dianggap "tidak didukung".
     *
     * @return true jika flush didukung dan berhasil, false jika dilewati.
     */
    public synchronized boolean flush() {
        byte[] cdb = new byte[10];
        cdb[0] = 0x35; // SYNCHRONIZE CACHE(10)
        try {
            transfer(cdb, null, false);
            return true;
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg != null && msg.contains("ILLEGAL REQUEST")) {
                return false;
            }
            throw e;
        }
    }

    public synchronized void read(long lba, int blockCount, byte[] buffer) {
        if (lba > 0xFFFFFFFFL || blockCount > 0xFFFF) {
            byte[] cdb = new byte[16];
            cdb[0] = (byte) 0x88; // READ(16)
            putLongBE(cdb, 2, lba);
            putIntBE(cdb, 10, blockCount);
            transfer(cdb, buffer, true);
            return;
        }
        byte[] cdb = new byte[10];
        cdb[0] = 0x28; // READ(10)
        putIntBE(cdb, 2, (int) lba);
        putShortBE(cdb, 7, (short) blockCount);
        transfer(cdb, buffer, true);
    }

    public synchronized void write(long lba, int blockCount, byte[] buffer) {
        if (lba > 0xFFFFFFFFL || blockCount > 0xFFFF) {
            byte[] cdb = new byte[16];
            cdb[0] = (byte) 0x8A; // WRITE(16)
            putLongBE(cdb, 2, lba);
            putIntBE(cdb, 10, blockCount);
            transfer(cdb, buffer, false);
            return;
        }
        byte[] cdb = new byte[10];
        cdb[0] = 0x2A; // WRITE(10)
        putIntBE(cdb, 2, (int) lba);
        putShortBE(cdb, 7, (short) blockCount);
        transfer(cdb, buffer, false);
    }

    public BlockDevice asBlockDevice() {
        return new BlockDevice() {
            public void read(long lba, int count, byte[] buffer) {
                UsbScsi.this.read(lba, count, buffer);
            }
            public void write(long lba, int count, byte[] buffer) {
                UsbScsi.this.write(lba, count, buffer);
            }
            public boolean flush() {
                return UsbScsi.this.flush();
            }
            public long blockSize() { return UsbScsi.this.blockSize(); }
            public long blockCount() { return UsbScsi.this.blockCount(); }
        };
    }

    /**
     * TODO: implementasi formatter FAT32/exFAT/NTFS akan ditaruh di sini.
     * Sekadar placeholder supaya UI bisa memanggilnya nanti.
     */
    public void format(String filesystem) {
        throw new UnsupportedOperationException(
                "Formatter " + filesystem + " belum diimplementasikan");
    }

    public String describe() {
        return "USB interface id=" + usbInterface.getId()
                + ", class=0x" + Integer.toHexString(usbInterface.getInterfaceClass())
                + ", subclass=0x" + Integer.toHexString(usbInterface.getInterfaceSubclass())
                + ", protocol=0x" + Integer.toHexString(usbInterface.getInterfaceProtocol())
                + ", bulkIn=ep" + bulkIn.getEndpointNumber()
                + ", bulkOut=ep" + bulkOut.getEndpointNumber()
                + ", maxIn=" + bulkIn.getMaxPacketSize()
                + ", maxOut=" + bulkOut.getMaxPacketSize()
                + ", bulkChunk=" + bulkChunk;
    }

    public synchronized void close() {
        if (closed) return;
        closed = true;
        releaseAndClose();
    }

    private void releaseAndClose() {
        try {
            if (usbInterface != null) {
                connection.releaseInterface(usbInterface);
            }
        } finally {
            connection.close();
        }
    }

    private long[] readCapacity() {
        byte[] cdb = new byte[10];
        cdb[0] = 0x25; // READ CAPACITY(10)
        byte[] data = new byte[8];
        transfer(cdb, data, true);

        long lastLba = getIntBE(data, 0) & 0xffffffffL;
        long blockSize = getIntBE(data, 4) & 0xffffffffL;

        // Kapasitas > 2 TiB (dengan blok 512 B) butuh READ CAPACITY(16).
        if (lastLba == 0xFFFFFFFFL) {
            byte[] cdb16 = new byte[16];
            cdb16[0] = (byte) 0x9E; // SERVICE ACTION IN(16)
            cdb16[1] = 0x10;        // READ CAPACITY(16)
            byte[] data16 = new byte[32];
            putIntBE(cdb16, 10, data16.length);
            transfer(cdb16, data16, true);
            lastLba = getLongBE(data16, 0);
            blockSize = getIntBE(data16, 8) & 0xffffffffL;
        }

        if (blockSize <= 0 || lastLba < 0) {
            throw new IllegalStateException("Kapasitas USB tidak valid: lastLba="
                    + lastLba + ", blockSize=" + blockSize);
        }
        return new long[]{lastLba, blockSize};
    }

    private void transfer(byte[] cdb, byte[] data, boolean read) {
        int dataLength = (data == null) ? 0 : data.length;
        int attempts = 0;
        while (true) {
            try {
                transferCommand(cdb, data, read, dataLength);
                // Naikkan ukuran bulk secara bertahap setelah command sukses.
                if (dataLength >= bulkChunk && bulkChunk < bulkChunkCap) {
                    bulkChunk = Math.min(bulkChunkCap, bulkChunk * 2);
                }
                return;
            } catch (DataPhaseException t) {
                recover();
                attempts++;
                if (attempts <= 5) {
                    // Perkecil bulk chunk bila masih besar; pada ukuran
                    // minimum tetap ulangi beberapa kali karena kegagalan
                    // sering hanya sementara setelah reset.
                    if (bulkChunk > MIN_BULK_CHUNK) {
                        int smaller = Math.max(MIN_BULK_CHUNK, bulkChunk / 2);
                        bulkChunkCap = smaller;
                        bulkChunk = smaller;
                    }
                    sleepQuietly(150);
                    continue;
                }
                throw new IllegalStateException("Transfer data SCSI gagal setelah "
                        + attempts + " percobaan: " + t.getMessage(), t);
            }
        }
    }

    private void transferCommand(byte[] cdb, byte[] data, boolean read, int dataLength) {
        int status = exchange(cdb, data, read, dataLength);
        if (status != 0) {
            // CHECK CONDITION: baca REQUEST SENSE supaya perangkat kembali
            // siap. Reset bulk-only justru membuat perintah berikutnya gagal
            // pada banyak flashdisk.
            String sense = null;
            if (status == 1) {
                sense = requestSense();
                if (sense == null) {
                    recover();
                }
            } else {
                recover();
            }
            throw new IllegalStateException("SCSI status error: " + status
                    + (sense == null ? "" : " (" + sense + ")"));
        }
    }

    /** Kirim satu CBW + data + CSW; mengembalikan status CSW (0 = sukses). */
    private int exchange(byte[] cdb, byte[] data, boolean read, int dataLength) {
        if (closed) {
            throw new IllegalStateException("Koneksi USB sudah ditutup");
        }

        byte[] cbw = new byte[31];
        putIntLE(cbw, 0, CBW_SIGNATURE);
        putIntLE(cbw, 4, tag);
        putIntLE(cbw, 8, dataLength);
        cbw[12] = (byte) (read ? 0x80 : 0x00); // flags: direction
        cbw[13] = 0;                            // LUN
        cbw[14] = (byte) cdb.length;
        System.arraycopy(cdb, 0, cbw, 15, cdb.length);

        int written = connection.bulkTransfer(bulkOut, cbw, cbw.length, TIMEOUT_MS);
        if (written != cbw.length) {
            recover();
            throw new IllegalStateException("Gagal kirim CBW: " + written + "/" + cbw.length);
        }

        if (dataLength > 0) {
            UsbEndpoint endpoint = read ? bulkIn : bulkOut;
            int offset = 0;
            while (offset < dataLength) {
                int chunk = Math.min(bulkChunk, dataLength - offset);
                int transferred = connection.bulkTransfer(endpoint, data, offset, chunk, TIMEOUT_MS);
                if (transferred <= 0 || transferred > chunk) {
                    throw new DataPhaseException("transfer " + transferred
                            + "/" + chunk + " (posisi " + offset + "/" + dataLength
                            + ", chunk " + bulkChunk + ")");
                }
                offset += transferred;
            }
        }

        byte[] csw = new byte[13];
        int readBytes = connection.bulkTransfer(bulkIn, csw, csw.length, TIMEOUT_MS);
        if (readBytes != csw.length) {
            recover();
            throw new IllegalStateException("Gagal baca CSW: " + readBytes + "/" + csw.length);
        }
        if (getIntLE(csw, 0) != CSW_SIGNATURE) {
            recover();
            throw new IllegalStateException("CSW signature salah");
        }
        if (getIntLE(csw, 4) != tag) {
            recover();
            throw new IllegalStateException("CSW tag tidak cocok");
        }

        int status = csw[12] & 0xff;
        tag++;
        return status;
    }

    /**
     * REQUEST SENSE setelah CHECK CONDITION. Mengembalikan teks sense
     * (mis. "MEDIUM ERROR [key=0x03 ASC=0x11 ASCQ=0x00]") atau null.
     */
    private String requestSense() {
        try {
            byte[] data = new byte[18];
            byte[] cdb = new byte[6];
            cdb[0] = 0x03;                 // REQUEST SENSE
            cdb[4] = (byte) data.length;   // allocation length
            int status = exchange(cdb, data, true, data.length);
            if (status != 0) {
                return null;
            }
            int key = data[2] & 0x0f;
            int asc = data[12] & 0xff;
            int ascq = data[13] & 0xff;
            return senseKeyName(key) + String.format(java.util.Locale.US,
                    " [key=0x%02x ASC=0x%02x ASCQ=0x%02x]", key, asc, ascq);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String senseKeyName(int key) {
        switch (key) {
            case 0x00: return "NO SENSE";
            case 0x01: return "RECOVERED ERROR";
            case 0x02: return "NOT READY";
            case 0x03: return "MEDIUM ERROR";
            case 0x04: return "HARDWARE ERROR";
            case 0x05: return "ILLEGAL REQUEST";
            case 0x06: return "UNIT ATTENTION";
            case 0x07: return "DATA PROTECT";
            case 0x08: return "BLANK CHECK";
            case 0x0B: return "ABORTED COMMAND";
            default: return "UNKNOWN SENSE";
        }
    }

    /**
     * Reset Mass Storage Bulk-Only Transport setelah transfer gagal.
     * Tanpa ini, command berikutnya akan mismatch tag/CSW.
     */
    private void recover() {
        try {
            connection.controlTransfer(0x21, 0xFF, 0, usbInterface.getId(),
                    new byte[0], 0, TIMEOUT_MS);
            // Beri waktu firmware flashdisk menyelesaikan reset internal.
            sleepQuietly(300);
            clearHalt(bulkIn);
            clearHalt(bulkOut);
            sleepQuietly(100);
            byte[] scratch = new byte[13];
            for (int i = 0; i < 8; i++) {
                int n = connection.bulkTransfer(bulkIn, scratch, scratch.length, 100);
                if (n <= 0) {
                    break;
                }
                sleepQuietly(20);
            }
        } catch (Throwable ignored) {
            // Best effort; exception aslinya yang dilempar ke caller.
        }
    }

    /** CLEAR_FEATURE(ENDPOINT_HALT) lewat control transfer standar. */
    private void clearHalt(UsbEndpoint endpoint) {
        connection.controlTransfer(0x02, 0x01, 0, endpoint.getAddress(),
                new byte[0], 0, TIMEOUT_MS);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static UsbInterface findMassStorageInterface(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == CLASS_MASS_STORAGE
                    && intf.getInterfaceSubclass() == SUBCLASS_SCSI
                    && intf.getInterfaceProtocol() == PROTOCOL_BULK_ONLY) {
                return intf;
            }
        }
        // Fallback: kelas mass storage dengan protocol bulk-only
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == CLASS_MASS_STORAGE
                    && intf.getInterfaceProtocol() == PROTOCOL_BULK_ONLY) {
                return intf;
            }
        }
        return null;
    }

    private static UsbEndpoint findEndpoint(UsbInterface intf, int direction) {
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                    && ep.getDirection() == direction) {
                return ep;
            }
        }
        return null;
    }

    private static void putIntLE(byte[] b, int offset, int value) {
        ByteBuffer.wrap(b, offset, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
    }

    private static void putIntBE(byte[] b, int offset, int value) {
        ByteBuffer.wrap(b, offset, 4).order(ByteOrder.BIG_ENDIAN).putInt(value);
    }

    private static void putShortBE(byte[] b, int offset, short value) {
        ByteBuffer.wrap(b, offset, 2).order(ByteOrder.BIG_ENDIAN).putShort(value);
    }

    private static void putLongBE(byte[] b, int offset, long value) {
        ByteBuffer.wrap(b, offset, 8).order(ByteOrder.BIG_ENDIAN).putLong(value);
    }

    private static int getIntLE(byte[] b, int offset) {
        return ByteBuffer.wrap(b, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static int getIntBE(byte[] b, int offset) {
        return ByteBuffer.wrap(b, offset, 4).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    private static long getLongBE(byte[] b, int offset) {
        return ByteBuffer.wrap(b, offset, 8).order(ByteOrder.BIG_ENDIAN).getLong();
    }
}
