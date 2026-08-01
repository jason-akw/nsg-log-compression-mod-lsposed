#!/usr/bin/env python3
"""Verify the runtime ArchiveCompressor locator against APKs or ARM64 ELFs.

This uses only the Python standard library. It maps PT_LOAD segments, applies
R_AARCH64_RELATIVE relocations, then follows the same RTTI -> typeinfo ->
vtable -> run() pointer graph used by libqtguard at runtime.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import struct
import sys
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Iterable


TARGET_APK_ENTRY = "lib/arm64-v8a/libqtrun_arch_jni.so"
RTTI_NAME = b"N4Arch17ArchiveCompressorE\0"
ARM64_RET = b"\xc0\x03\x5f\xd6"
R_AARCH64_RELATIVE = 1027
PT_LOAD = 1
PF_X = 1
PF_R = 4
EM_AARCH64 = 183
SIMULATED_BASE = 0x0000001000000000
MAX_RET_SCAN = 0x1000


class VerificationError(RuntimeError):
    pass


@dataclass(frozen=True)
class Segment:
    flags: int
    offset: int
    vaddr: int
    filesz: int
    memsz: int


@dataclass(frozen=True)
class Result:
    source: str
    sha256: str
    elf_bytes: int
    relative_relocations: int
    rtti_offset: int
    typeinfo_offset: int
    vtable_typeinfo_offset: int
    run_slot_offset: int
    run_offset: int
    return_stub_offset: int
    return_stub_delta: int


def require(condition: bool, message: str) -> None:
    if not condition:
        raise VerificationError(message)


def read_input(path: Path) -> bytes:
    if path.suffix.lower() == ".apk":
        with zipfile.ZipFile(path) as archive:
            try:
                return archive.read(TARGET_APK_ENTRY)
            except KeyError as error:
                raise VerificationError(
                    f"{TARGET_APK_ENTRY} is missing from {path}"
                ) from error
    return path.read_bytes()


class Elf64Image:
    def __init__(self, data: bytes) -> None:
        self.data = data
        require(data[:4] == b"\x7fELF", "not an ELF image")
        require(data[4] == 2, "ELF is not 64-bit")
        require(data[5] == 1, "ELF is not little-endian")
        require(struct.unpack_from("<H", data, 0x12)[0] == EM_AARCH64,
                "ELF is not ARM64")
        self.segments = self._program_headers()
        self.sections = self._sections()

    def _program_headers(self) -> list[Segment]:
        offset = struct.unpack_from("<Q", self.data, 0x20)[0]
        entry_size = struct.unpack_from("<H", self.data, 0x36)[0]
        count = struct.unpack_from("<H", self.data, 0x38)[0]
        require(entry_size >= 56 and 0 < count <= 1024,
                "invalid program header table")
        result: list[Segment] = []
        for index in range(count):
            values = struct.unpack_from(
                "<IIQQQQQQ", self.data, offset + index * entry_size
            )
            if values[0] == PT_LOAD:
                result.append(
                    Segment(
                        flags=values[1],
                        offset=values[2],
                        vaddr=values[3],
                        filesz=values[5],
                        memsz=values[6],
                    )
                )
        require(result, "ELF has no PT_LOAD segments")
        return result

    def _sections(self) -> dict[str, tuple[int, ...]]:
        offset = struct.unpack_from("<Q", self.data, 0x28)[0]
        entry_size = struct.unpack_from("<H", self.data, 0x3A)[0]
        count = struct.unpack_from("<H", self.data, 0x3C)[0]
        names_index = struct.unpack_from("<H", self.data, 0x3E)[0]
        require(entry_size >= 64 and 0 < count <= 4096,
                "invalid section header table")

        def section(index: int) -> tuple[int, ...]:
            return struct.unpack_from(
                "<IIQQQQIIQQ", self.data, offset + index * entry_size
            )

        names_section = section(names_index)
        names = self.data[
            names_section[4]:names_section[4] + names_section[5]
        ]
        result: dict[str, tuple[int, ...]] = {}
        for index in range(count):
            item = section(index)
            end = names.find(b"\0", item[0])
            require(end >= 0, "unterminated section name")
            name = names[item[0]:end].decode("utf-8", "strict")
            result[name] = item
        return result

    def relative_relocations(self) -> Iterable[tuple[int, int]]:
        require(".rela.dyn" in self.sections, "ELF has no .rela.dyn section")
        section = self.sections[".rela.dyn"]
        offset, size, entry_size = section[4], section[5], section[9]
        require(entry_size >= 24 and size % entry_size == 0,
                "invalid .rela.dyn layout")
        for cursor in range(offset, offset + size, entry_size):
            relocation_offset, info, addend = struct.unpack_from(
                "<QQq", self.data, cursor
            )
            if (info & 0xFFFFFFFF) == R_AARCH64_RELATIVE:
                yield relocation_offset, addend

    def simulated_loaded_image(self) -> tuple[bytearray, int]:
        image_size = max(segment.vaddr + segment.memsz for segment in self.segments)
        require(image_size <= 512 * 1024 * 1024,
                "ELF mapped image is unexpectedly large")
        image = bytearray(image_size)
        for segment in self.segments:
            require(segment.offset + segment.filesz <= len(self.data),
                    "PT_LOAD exceeds the ELF file")
            image[segment.vaddr:segment.vaddr + segment.filesz] = self.data[
                segment.offset:segment.offset + segment.filesz
            ]
        relocation_count = 0
        for offset, addend in self.relative_relocations():
            require(offset + 8 <= len(image),
                    "relative relocation is outside the mapped image")
            struct.pack_into("<Q", image, offset, SIMULATED_BASE + addend)
            relocation_count += 1
        return image, relocation_count

    def segment_contains(
        self,
        address: int,
        size: int,
        required_flags: int,
        forbidden_flags: int = 0,
    ) -> bool:
        return any(
            (segment.flags & required_flags) == required_flags
            and (segment.flags & forbidden_flags) == 0
            and address >= segment.vaddr
            and address + size <= segment.vaddr + segment.memsz
            for segment in self.segments
        )

    def find_bytes(self, image: bytearray, needle: bytes) -> list[int]:
        matches: list[int] = []
        for segment in self.segments:
            if not (segment.flags & PF_R) or segment.memsz < len(needle):
                continue
            start = segment.vaddr
            end = start + segment.memsz
            cursor = image.find(needle, start, end)
            while cursor >= 0:
                matches.append(cursor)
                cursor = image.find(needle, cursor + 1, end)
        return matches

    def find_pointer(self, image: bytearray, value: int) -> list[int]:
        matches: list[int] = []
        encoded = struct.pack("<Q", value)
        for segment in self.segments:
            if not (segment.flags & PF_R) or (segment.flags & PF_X):
                continue
            cursor = (segment.vaddr + 7) & ~7
            end = segment.vaddr + segment.memsz
            while cursor + 8 <= end:
                if image[cursor:cursor + 8] == encoded:
                    matches.append(cursor)
                cursor += 8
        return matches


def exactly_one(values: list[int], description: str) -> int:
    require(
        len(values) == 1,
        f"expected one {description}, found {len(values)}: "
        + ", ".join(hex(value) for value in values[:8]),
    )
    return values[0]


def verify(path: Path) -> Result:
    data = read_input(path)
    elf = Elf64Image(data)
    image, relocation_count = elf.simulated_loaded_image()

    rtti = exactly_one(elf.find_bytes(image, RTTI_NAME), "RTTI name")
    name_pointer = exactly_one(
        elf.find_pointer(image, SIMULATED_BASE + rtti),
        "typeinfo name pointer",
    )
    require(name_pointer >= 8, "typeinfo name pointer underflow")
    typeinfo = name_pointer - 8
    vtable_typeinfo = exactly_one(
        elf.find_pointer(image, SIMULATED_BASE + typeinfo),
        "vtable typeinfo pointer",
    )

    run_slot = vtable_typeinfo + 24
    require(
        elf.segment_contains(vtable_typeinfo + 8, 24, PF_R, PF_X),
        "ArchiveCompressor virtual function slots are outside data",
    )
    first_destructor, deleting_destructor, run = (
        struct.unpack_from("<Q", image, vtable_typeinfo + offset)[0]
        - SIMULATED_BASE
        for offset in (8, 16, 24)
    )
    for description, function in (
        ("complete destructor", first_destructor),
        ("deleting destructor", deleting_destructor),
        ("run", run),
    ):
        require(
            elf.segment_contains(function, 4, PF_R | PF_X),
            f"{description} does not point into executable code: {function:#x}",
        )
    require(
        run not in (first_destructor, deleting_destructor),
        "run aliases an ArchiveCompressor destructor",
    )

    return_stub = -1
    for offset in range(0, MAX_RET_SCAN + 1, 4):
        address = run + offset
        if not elf.segment_contains(address, 4, PF_R | PF_X):
            break
        if image[address:address + 4] == ARM64_RET:
            return_stub = address
            break
    require(return_stub >= 0, "no ARM64 RET found near ArchiveCompressor::run")

    return Result(
        source=str(path),
        sha256=hashlib.sha256(data).hexdigest(),
        elf_bytes=len(data),
        relative_relocations=relocation_count,
        rtti_offset=rtti,
        typeinfo_offset=typeinfo,
        vtable_typeinfo_offset=vtable_typeinfo,
        run_slot_offset=run_slot,
        run_offset=run,
        return_stub_offset=return_stub,
        return_stub_delta=return_stub - run,
    )


def format_result(result: Result) -> str:
    return (
        f"PASS {result.source}\n"
        f"  sha256={result.sha256}\n"
        f"  rtti={result.rtti_offset:#x} "
        f"typeinfo={result.typeinfo_offset:#x} "
        f"vtable_typeinfo={result.vtable_typeinfo_offset:#x}\n"
        f"  run_slot={result.run_slot_offset:#x} "
        f"run={result.run_offset:#x} "
        f"ret={result.return_stub_offset:#x} "
        f"delta={result.return_stub_delta:#x}\n"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", nargs="+", type=Path, help="APK or ARM64 ELF")
    parser.add_argument("--json", action="store_true", help="emit JSON")
    arguments = parser.parse_args()

    results: list[Result] = []
    failures: list[str] = []
    for path in arguments.inputs:
        try:
            results.append(verify(path))
        except (OSError, zipfile.BadZipFile, VerificationError) as error:
            failures.append(f"FAIL {path}: {error}")

    if arguments.json:
        print(json.dumps(
            {
                "results": [asdict(result) for result in results],
                "failures": failures,
            },
            indent=2,
        ))
    else:
        for result in results:
            print(format_result(result), end="")
        for failure in failures:
            print(failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
