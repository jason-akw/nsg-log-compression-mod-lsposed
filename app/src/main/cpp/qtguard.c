typedef unsigned char jboolean;
typedef long long jlong;

static long raw_mprotect(unsigned long address, unsigned long length, long protection) {
    register unsigned long x0 __asm__("x0") = address;
    register unsigned long x1 __asm__("x1") = length;
    register unsigned long x2 __asm__("x2") = (unsigned long) protection;
    register unsigned long x8 __asm__("x8") = 226;
    __asm__ volatile(
            "svc 0"
            : "+r"(x0)
            : "r"(x1), "r"(x2), "r"(x8)
            : "memory", "cc");
    return (long) x0;
}

__attribute__((visibility("default")))
jboolean Java_com_codex_quicktestzstd_XposedInit_patchArchiveCompressorNative(
        void *environment,
        void *type,
        jlong slot_value,
        jlong expected_value,
        jlong replacement_value) {
    (void) environment;
    (void) type;
    unsigned long slot = (unsigned long) slot_value;
    volatile unsigned long long *pointer =
            (volatile unsigned long long *) slot;
    if (*pointer == (unsigned long long) replacement_value) {
        return 1;
    }
    if (*pointer != (unsigned long long) expected_value) {
        return 0;
    }
    unsigned long page = slot & ~4095UL;
    if (raw_mprotect(page, 4096UL, 3) != 0) {
        return 0;
    }
    *pointer = (unsigned long long) replacement_value;
    __asm__ volatile("dmb ish" ::: "memory");
    long restored = raw_mprotect(page, 4096UL, 1);
    return restored == 0
            && *pointer == (unsigned long long) replacement_value;
}
