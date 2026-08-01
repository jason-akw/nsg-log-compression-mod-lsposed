package com.codex.quicktestzstd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class ArchiveDisplayNameTest {
    private static final String GZIP_OUTPUT = "/logs/test_20260801.log.gz";
    private static final String ZSTD_OUTPUT = "/logs/test_20260801.log.zst";

    @Test
    public void unrelatedGzipViewerNameIsNotRewritten() {
        assertNull(ArchiveDisplayName.forActiveSave(
                "/logs/existing.log.gz", GZIP_OUTPUT, ZSTD_OUTPUT, true));
    }

    @Test
    public void activeZstdSaveRewritesOnlyItsGzipPlaceholder() {
        assertEquals(
                "/logs/test_20260801.log.zst",
                ArchiveDisplayName.forActiveSave(
                        GZIP_OUTPUT, GZIP_OUTPUT, ZSTD_OUTPUT, true));
    }

    @Test
    public void basenameFromToastMatchesActiveSave() {
        assertEquals(
                "test_20260801.log.zst",
                ArchiveDisplayName.forActiveSave(
                        "test_20260801.log.gz", GZIP_OUTPUT, ZSTD_OUTPUT, true));
    }

    @Test
    public void activeGzipSaveKeepsGzipName() {
        assertEquals(
                GZIP_OUTPUT,
                ArchiveDisplayName.forActiveSave(
                        GZIP_OUTPUT, GZIP_OUTPUT, GZIP_OUTPUT, false));
    }

    @Test
    public void finalZstdNameStaysUnchanged() {
        assertEquals(
                ZSTD_OUTPUT,
                ArchiveDisplayName.forActiveSave(
                        ZSTD_OUTPUT, GZIP_OUTPUT, ZSTD_OUTPUT, true));
    }
}
