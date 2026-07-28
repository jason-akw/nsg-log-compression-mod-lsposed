package io.airlift.compress.zstd;

import io.airlift.compress.IncompatibleJvmException;
import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteOrder;
import sun.misc.Unsafe;

/** Android-compatible replacement for aircompressor's UnsafeUtil. */
final class UnsafeUtil {
    public static final Unsafe UNSAFE;
    public static final int BYTE_ARRAY_BASE_OFFSET;
    private static final long ADDRESS_OFFSET;

    private UnsafeUtil() {
    }

    static {
        if (!ByteOrder.nativeOrder().equals(ByteOrder.LITTLE_ENDIAN)) {
            throw new IncompatibleJvmException(
                    String.format("Zstandard requires a little endian platform (found %s)",
                            ByteOrder.nativeOrder()));
        }
        try {
            Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            UNSAFE = (Unsafe) theUnsafe.get(null);
            BYTE_ARRAY_BASE_OFFSET = UNSAFE.arrayBaseOffset(byte[].class);
            try {
                ADDRESS_OFFSET = UNSAFE.objectFieldOffset(
                        Buffer.class.getDeclaredField("address"));
            } catch (NoSuchFieldException e) {
                throw new IncompatibleJvmException(
                        "Zstandard requires access to java.nio.Buffer raw address field");
            }
        } catch (Exception e) {
            throw new IncompatibleJvmException(
                    "Zstandard requires access to sun.misc.Unsafe: " + e);
        }
    }

    public static long getAddress(Buffer buffer) {
        if (!buffer.isDirect()) {
            throw new IllegalArgumentException("buffer is not direct");
        }
        return UNSAFE.getLong(buffer, ADDRESS_OFFSET);
    }

    /**
     * Android hides the five-argument Unsafe.copyMemory overload from app code.
     * The streaming zstd path uses it for byte-array to byte-array copies, so
     * keep that operation on the public Java side instead.
     */
    public static void copyMemory(
            Unsafe ignored,
            Object sourceBase, long sourceOffset,
            Object targetBase, long targetOffset, long bytes) {
        if (!(sourceBase instanceof byte[]) || !(targetBase instanceof byte[])) {
            throw new UnsupportedOperationException(
                    "Android zstd copy requires byte-array bases");
        }
        if (bytes < 0 || bytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid zstd copy length: " + bytes);
        }
        int sourceIndex = (int) (sourceOffset - BYTE_ARRAY_BASE_OFFSET);
        int targetIndex = (int) (targetOffset - BYTE_ARRAY_BASE_OFFSET);
        System.arraycopy(
                (byte[]) sourceBase, sourceIndex,
                (byte[]) targetBase, targetIndex, (int) bytes);
    }
}
