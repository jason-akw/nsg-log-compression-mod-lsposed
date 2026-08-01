#define _GNU_SOURCE

#include <elf.h>
#include <link.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

typedef int64_t jlong;
typedef void JNIEnv;
typedef void *jclass;

#define JNIEXPORT __attribute__((visibility("default")))
#define JNICALL

/*
 * QuickTest statically links Arch::ArchiveCompressor into
 * libqtrun_arch_jni.so. Release builds are stripped, but the Itanium C++ ABI
 * RTTI name and vtable relationship remain available after relocation:
 *
 *   "N4Arch17ArchiveCompressorE"
 *       <- type_info::name
 *       <- vtable[-1] (type_info)
 *       <- destructor, deleting destructor, run()
 *
 * Following that graph in the loaded image avoids every version-specific
 * offset. The replacement is the first ARM64 RET instruction in run() itself,
 * preserving the previous same-image return-stub behavior.
 */

static const unsigned char ARCHIVE_COMPRESSOR_RTTI[] =
        "N4Arch17ArchiveCompressorE";
static const char TARGET_LIBRARY[] = "libqtrun_arch_jni.so";
static const uint32_t ARM64_RET = 0xd65f03c0U;
static const size_t MAX_RET_SCAN = 0x1000U;

enum GuardError {
    GUARD_LIBRARY_NOT_LOADED = -1,
    GUARD_IMAGE_INVALID = -2,
    GUARD_RTTI_NOT_UNIQUE = -3,
    GUARD_TYPEINFO_NOT_UNIQUE = -4,
    GUARD_VTABLE_NOT_UNIQUE = -5,
    GUARD_VTABLE_INVALID = -6,
    GUARD_RETURN_STUB_NOT_FOUND = -7,
    GUARD_PAGE_PERMISSIONS_UNKNOWN = -8,
    GUARD_MPROTECT_WRITE_FAILED = -9,
    GUARD_SLOT_CHANGED = -10,
    GUARD_MPROTECT_RESTORE_FAILED = -11,
    GUARD_PATCH_VERIFY_FAILED = -12
};

struct TargetImage {
    uintptr_t base;
    const Elf64_Phdr *program_headers;
    size_t program_header_count;
};

static uintptr_t patched_base;
static uintptr_t patched_slot;
static uintptr_t patched_original;
static uintptr_t patched_replacement;

static int name_ends_with(const char *path, const char *name) {
    if (path == NULL || name == NULL) {
        return 0;
    }
    size_t path_length = strlen(path);
    size_t name_length = strlen(name);
    return path_length >= name_length
            && memcmp(path + path_length - name_length, name, name_length) == 0;
}

static int find_target_image(
        struct dl_phdr_info *info,
        size_t size,
        void *data) {
    (void) size;
    struct TargetImage *target = (struct TargetImage *) data;
    if (!name_ends_with(info->dlpi_name, TARGET_LIBRARY)) {
        return 0;
    }
    target->base = (uintptr_t) info->dlpi_addr;
    target->program_headers = (const Elf64_Phdr *) info->dlpi_phdr;
    target->program_header_count = (size_t) info->dlpi_phnum;
    return 1;
}

static int valid_target_image(const struct TargetImage *target) {
    if (target == NULL
            || target->base == 0U
            || target->program_headers == NULL
            || target->program_header_count == 0U
            || target->program_header_count > 1024U) {
        return 0;
    }
    const Elf64_Ehdr *header = (const Elf64_Ehdr *) target->base;
    return header->e_ident[EI_MAG0] == ELFMAG0
            && header->e_ident[EI_MAG1] == ELFMAG1
            && header->e_ident[EI_MAG2] == ELFMAG2
            && header->e_ident[EI_MAG3] == ELFMAG3
            && header->e_ident[EI_CLASS] == ELFCLASS64
            && header->e_ident[EI_DATA] == ELFDATA2LSB
            && header->e_machine == EM_AARCH64;
}

static int range_inside_load_segment(
        const struct TargetImage *target,
        uintptr_t address,
        size_t length,
        uint32_t required_flags,
        uint32_t forbidden_flags) {
    if (length == 0U || address + length < address) {
        return 0;
    }
    for (size_t index = 0; index < target->program_header_count; ++index) {
        const Elf64_Phdr *segment = &target->program_headers[index];
        if (segment->p_type != PT_LOAD
                || (segment->p_flags & required_flags) != required_flags
                || (segment->p_flags & forbidden_flags) != 0U) {
            continue;
        }
        uintptr_t start = target->base + (uintptr_t) segment->p_vaddr;
        uintptr_t end = start + (uintptr_t) segment->p_memsz;
        if (end < start) {
            continue;
        }
        if (address >= start && address + length <= end) {
            return 1;
        }
    }
    return 0;
}

