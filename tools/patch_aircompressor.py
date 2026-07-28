import struct
import sys
from pathlib import Path


def u1(data, off):
    return data[off], off + 1


def u2(data, off):
    return struct.unpack_from(">H", data, off)[0], off + 2


def u4(data, off):
    return struct.unpack_from(">I", data, off)[0], off + 4


def read_cp(data, off):
    count, off = u2(data, off)
    cp = [None] * count
    i = 1
    while i < count:
        tag, off = u1(data, off)
        if tag == 1:
            n, off = u2(data, off)
            raw = bytes(data[off:off + n])
            off += n
            cp[i] = (tag, raw)
        elif tag in (3, 4):
            cp[i] = (tag, bytes(data[off:off + 4]))
            off += 4
        elif tag in (5, 6):
            cp[i] = (tag, bytes(data[off:off + 8]))
            off += 8
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            cp[i] = (tag, struct.unpack_from(">H", data, off)[0])
            off += 2
        elif tag in (9, 10, 11, 12, 17, 18):
            a, b = struct.unpack_from(">HH", data, off)
            cp[i] = (tag, a, b)
            off += 4
        elif tag == 15:
            a = data[off]
            b = struct.unpack_from(">H", data, off + 1)[0]
            cp[i] = (tag, a, b)
            off += 3
        else:
            raise ValueError(f"unknown constant-pool tag {tag} at {i}")
        i += 1
    return cp, off


def utf8(cp, index):
    item = cp[index]
    return item[1].decode("utf-8") if item and item[0] == 1 else None


def class_name(cp, index):
    item = cp[index]
    return utf8(cp, item[1]) if item and item[0] == 7 else None


def cp_bytes(item):
    tag = item[0]
    if tag == 1:
        raw = item[1]
        return bytes([tag]) + struct.pack(">H", len(raw)) + raw
    if tag in (3, 4, 5, 6):
        return bytes([tag]) + item[1]
    if tag in (7, 8, 16, 19, 20):
        return bytes([tag]) + struct.pack(">H", item[1])
    if tag in (9, 10, 11, 12, 17, 18):
        return bytes([tag]) + struct.pack(">HH", item[1], item[2])
    if tag == 15:
        return bytes([tag, item[1]]) + struct.pack(">H", item[2])
    raise ValueError(tag)


def patch(path):
    data = bytearray(path.read_bytes())
    if data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError(path)
    cp, cp_end = read_cp(data, 8)
    target_class = None
    target_class_utf = None
    target_name = None
    target_desc = None
    for i, item in enumerate(cp):
        if item and item[0] == 1:
            value = utf8(cp, i)
            if value == "io/airlift/compress/zstd/UnsafeUtil":
                target_class_utf = i
            elif value == "BYTE_ARRAY_BASE_OFFSET":
                target_name = i
            elif value == "I":
                target_desc = i
    if target_class_utf is None:
        cp.append((1, b"io/airlift/compress/zstd/UnsafeUtil"))
        target_class_utf = len(cp) - 1
    for i, item in enumerate(cp):
        if item and item[0] == 7 and item[1] == target_class_utf:
            target_class = i
            break
    if target_class is None:
        cp.append((7, target_class_utf))
        target_class = len(cp) - 1
    if target_name is None:
        cp.append((1, b"BYTE_ARRAY_BASE_OFFSET"))
        target_name = len(cp) - 1
    if target_desc is None:
        cp.append((1, b"I"))
        target_desc = len(cp) - 1
    cp.append((12, target_name, target_desc))
    target_nt = len(cp) - 1
    changed = 0
    for i, item in enumerate(cp):
        if item and item[0] == 9:
            owner = class_name(cp, item[1])
            nt = cp[item[2]]
            if owner == "sun/misc/Unsafe" and nt[0] == 12 \
                    and utf8(cp, nt[1]) == "ARRAY_BYTE_BASE_OFFSET" \
                    and utf8(cp, nt[2]) == "I":
                cp[i] = (9, target_class, target_nt)
                changed += 1
    if not changed:
        changed = 0

    # Rewrite the hidden Unsafe.copyMemory(Object,long,Object,long,long)
    # invokevirtual to a static Android-compatible helper on UnsafeUtil.
    copy_name = None
    copy_desc = None
    for i, item in enumerate(cp):
        if item and item[0] == 1:
            value = utf8(cp, i)
            if value == "copyMemory":
                copy_name = i
            elif value == "(Ljava/lang/Object;JLjava/lang/Object;JJ)V":
                copy_desc = i
    target_copy_desc = None
    target_copy_desc_text = "(Lsun/misc/Unsafe;Ljava/lang/Object;JLjava/lang/Object;JJ)V"
    for i, item in enumerate(cp):
        if item and item[0] == 1 and utf8(cp, i) == target_copy_desc_text:
            target_copy_desc = i
            break
    if target_copy_desc is None:
        cp.append((1, target_copy_desc_text.encode("utf-8")))
        target_copy_desc = len(cp) - 1
    if copy_name is not None and copy_desc is not None:
        cp.append((12, copy_name, target_copy_desc))
        copy_nt = len(cp) - 1
        cp.append((10, target_class, copy_nt))
        copy_method = len(cp) - 1
    else:
        copy_method = None

    copy_patches = []
    if copy_method is not None:
        # Locate Code attributes and replace invoke-virtual operands.
        copy_patches = patch_copy_invokes(data, cp_end, cp)
        changed += len(copy_patches)
    if not changed:
        return False
    out = bytearray(data[:8])
    out += struct.pack(">H", len(cp))
    for i in range(1, len(cp)):
        item = cp[i]
        if item is None:
            continue
        out += cp_bytes(item)
    # Copy everything after the original constant pool.
    new_cp_end = len(out)
    out += data[cp_end:]
    cp_shift = new_cp_end - cp_end
    for position, _original_target in copy_patches:
        patched_position = position + cp_shift
        out[patched_position] = 0xb8  # invokestatic
        # The newly appended Methodref is the replacement target.  The
        # second tuple item is retained only for diagnostics; it is the old
        # Unsafe Methodref index and must not be written after the CP grows.
        struct.pack_into(">H", out, patched_position + 1, copy_method)
    path.write_bytes(out)
    return True


