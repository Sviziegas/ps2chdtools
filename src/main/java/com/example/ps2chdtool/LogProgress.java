package com.example.ps2chdtool;

/** Parser progres dari baris log chdman/copy. Dipisah agar bisa diuji di JVM. */
public final class LogProgress {

    private LogProgress() {
    }

    /** Ambil persentase pertama pada teks, atau -1 bila tidak ada. */
    public static int parsePercent(String s) {
        if (s == null) {
            return -1;
        }
        int idx = s.indexOf('%');
        if (idx <= 0) {
            return -1;
        }
        int start = idx;
        while (start > 0 && idx - start < 6) {
            char c = s.charAt(start - 1);
            if (Character.isDigit(c) || c == '.') {
                start--;
            } else {
                break;
            }
        }
        if (start == idx) {
            return -1;
        }
        try {
            float value = Float.parseFloat(s.substring(start, idx));
            int rounded = Math.round(value);
            return (rounded >= 0 && rounded <= 100) ? rounded : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Ambil rasio "i/n" dari log, mis. "Menyalin BIN 2/3: ...". */
    public static int[] parseRatio(String s) {
        if (s == null) {
            return null;
        }
        int slash = s.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        int start = slash;
        while (start > 0 && Character.isDigit(s.charAt(start - 1))) {
            start--;
        }
        int end = slash + 1;
        while (end < s.length() && Character.isDigit(s.charAt(end))) {
            end++;
        }
        if (start == slash || end == slash + 1) {
            return null;
        }
        try {
            int index = Integer.parseInt(s.substring(start, slash));
            int total = Integer.parseInt(s.substring(slash + 1, end));
            if (index >= 1 && total >= 1 && index <= total) {
                return new int[]{index, total};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