static size_t find_bytes(
        const struct TargetImage *target,
        const unsigned char *needle,
        size_t needle_length,
        uintptr_t *only_match) {
    size_t matches = 0U;
    for (size_t index = 0; index < target->program_header_count; ++index) {
        const Elf64_Phdr *segment = &target->program_headers[index];
        if (segment->p_type != PT_LOAD
                || (segment->p_flags & PF_R) == 0U
                || segment->p_memsz < needle_length) {
            continue;
        }
        const unsigned char *start = (const unsigned char *)
                (target->base + (uintptr_t) segment->p_vaddr);
        size_t limit = (size_t) segment->p_memsz - needle_length;
        for (size_t offset = 0; offset <= limit; ++offset) {
            if (start[offset] != needle[0]) {
                continue;
            }
            if (memcmp(start + offset, needle, needle_length) == 0) {
                *only_match = (uintptr_t) (start + offset);
                ++matches;
                if (matches > 1U) {
                    return matches;
                }
            }
        }
    }
    return matches;
}

static size_t find_pointer(
        const struct TargetImage *target,
        uintptr_t value,
        uintptr_t *only_match) {
    size_t matches = 0U;
    const size_t alignment = sizeof(uintptr_t);
    for (size_t index = 0; index < target->program_header_count; ++index) {
        const Elf64_Phdr *segment = &target->program_headers[index];
        if (segment->p_type != PT_LOAD
                || (segment->p_flags & PF_R) == 0U
                || (segment->p_flags & PF_X) != 0U
                || segment->p_memsz < alignment) {
            continue;
        }
        uintptr_t start = target->base + (uintptr_t) segment->p_vaddr;
        uintptr_t end = start + (uintptr_t) segment->p_memsz;
        uintptr_t cursor = (start + alignment - 1U) & ~(alignment - 1U);
        while (cursor <= end - alignment) {
            uintptr_t candidate;
            memcpy(&candidate, (const void *) cursor, sizeof(candidate));
            if (candidate == value) {
                *only_match = cursor;
                ++matches;
                if (matches > 1U) {
                    return matches;
                }
            }
            cursor += alignment;
        }
    }
    return matches;
}

static uintptr_t read_pointer(uintptr_t address) {
    uintptr_t value;
    memcpy(&value, (const void *) address, sizeof(value));
    return value;
}

static uintptr_t find_return_stub(
        const struct TargetImage *target,
        uintptr_t function) {
    for (size_t offset = 0U; offset <= MAX_RET_SCAN; offset += 4U) {
        uintptr_t address = function + offset;
        if (!range_inside_load_segment(
                target, address, sizeof(uint32_t), PF_R | PF_X, 0U)) {
            return 0U;
        }
        uint32_t instruction;
        memcpy(&instruction, (const void *) address, sizeof(instruction));
        if (instruction == ARM64_RET) {
            return address;
        }
    }
    return 0U;
}

static int page_protection(uintptr_t address) {
    FILE *maps = fopen("/proc/self/maps", "r");
    if (maps == NULL) {
        return 0;
    }
    char line[512];
    int protection = 0;
    while (fgets(line, sizeof(line), maps) != NULL) {
        unsigned long long start;
        unsigned long long end;
        char permissions[5] = {0};
        if (sscanf(line, "%llx-%llx %4s", &start, &end, permissions) != 3) {
            continue;
        }
        if (address < (uintptr_t) start || address >= (uintptr_t) end) {
            continue;
        }
        if (permissions[0] == 'r') {
            protection |= PROT_READ;
        }
        if (permissions[1] == 'w') {
            protection |= PROT_WRITE;
        }
        if (permissions[2] == 'x') {
            protection |= PROT_EXEC;
        }
        break;
    }
    fclose(maps);
    return protection;
}