def skip_attributes(data, off, count):
    for _ in range(count):
        _, off = u2(data, off)
        length, off = u4(data, off)
        off += length
    return off


def patch_copy_invokes(data, cp_end, cp):
    """Patch invoke-virtual Unsafe.copyMemory references in Code attributes."""
    # Work on a mutable copy and return the number of replacements. The
    # constant-pool length is unchanged until the caller serializes it, so
    # offsets after cp_end remain valid only for the original data. We scan the
    # class structure using the original cp and patch bytecode in place.
    off = cp_end
    _, off = u2(data, off)  # access_flags
    _, off = u2(data, off)  # this_class
    _, off = u2(data, off)  # super_class
    interfaces, off = u2(data, off)
    off += 2 * interfaces
    fields, off = u2(data, off)
    for _ in range(fields):
        off += 6
        count, off = u2(data, off)
        off = skip_attributes(data, off, count)
    methods, off = u2(data, off)
    replacements = []
    for _ in range(methods):
        off += 6
        count, off = u2(data, off)
        for _ in range(count):
            _, off = u2(data, off)
            length, attr_start = u4(data, off)
            attr_end = attr_start + length
            name = utf8(cp, struct.unpack_from(">H", data, off - 2)[0])
            if name == "Code":
                p = attr_start
                p += 4  # max_stack, max_locals
                code_length, p = u4(data, p)
                code_start = p
                code_end = p + code_length
                # Scan for the exact invoke-virtual opcode/index pair rather
                # than depending on a full JVM bytecode decoder. The operands
                # are a unique constant-pool index, so false positives are not
                # possible in these small generated classes.
                q = code_start
                while q + 2 < code_end:
                    if data[q] == 0xb6:  # JVM invokevirtual
                        index = struct.unpack_from(">H", data, q + 1)[0]
                        if index < len(cp):
                            item = cp[index]
                            if item and item[0] == 10:
                                owner = class_name(cp, item[1])
                                nt = cp[item[2]]
                                if (owner == "sun/misc/Unsafe" and nt[0] == 12
                                        and utf8(cp, nt[1]) == "copyMemory"
                                        and utf8(cp, nt[2]) == "(Ljava/lang/Object;JLjava/lang/Object;JJ)V"):
                                    replacements.append((q, index))
                    q += 1
                # Exception table and nested attributes follow; no need to
                # parse them because attr_end is authoritative.
            off = attr_end
    return replacements


def instruction_length(data, off, end):
    opcode = data[off]
    fixed = {
        0x10: 2, 0x11: 3, 0x12: 2, 0x13: 3, 0x14: 3,
        0x15: 2, 0x16: 2, 0x17: 2, 0x18: 2, 0x19: 2,
        0x36: 2, 0x37: 2, 0x38: 2, 0x39: 2, 0x3a: 2,
        0x84: 3,
        0x99: 3, 0x9a: 3, 0x9b: 3, 0x9c: 3, 0x9d: 3, 0x9e: 3,
        0x9f: 3, 0xa0: 3, 0xa1: 3, 0xa2: 3, 0xa3: 3, 0xa4: 3,
        0xa5: 3, 0xa6: 3, 0xa7: 3, 0xa8: 3, 0xc6: 3, 0xc7: 3,
        0xb2: 3, 0xb3: 3, 0xb4: 3, 0xb5: 3,
        0xb6: 3, 0xb7: 3, 0xb8: 3, 0xb9: 5, 0xba: 5,
        0xbb: 3, 0xbd: 3, 0xc0: 3, 0xc1: 3, 0xc5: 4,
        0x01: 1,
    }
    if opcode == 0xaa:  # tableswitch
        p = off + 1
        while (p - off) % 4:
            p += 1
        p += 12
        low, high = struct.unpack_from(">ii", data, p - 8)
        return p - off + 4 * (high - low + 1)
    if opcode == 0xab:  # lookupswitch
        p = off + 1
        while (p - off) % 4:
            p += 1
        npairs = struct.unpack_from(">i", data, p + 4)[0]
        return p - off + 8 + 8 * npairs
    if opcode == 0xc4:  # wide
        return 6 if data[off + 1] == 0x84 else 4
    if opcode == 0xc8 or opcode == 0xc9:
        return 5
    return fixed.get(opcode, 1)


if __name__ == "__main__":
    count = 0
    for arg in sys.argv[1:]:
        p = Path(arg)
        if patch(p):
            count += 1
    print(f"patched {count} class files")
