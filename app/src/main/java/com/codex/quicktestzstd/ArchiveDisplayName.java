package com.codex.quicktestzstd;

import java.util.Locale;

/** Restricts archive-path presentation changes to the active save output. */
final class ArchiveDisplayName {
    private ArchiveDisplayName() {}

    /**
     * Returns the path to show for an active save, or {@code null} when the
     * supplied value is unrelated and must not be changed by the global
     * Context.getString hook.
     */
    static String forActiveSave(
            String value,
            String expectedGzipPath,
            String expectedFinalPath,
            boolean zstdOutput) {
        if (value == null
                || (!sameArchivePath(value, expectedGzipPath)
                        && !sameArchivePath(value, expectedFinalPath))) {
            return null;
        }

        String lower = value.toLowerCase(Locale.ROOT);
        if (zstdOutput && lower.endsWith(".gz")) {
            return value.substring(0, value.length() - 3) + ".zst";
        }
        return value;
    }

    private static boolean sameArchivePath(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        String normalizedFirst = normalize(first);
        String normalizedSecond = normalize(second);
        if (normalizedFirst.equalsIgnoreCase(normalizedSecond)) {
            return true;
        }
        return fileName(normalizedFirst).equalsIgnoreCase(fileName(normalizedSecond));
    }

    private static String normalize(String value) {
        return value.replace('\\', '/');
    }

    private static String fileName(String value) {
        int slash = value.lastIndexOf('/');
        return slash >= 0 ? value.substring(slash + 1) : value;
    }
}
