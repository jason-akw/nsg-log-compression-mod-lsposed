package com.codex.quicktestzstd;

import java.util.Locale;

/** Produces a codec-neutral name for gzip data already decoded into a socket. */
final class DecodedGzipName {
    private DecodedGzipName() {}

    /** Returns {@code null} when the URI/name does not identify a GZIP file. */
    static String forNativeReader(String value) {
        if (value == null || value.length() == 0) {
            return null;
        }

        int fragment = value.lastIndexOf('#');
        int componentStart = fragment >= 0 ? fragment + 1 : 0;
        String component = value.substring(componentStart);
        String lower = component.toLowerCase(Locale.ROOT);

        if (lower.endsWith(".gz")) {
            return value.substring(0, value.length() - 3);
        }

        int rotated = lower.lastIndexOf(".gz.");
        if (rotated < 0 || !isDecimal(lower, rotated + 4)) {
            return null;
        }
        int absolute = componentStart + rotated;
        return value.substring(0, absolute) + value.substring(absolute + 3);
    }

    private static boolean isDecimal(String value, int start) {
        if (start >= value.length()) {
            return false;
        }
        for (int index = start; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < '0' || character > '9') {
                return false;
            }
        }
        return true;
    }
}
