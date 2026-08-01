package com.codex.quicktestzstd;

import android.content.Context;
import android.os.ParcelFileDescriptor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(AndroidJUnit4.class)
public final class RapidGzipInputStreamTest {
    private static final int CHUNK_SIZE = 4 * 1024 * 1024;

    private File directory;
    private byte[] chunk;
    private byte[] expectedDigest;

    @Before
    public void setUp() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        directory = new File(context.getCacheDir(), "rapidgzip-test");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("creating rapidgzip test directory failed");
        }
        chunk = new byte[CHUNK_SIZE];
        int state = 0x13579bdf;
        for (int index = 0; index < chunk.length; index++) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            chunk[index] = (byte) state;
        }
        MessageDigest expected = MessageDigest.getInstance("SHA-256");
        expected.update(chunk);
        expected.update(chunk);
        expected.update(chunk);
        expectedDigest = expected.digest();
    }

    @Test
    public void singleMemberMatchesExpectedBytes() throws Exception {
        File gzip = new File(directory, "single.gz");
        GZIPOutputStream output = new GZIPOutputStream(new FileOutputStream(gzip), 128 * 1024);
        try {
            output.write(chunk);
            output.write(chunk);
            output.write(chunk);
        } finally {
            output.close();
        }

        assertDecoded(gzip, 4);
        assertEquals("0.16.0", RapidGzipInputStream.version());
    }

    @Test
    public void concatenatedMembersMatchExpectedBytes() throws Exception {
        File gzip = new File(directory, "multi.gz");
        for (int member = 0; member < 3; member++) {
            GZIPOutputStream output = new GZIPOutputStream(
                    new FileOutputStream(gzip, member != 0),
                    128 * 1024);
            try {
                output.write(chunk);
            } finally {
                output.close();
            }
        }

        assertDecoded(gzip, 0);
    }

    @Test
    public void truncatedMemberReportsIOException() throws Exception {
        File gzip = new File(directory, "truncated.gz");
        GZIPOutputStream output = new GZIPOutputStream(new FileOutputStream(gzip), 128 * 1024);
        try {
            output.write(chunk);
            output.write(chunk);
            output.write(chunk);
        } finally {
            output.close();
        }
        RandomAccessFile truncate = new RandomAccessFile(gzip, "rw");
        try {
            truncate.setLength(gzip.length() - 100L);
        } finally {
            truncate.close();
        }

        try {
            readDigest(gzip, 4);
            fail("truncated gzip unexpectedly decoded successfully");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("rapidgzip"));
        }
    }

    private void assertDecoded(File gzip, int threads) throws Exception {
        DigestResult result = readDigest(gzip, threads);
        assertEquals(3L * CHUNK_SIZE, result.bytes);
        assertTrue(Arrays.equals(expectedDigest, result.digest));
    }

    private DigestResult readDigest(File gzip, int threads) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(
                gzip, ParcelFileDescriptor.MODE_READ_ONLY);
        InputStream input = null;
        try {
            input = RapidGzipInputStream.open(
                    context, null, descriptor.getFd(), threads);
        } finally {
            descriptor.close();
        }

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long bytes = 0L;
        byte[] buffer = new byte[128 * 1024];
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
        return new DigestResult(bytes, digest.digest());
    }

    private static final class DigestResult {
        final long bytes;
        final byte[] digest;

        DigestResult(long bytes, byte[] digest) {
            this.bytes = bytes;
            this.digest = digest;
        }
    }
}