static jlong patch_archive_compressor(const struct TargetImage *target) {
    uintptr_t rtti_name = 0U;
    if (find_bytes(
            target,
            ARCHIVE_COMPRESSOR_RTTI,
            sizeof(ARCHIVE_COMPRESSOR_RTTI),
            &rtti_name) != 1U) {
        return GUARD_RTTI_NOT_UNIQUE;
    }

    uintptr_t typeinfo_name_pointer = 0U;
    if (find_pointer(target, rtti_name, &typeinfo_name_pointer) != 1U
            || typeinfo_name_pointer < target->base + sizeof(uintptr_t)) {
        return GUARD_TYPEINFO_NOT_UNIQUE;
    }
    uintptr_t typeinfo = typeinfo_name_pointer - sizeof(uintptr_t);

    uintptr_t vtable_typeinfo_pointer = 0U;
    if (find_pointer(target, typeinfo, &vtable_typeinfo_pointer) != 1U) {
        return GUARD_VTABLE_NOT_UNIQUE;
    }

    /*
     * Itanium ABI vtable layout from the typeinfo word:
     *   +0  typeinfo
     *   +8  complete destructor
     *   +16 deleting destructor
     *   +24 Poco::Runnable::run override
     */
    uintptr_t first_destructor_slot =
            vtable_typeinfo_pointer + sizeof(uintptr_t);
    uintptr_t deleting_destructor_slot =
            first_destructor_slot + sizeof(uintptr_t);
    uintptr_t run_slot = deleting_destructor_slot + sizeof(uintptr_t);
    if (!range_inside_load_segment(
            target,
            first_destructor_slot,
            3U * sizeof(uintptr_t),
            PF_R,
            PF_X)) {
        return GUARD_VTABLE_INVALID;
    }

    uintptr_t first_destructor = read_pointer(first_destructor_slot);
    uintptr_t deleting_destructor = read_pointer(deleting_destructor_slot);
    uintptr_t run = read_pointer(run_slot);
    if (!range_inside_load_segment(
                target, first_destructor, sizeof(uint32_t), PF_R | PF_X, 0U)
            || !range_inside_load_segment(
                target, deleting_destructor, sizeof(uint32_t), PF_R | PF_X, 0U)
            || !range_inside_load_segment(
                target, run, sizeof(uint32_t), PF_R | PF_X, 0U)
            || run == first_destructor
            || run == deleting_destructor) {
        return GUARD_VTABLE_INVALID;
    }

    uintptr_t replacement = find_return_stub(target, run);
    if (replacement == 0U) {
        return GUARD_RETURN_STUB_NOT_FOUND;
    }

    int original_protection = page_protection(run_slot);
    if ((original_protection & PROT_READ) == 0) {
        return GUARD_PAGE_PERMISSIONS_UNKNOWN;
    }
    long page_size_value = sysconf(_SC_PAGESIZE);
    if (page_size_value <= 0
            || ((uintptr_t) page_size_value
                    & ((uintptr_t) page_size_value - 1U)) != 0U) {
        return GUARD_PAGE_PERMISSIONS_UNKNOWN;
    }
    uintptr_t page_size = (uintptr_t) page_size_value;
    uintptr_t page_start = run_slot & ~(page_size - 1U);
    uintptr_t page_end =
            (run_slot + sizeof(uintptr_t) + page_size - 1U)
                    & ~(page_size - 1U);
    size_t page_length = (size_t) (page_end - page_start);

    if (mprotect(
            (void *) page_start,
            page_length,
            original_protection | PROT_WRITE) != 0) {
        return GUARD_MPROTECT_WRITE_FAILED;
    }

    uintptr_t expected = run;
    int exchanged = __atomic_compare_exchange_n(
            (uintptr_t *) run_slot,
            &expected,
            replacement,
            0,
            __ATOMIC_SEQ_CST,
            __ATOMIC_SEQ_CST);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);

    int restore_result = mprotect(
            (void *) page_start,
            page_length,
            original_protection);
    if (!exchanged && expected != replacement) {
        return GUARD_SLOT_CHANGED;
    }
    if (restore_result != 0) {
        return GUARD_MPROTECT_RESTORE_FAILED;
    }
    if (read_pointer(run_slot) != replacement) {
        return GUARD_PATCH_VERIFY_FAILED;
    }

    patched_base = target->base;
    patched_slot = run_slot;
    patched_original = run;
    patched_replacement = replacement;
    return (jlong) (run_slot - target->base);
}

JNIEXPORT jlong JNICALL
Java_com_codex_quicktestzstd_XposedInit_installArchiveCompressorGuardNative(
        JNIEnv *environment,
        jclass type) {
    (void) environment;
    (void) type;

    struct TargetImage target = {0U, NULL, 0U};
    dl_iterate_phdr(find_target_image, &target);
    if (!valid_target_image(&target)) {
        return target.base == 0U
                ? GUARD_LIBRARY_NOT_LOADED
                : GUARD_IMAGE_INVALID;
    }

    if (patched_base == target.base && patched_slot != 0U) {
        uintptr_t current = read_pointer(patched_slot);
        if (current == patched_replacement) {
            return (jlong) (patched_slot - patched_base);
        }
        if (current != patched_original) {
            return GUARD_SLOT_CHANGED;
        }
    }
    return patch_archive_compressor(&target);
}
