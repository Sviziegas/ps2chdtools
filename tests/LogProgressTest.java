package com.example.ps2chdtool;

/** Uji logika murni tanpa Android framework. Jalankan lewat run-tests.sh. */
public final class LogProgressTest {

    public static void main(String[] args) {
        expect(LogProgress.parsePercent("... 45.6% selesai"), 46);
        expect(LogProgress.parsePercent("100%"), 100);
        expect(LogProgress.parsePercent("  12%"), 12);
        expect(LogProgress.parsePercent("0%"), 0);
        expect(LogProgress.parsePercent("150%"), -1);
        expect(LogProgress.parsePercent("tanpa persen"), -1);
        expect(LogProgress.parsePercent(null), -1);

        ratio(LogProgress.parseRatio("Menyalin BIN 2/3: game.bin"), 2, 3);
        ratio(LogProgress.parseRatio("1/10"), 1, 10);
        expect(LogProgress.parseRatio("0/3") == null, true);
        expect(LogProgress.parseRatio("3/2") == null, true);
        expect(LogProgress.parseRatio("tanpa rasio") == null, true);
        expect(LogProgress.parseRatio(null) == null, true);

        System.out.println("LogProgressTest OK");
    }

    private static void ratio(int[] value, int index, int total) {
        if (value == null || value.length != 2) {
            throw new AssertionError("ratio null/panjang salah");
        }
        expect(value[0], index);
        expect(value[1], total);
    }

    private static void expect(int actual, int expected) {
        if (actual != expected) {
            throw new AssertionError("diharapkan " + expected + ", dapat " + actual);
        }
    }

    private static void expect(boolean actual, boolean expected) {
        if (actual != expected) {
            throw new AssertionError("diharapkan " + expected + ", dapat " + actual);
        }
    }
}
