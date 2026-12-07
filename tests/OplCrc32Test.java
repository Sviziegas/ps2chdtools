package com.example.ps2chdtool;

/** Nilai acuan dihitung dari implementasi referensi USBExtreme/OPL. */
public final class OplCrc32Test {

    public static void main(String[] args) {
        check("", "00000000");
        check("Game", "A92715C5");
        check("SLUS_123.45", "80B73BDF");
        check("ABCDEFGHIJKLMNOPQRSTUVWXYZ012345", "E221E678");
        // Nama lebih dari 32 byte dipotong.
        check("ABCDEFGHIJKLMNOPQRSTUVWXYZ012345XYZ", "E221E678");
        System.out.println("OplCrc32Test OK");
    }

    private static void check(String name, String expected) {
        String actual = OplCrc32.computeHex(name);
        if (!expected.equals(actual)) {
            throw new AssertionError(name + ": diharapkan " + expected
                    + ", dapat " + actual);
        }
    }
}
