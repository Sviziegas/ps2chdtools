package com.example.ps2chdtool;

/**
 * Batasi baris progres chdman yang diteruskan ke UI/log.
 *
 * chdman menulis progres dengan '\r' sehingga readLine() bisa menghasilkan
 * ratusan baris per detik. Baris penting (error) selalu diteruskan.
 */
final class ProcessLogThrottle {

    private static final long INTERVAL_MS = 250L;
    private static final long SAME_LINE_MS = 1000L;

    private long lastAt;
    private String lastLine;

    boolean shouldLog(String line, long now) {
        if (line == null || line.length() == 0) {
            return false;
        }
        if (isImportant(line)) {
            lastAt = now;
            lastLine = line;
            return true;
        }
        if (line.equals(lastLine) && now - lastAt < SAME_LINE_MS) {
            return false;
        }
        if (now - lastAt < INTERVAL_MS) {
            return false;
        }
        lastAt = now;
        lastLine = line;
        return true;
    }

    private static boolean isImportant(String line) {
        return line.contains("Error") || line.contains("ERROR")
                || line.contains("error") || line.contains("WARNING")
                || line.contains("Unable") || line.contains("failed")
                || line.contains("FAILED") || line.contains("Invalid");
    }
}
