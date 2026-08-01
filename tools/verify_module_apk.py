#!/usr/bin/env python3
"""Verify that a built LSPosed module APK is installable and complete.

The verifier intentionally uses only the Python standard library so it can run
both locally and on GitHub Actions. It covers the package invariants that have
caused real installation/runtime failures: stored/aligned resources.arsc,
required Xposed assets, ARM64-only native payloads, 16 KiB-compatible ELF load
segments, recommended LSPosed scope metadata, and the exported native
guard/rapidgzip JNI entry points.
"""

from __future__ import annotations

import argparse
import hashlib
import struct
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path


EM_AARCH64 = 183
ET_DYN = 3
PT_LOAD = 1
ZIP_LOCAL_HEADER = struct.Struct("<IHHHHHIIIHH")
ELF64_HEADER_SIZE = 64
ELF64_PROGRAM_HEADER_SIZE = 56
MIN_ANDROID_PAGE_ALIGNMENT = 0x4000

XPOSED_ENTRY = b"com.codex.quicktestzstd.XposedInit"
RAPIDGZIP_CLASS = b"Lcom/codex/quicktestzstd/RapidGzipInputStream;"
GUARD_JNI_SYMBOL = (
    b"Java_com_codex_quicktestzstd_XposedInit_"
    b"installArchiveCompressorGuardNative"
)
RAPIDGZIP_JNI_SYMBOLS = (
    b"Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeOpen",
    b"Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeRead",
    b"Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeClose",
    b"Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeVersion",
)
QTGUARD = "lib/arm64-v8a/libqtguard.so"
RAPIDGZIP_JNI = "lib/arm64-v8a/librapidgzip_jni.so"
ZSTD_JNI = "lib/arm64-v8a/libzstd-jni-1.5.7-11.so"
REQUIRED_ENTRIES = {
    "AndroidManifest.xml",
    "classes.dex",
    "resources.arsc",
    "assets/xposed_init",
    QTGUARD,
    RAPIDGZIP_JNI,
    ZSTD_JNI,
}


