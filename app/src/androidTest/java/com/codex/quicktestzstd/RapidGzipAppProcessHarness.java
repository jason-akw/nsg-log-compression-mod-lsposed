package com.codex.quicktestzstd;

import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;

/** ADB/app_process entry point for testing the packaged Java/JNI reader without installation. */
public final class RapidGzipAppProcessHarness {
    private RapidGzipAppProcessHarness() {
    }

    public static void main(String[] arguments) {
        try {
            run(arguments);
        } catch (Throwable failure) {
            System.err.println("rapidgzip harness error: " + failure);
            failure.printStackTrace(System.err);
            System.exit(70);
        }
    }

    private static void run(String[] arguments) throws Exception {
        if (arguments.length != 3) {
            throw new IllegalArgumentException(
                    "usage: MODULE_APK INPUT_GZIP THREADS");
        }
        File inputFile = new File(arguments[1]);
        int threads = Integer.parseInt(arguments[2]);
        ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(
                inputFile, ParcelFileDescriptor.MODE_READ_ONLY);
        InputStream input = null;
        try {
            input = RapidGzipInputStream.open(
                    null, arguments[0], descriptor.getFd(), threads);
        } finally {
            descriptor.close();
        }

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[128 * 1024];
        long bytes = 0L;
        try {
            while (true) {
                int count = input.read(buffer);
                if (count < 0) {
                    break;
                }
                digest.update(buffer, 0, count);
                bytes += count;
            }
        } finally {
            input.close();
        }
        System.out.println(
                "rapidgzip=" + RapidGzipInputStream.version()
                        + " bytes=" + bytes
                        + " sha256=" + toHex(digest.digest()));
    }

    private static String toHex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) {
            result.append(String.format("%02x", item & 0xff));
        }
        return result.toString();
    }
}
