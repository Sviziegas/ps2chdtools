import com.example.ps2chdtool.ExfatFormatter;
import com.example.ps2chdtool.UsbScsi;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

public class TestFormat {

    static class FileBlockDevice implements UsbScsi.BlockDevice {
        private final RandomAccessFile file;
        private final long blockCount;

        FileBlockDevice(File path, long bytes) throws IOException {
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
        byte[] upcase = readAll(new File("assets/upcase.bin"));
        long sizeMb = args.length > 0 ? Long.parseLong(args[0]) : 64L;
        File image = new File("build/test-" + sizeMb + "M.img");
        long size = sizeMb * 1024L * 1024L;

        ExfatFormatter.format(new FileBlockDevice(image, size), upcase,
                new ExfatFormatter.Progress() {
                    public void log(String message) {
                        System.out.println(message);
                    }
                    public void progress(int percent) {
                        System.out.println("Progress: " + percent + "%");
                    }
                });
        System.out.println("Image: " + image.getAbsolutePath());
    }

    private static byte[] readAll(File path) throws IOException {
        InputStream in = new FileInputStream(path);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