class VerificationError(RuntimeError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise VerificationError(message)


@dataclass(frozen=True)
class ElfSummary:
    entry: str
    bytes: int
    sha256: str
    load_segments: int
    minimum_load_alignment: int


def zip_data_offset(apk: Path, info: zipfile.ZipInfo) -> int:
    with apk.open("rb") as stream:
        stream.seek(info.header_offset)
        header = stream.read(ZIP_LOCAL_HEADER.size)
    require(len(header) == ZIP_LOCAL_HEADER.size, "truncated ZIP local header")
    values = ZIP_LOCAL_HEADER.unpack(header)
    require(values[0] == 0x04034B50, "invalid ZIP local header signature")
    name_size, extra_size = values[-2:]
    return info.header_offset + ZIP_LOCAL_HEADER.size + name_size + extra_size


def verify_elf(
    entry: str, data: bytes, required_symbols: tuple[bytes, ...]
) -> ElfSummary:
    require(len(data) >= ELF64_HEADER_SIZE, f"{entry}: truncated ELF")
    require(data[:4] == b"\x7fELF", f"{entry}: not an ELF image")
    require(data[4] == 2, f"{entry}: ELF is not 64-bit")
    require(data[5] == 1, f"{entry}: ELF is not little-endian")
    require(struct.unpack_from("<H", data, 0x10)[0] == ET_DYN,
            f"{entry}: ELF is not a shared object")
    require(struct.unpack_from("<H", data, 0x12)[0] == EM_AARCH64,
            f"{entry}: ELF is not ARM64")

    program_offset = struct.unpack_from("<Q", data, 0x20)[0]
    program_entry_size = struct.unpack_from("<H", data, 0x36)[0]
    program_count = struct.unpack_from("<H", data, 0x38)[0]
    require(program_entry_size >= ELF64_PROGRAM_HEADER_SIZE,
            f"{entry}: invalid program-header size")
    require(0 < program_count <= 1024, f"{entry}: invalid program-header count")
    require(
        program_offset + program_count * program_entry_size <= len(data),
        f"{entry}: program headers exceed file",
    )

    alignments: list[int] = []
    for index in range(program_count):
        header_offset = program_offset + index * program_entry_size
        values = struct.unpack_from("<IIQQQQQQ", data, header_offset)
        if values[0] != PT_LOAD:
            continue
        file_offset, virtual_address = values[2], values[3]
        file_size, alignment = values[5], values[7]
        require(file_offset + file_size <= len(data),
                f"{entry}: PT_LOAD exceeds file")
        require(alignment >= MIN_ANDROID_PAGE_ALIGNMENT,
                f"{entry}: PT_LOAD alignment {alignment:#x} is below 16 KiB")
        require(file_offset % alignment == virtual_address % alignment,
                f"{entry}: PT_LOAD file/virtual alignment mismatch")
        alignments.append(alignment)
    require(alignments, f"{entry}: ELF has no PT_LOAD segments")

    if required_symbols:
        section_offset = struct.unpack_from("<Q", data, 0x28)[0]
        section_entry_size = struct.unpack_from("<H", data, 0x3A)[0]
        section_count = struct.unpack_from("<H", data, 0x3C)[0]
        section_names_index = struct.unpack_from("<H", data, 0x3E)[0]
        require(section_entry_size >= 64 and 0 < section_count <= 4096,
                f"{entry}: invalid section-header table")
        require(section_names_index < section_count,
                f"{entry}: invalid section-name table index")
        require(section_offset + section_count * section_entry_size <= len(data),
                f"{entry}: section headers exceed file")

        def section(index: int) -> tuple[int, ...]:
            return struct.unpack_from(
                "<IIQQQQIIQQ", data,
                section_offset + index * section_entry_size,
            )

        names_section = section(section_names_index)
        names_start, names_size = names_section[4], names_section[5]
        require(names_start + names_size <= len(data),
                f"{entry}: section-name table exceeds file")
        names = data[names_start:names_start + names_size]
        sections: list[tuple[bytes, tuple[int, ...]]] = []
        for index in range(section_count):
            item = section(index)
            name_offset = item[0]
            require(name_offset < len(names), f"{entry}: invalid section name")
            name_end = names.find(b"\0", name_offset)
            require(name_end >= 0, f"{entry}: unterminated section name")
            sections.append((names[name_offset:name_end], item))

        dynamic_symbols = [item for name, item in sections if name == b".dynsym"]
        require(len(dynamic_symbols) == 1,
                f"{entry}: expected one .dynsym section")
        symbol_section = dynamic_symbols[0]
        symbols_offset, symbols_size = symbol_section[4], symbol_section[5]
        strings_index, symbol_size = symbol_section[6], symbol_section[9]
        require(strings_index < len(sections),
                f"{entry}: invalid .dynsym string-table link")
        strings_name, strings_section = sections[strings_index]
        require(strings_name == b".dynstr",
                f"{entry}: .dynsym does not reference .dynstr")
        strings_offset, strings_size = strings_section[4], strings_section[5]
        require(symbol_size >= 24 and symbols_size % symbol_size == 0,
                f"{entry}: invalid .dynsym layout")
        require(symbols_offset + symbols_size <= len(data),
                f"{entry}: .dynsym exceeds file")
        require(strings_offset + strings_size <= len(data),
                f"{entry}: .dynstr exceeds file")
        strings = data[strings_offset:strings_offset + strings_size]

        for required_symbol in required_symbols:
            matching_symbols = 0
            for cursor in range(
                symbols_offset, symbols_offset + symbols_size, symbol_size
            ):
                name_offset, info, other, section_index, value, _ = struct.unpack_from(
                    "<IBBHQQ", data, cursor
                )
                require(name_offset < len(strings), f"{entry}: invalid symbol name")
                name_end = strings.find(b"\0", name_offset)
                require(name_end >= 0, f"{entry}: unterminated symbol name")
                if strings[name_offset:name_end] != required_symbol:
                    continue
                binding = info >> 4
                visibility = other & 0x03
                require(binding in (1, 2),
                        f"{entry}: JNI symbol is not global/weak")
                require(visibility in (0, 3),
                        f"{entry}: JNI symbol is hidden")
                require(section_index != 0 and value != 0,
                        f"{entry}: JNI symbol is undefined")
                matching_symbols += 1
            require(
                matching_symbols == 1,
                f"{entry}: expected one exported {required_symbol!r}, "
                f"found {matching_symbols}",
            )

    return ElfSummary(
        entry=entry,
        bytes=len(data),
        sha256=hashlib.sha256(data).hexdigest(),
        load_segments=len(alignments),
        minimum_load_alignment=min(alignments),
    )


def verify(apk: Path) -> list[ElfSummary]:
    require(apk.is_file(), f"APK does not exist: {apk}")
    with zipfile.ZipFile(apk) as archive:
        bad_entry = archive.testzip()
        require(bad_entry is None, f"ZIP CRC failure: {bad_entry}")
        names = set(archive.namelist())
        missing = sorted(REQUIRED_ENTRIES - names)
        require(not missing, "missing APK entries: " + ", ".join(missing))

        native_entries = sorted(
            name for name in names if name.startswith("lib/") and name.endswith(".so")
        )
        unexpected_abis = sorted({
            name.split("/", 2)[1]
            for name in native_entries
            if not name.startswith("lib/arm64-v8a/")
        })
        require(not unexpected_abis,
                "unexpected native ABIs: " + ", ".join(unexpected_abis))

        resources = archive.getinfo("resources.arsc")
        require(resources.compress_type == zipfile.ZIP_STORED,
                "resources.arsc must be stored uncompressed")
        resources_offset = zip_data_offset(apk, resources)
        require(resources_offset % 4 == 0,
                f"resources.arsc data offset {resources_offset} is not 4-byte aligned")

        xposed_entry = archive.read("assets/xposed_init").strip()
        require(xposed_entry == XPOSED_ENTRY,
                f"unexpected Xposed entry: {xposed_entry!r}")
        manifest = archive.read("AndroidManifest.xml")
        require(
                b"xposedscope" in manifest
                or "xposedscope".encode("utf-16le") in manifest,
                "AndroidManifest.xml is missing xposedscope metadata")
        require(b"xposed_scope" in archive.read("resources.arsc"),
                "resources.arsc is missing the xposed_scope array")

        dex_entries = sorted(
            name for name in names
            if name.startswith("classes") and name.endswith(".dex")
        )
        require(any(RAPIDGZIP_CLASS in archive.read(name) for name in dex_entries),
                "RapidGzipInputStream is missing from classes.dex")

        return [
            verify_elf(QTGUARD, archive.read(QTGUARD), (GUARD_JNI_SYMBOL,)),
            verify_elf(
                RAPIDGZIP_JNI,
                archive.read(RAPIDGZIP_JNI),
                RAPIDGZIP_JNI_SYMBOLS,
            ),
            verify_elf(ZSTD_JNI, archive.read(ZSTD_JNI), ()),
        ]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apks", nargs="+", type=Path)
    arguments = parser.parse_args()

    failures: list[str] = []
    for apk in arguments.apks:
        try:
            summaries = verify(apk)
            print(f"PASS {apk}")
            print(f"  sha256={hashlib.sha256(apk.read_bytes()).hexdigest()}")
            print("  resources.arsc=stored,4-byte-aligned")
            for summary in summaries:
                print(
                    f"  {summary.entry}: bytes={summary.bytes} "
                    f"PT_LOAD={summary.load_segments} "
                    f"min_align={summary.minimum_load_alignment:#x} "
                    f"sha256={summary.sha256}"
                )
        except (OSError, zipfile.BadZipFile, VerificationError) as error:
            failures.append(f"FAIL {apk}: {error}")

    for failure in failures:
        print(failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
