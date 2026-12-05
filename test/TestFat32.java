import com.example.ps2chdtool.Fat32Formatter;
import com.example.ps2chdtool.UsbScsi;

import java.io.IOException;
import java.io.RandomAccessFile;

/** Uji formatter FAT32 terhadap file image (bukan perangkat nyata). */
public class TestFat32 {

    static class FileBlockDevice implements UsbScsi.BlockDevice {
        private final RandomAccessFile file;
        private final long blockCount;

        FileBlockDevice(java.io.File path, long bytes) throws IOException {
            file = new RandomAccessFile(path, "rw");
            file.setLength(bytes);
            blockCount = bytes / 512L;
        }

        public void read(long lba, int count, byte[] buffer) {
            try {
                file.seek(lba * 512L);
                file.readFully(buffer, 0, count * 512);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        public void write(long lba, int count, byte[] buffer) {
            try {
                file.seek(lba * 512L);
                file.write(buffer, 0, count * 512);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        public void flush() {
            try {
                file.getFD().sync();
            } catch (IOException ignored) {
            }
        }

        public long blockSize() {
            return 512L;
        }

        public long blockCount() {
            return blockCount;
        }
    }

    public static void main(String[] args) throws Exception {
        long sizeMb = args.length > 0 ? Long.parseLong(args[0]) : 64L;
        java.io.File image = new java.io.File("build/fat32-" + sizeMb + "M.img");
        long size = sizeMb * 1024L * 1024L;

        Fat32Formatter.format(new FileBlockDevice(image, size),
                new Fat32Formatter.Progress() {
                    public void log(String message) {
                        System.out.println(message);
                    }
                    public void progress(int percent) {
                        System.out.println("Progress: " + percent + "%");
                    }
                });
        System.out.println("Image: " + image.getAbsolutePath());
    }
}
