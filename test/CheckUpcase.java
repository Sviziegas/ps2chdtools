import com.example.ps2chdtool.UpcaseTable;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

public class CheckUpcase {
    public static void main(String[] args) throws Exception {
        byte[] embedded = UpcaseTable.DATA;
        byte[] file = new byte[(int) new File("assets/upcase.bin").length()];
        InputStream in = new FileInputStream("assets/upcase.bin");
        try {
            int off = 0;
            while (off < file.length) {
                int n = in.read(file, off, file.length - off);
                if (n < 0) {
                    throw new IllegalStateException("file lebih pendek");
                }
                off += n;
            }
        } finally {
            in.close();
        }
        boolean same = embedded.length == file.length;
        if (same) {
            for (int i = 0; i < file.length; i++) {
                if (embedded[i] != file[i]) {
                    same = false;
                    System.out.println("Bedanya di byte " + i);
                    break;
                }
            }
        }
        System.out.println("embedded=" + embedded.length + " file=" + file.length
                + " identik=" + same);
        if (!same) {
            System.exit(1);
        }
    }
}
