package com.codex.quicktestzstd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class DecodedGzipNameTest {
    @Test
    public void standardGzipFragmentBecomesPlainLogFragment() {
        assertEquals(
                "content://provider/document/id#capture.log",
                DecodedGzipName.forNativeReader(
                        "content://provider/document/id#capture.log.gz"));
    }

    @Test
    public void rotatedGzipSuffixBecomesCodecNeutral() {
        assertEquals(
                "content://provider/document/id#capture.log.3",
                DecodedGzipName.forNativeReader(
                        "content://provider/document/id#capture.log.gz.3"));
    }

    @Test
    public void numericThenGzipSuffixBecomesCodecNeutral() {
        assertEquals(
                "content://provider/document/id#capture.log.3",
                DecodedGzipName.forNativeReader(
                        "content://provider/document/id#capture.log.3.gz"));
    }

    @Test
    public void zstdAndPlainNamesAreNotChanged() {
        assertNull(DecodedGzipName.forNativeReader(
                "content://provider/document/id#capture.log.zst"));
        assertNull(DecodedGzipName.forNativeReader(
                "content://provider/document/id#capture.log"));
    }
}
