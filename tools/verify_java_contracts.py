#!/usr/bin/env python3
"""Verify the version-independent Java reflection contracts in QuickTest APKs.

The module deliberately does not embed AndroidX obfuscated member names.  This
standard-library-only verifier parses DEX class_data and checks the same field
types and method signatures that XposedInit resolves from live objects.
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path


ACC_STATIC = 0x0008
NO_INDEX = 0xFFFFFFFF


class VerificationError(RuntimeError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise VerificationError(message)


def read_uleb128(data: bytes, offset: int) -> tuple[int, int]:
    value = 0
    shift = 0
    for _ in range(5):
        require(offset < len(data), "truncated ULEB128")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
    raise VerificationError("ULEB128 exceeds 5 bytes")


@dataclass(frozen=True)
class FieldDef:
    owner: str
    name: str
    type: str


@dataclass(frozen=True)
class MethodDef:
    owner: str
    name: str
    return_type: str
    parameters: tuple[str, ...]
    access_flags: int

    @property
    def signature(self) -> str:
        return f"{self.name}({''.join(self.parameters)}){self.return_type}"


@dataclass
class ClassDef:
    descriptor: str
    superclass: str | None
    instance_fields: list[FieldDef]
    methods: list[MethodDef]


class DexFile:
    def __init__(self, data: bytes, source: str) -> None:
        self.data = data
        self.source = source
        require(data[:4] == b"dex\n", f"{source}: not a DEX file")
        require(len(data) >= 0x70, f"{source}: truncated DEX header")
        file_size = struct.unpack_from("<I", data, 0x20)[0]
        require(file_size <= len(data), f"{source}: invalid DEX file size")

        self.strings = self._strings()
        self.types = self._types()
        self.protos = self._protos()
        self.field_ids = self._field_ids()
        self.method_ids = self._method_ids()
        self.classes = self._classes()

    def table(self, size_offset: int) -> tuple[int, int]:
        size, offset = struct.unpack_from("<II", self.data, size_offset)
        return size, offset

    def _strings(self) -> list[str]:
        size, offset = self.table(0x38)
        require(offset + size * 4 <= len(self.data), "string_ids out of range")
        result: list[str] = []
        for index in range(size):
            string_offset = struct.unpack_from(
                "<I", self.data, offset + index * 4
            )[0]
            _, cursor = read_uleb128(self.data, string_offset)
            end = self.data.find(b"\0", cursor)
            require(end >= 0, "unterminated DEX string")
            raw = self.data[cursor:end].replace(b"\xc0\x80", b"\0")
            result.append(raw.decode("utf-8", "replace"))
        return result

    def _types(self) -> list[str]:
        size, offset = self.table(0x40)
        require(offset + size * 4 <= len(self.data), "type_ids out of range")
        return [
            self.strings[struct.unpack_from("<I", self.data, offset + i * 4)[0]]
            for i in range(size)
        ]

    def _protos(self) -> list[tuple[str, tuple[str, ...]]]:
        size, offset = self.table(0x48)
        require(offset + size * 12 <= len(self.data), "proto_ids out of range")
        result: list[tuple[str, tuple[str, ...]]] = []
        for index in range(size):
            _, return_index, parameters_offset = struct.unpack_from(
                "<III", self.data, offset + index * 12
            )
            parameters: tuple[str, ...] = ()
            if parameters_offset:
                count = struct.unpack_from("<I", self.data, parameters_offset)[0]
                require(
                    parameters_offset + 4 + count * 2 <= len(self.data),
                    "type_list out of range",
                )
                parameters = tuple(
                    self.types[
                        struct.unpack_from(
                            "<H", self.data, parameters_offset + 4 + i * 2
                        )[0]
                    ]
                    for i in range(count)
                )
            result.append((self.types[return_index], parameters))
        return result

    def _field_ids(self) -> list[FieldDef]:
        size, offset = self.table(0x50)
        require(offset + size * 8 <= len(self.data), "field_ids out of range")
        result: list[FieldDef] = []
        for index in range(size):
            class_index, type_index, name_index = struct.unpack_from(
                "<HHI", self.data, offset + index * 8
            )
            result.append(
                FieldDef(
                    self.types[class_index],
                    self.strings[name_index],
                    self.types[type_index],
                )
            )
        return result

    def _method_ids(
        self,
    ) -> list[tuple[str, str, str, tuple[str, ...]]]:
        size, offset = self.table(0x58)
        require(offset + size * 8 <= len(self.data), "method_ids out of range")
        result: list[tuple[str, str, str, tuple[str, ...]]] = []
        for index in range(size):
            class_index, proto_index, name_index = struct.unpack_from(
                "<HHI", self.data, offset + index * 8
            )
            return_type, parameters = self.protos[proto_index]
            result.append(
                (
                    self.types[class_index],
                    self.strings[name_index],
                    return_type,
                    parameters,
                )
            )
        return result

    def _classes(self) -> dict[str, ClassDef]:
        size, offset = self.table(0x60)
        require(offset + size * 32 <= len(self.data), "class_defs out of range")
        result: dict[str, ClassDef] = {}
        for index in range(size):
            values = struct.unpack_from("<IIIIIIII", self.data, offset + index * 32)
            class_index, _, superclass_index = values[:3]
            class_data_offset = values[6]
            descriptor = self.types[class_index]
            superclass = (
                None
                if superclass_index == NO_INDEX
                else self.types[superclass_index]
            )
            instance_fields: list[FieldDef] = []
            methods: list[MethodDef] = []
            if class_data_offset:
                cursor = class_data_offset
                sizes: list[int] = []
                for _ in range(4):
                    value, cursor = read_uleb128(self.data, cursor)
                    sizes.append(value)
                static_count, instance_count, direct_count, virtual_count = sizes

                field_index = 0
                for _ in range(static_count):
                    difference, cursor = read_uleb128(self.data, cursor)
                    _, cursor = read_uleb128(self.data, cursor)
                    field_index += difference
                    require(field_index < len(self.field_ids), "field index out of range")

                field_index = 0
                for _ in range(instance_count):
                    difference, cursor = read_uleb128(self.data, cursor)
                    _, cursor = read_uleb128(self.data, cursor)
                    field_index += difference
                    require(field_index < len(self.field_ids), "field index out of range")
                    instance_fields.append(self.field_ids[field_index])

                method_index = 0
                for _ in range(direct_count):
                    difference, cursor = read_uleb128(self.data, cursor)
                    access_flags, cursor = read_uleb128(self.data, cursor)
                    _, cursor = read_uleb128(self.data, cursor)
                    method_index += difference
                    methods.append(self._method(method_index, access_flags))

                method_index = 0
                for _ in range(virtual_count):
                    difference, cursor = read_uleb128(self.data, cursor)
                    access_flags, cursor = read_uleb128(self.data, cursor)
                    _, cursor = read_uleb128(self.data, cursor)
                    method_index += difference
                    methods.append(self._method(method_index, access_flags))

            result[descriptor] = ClassDef(
                descriptor, superclass, instance_fields, methods
            )
        return result

    def _method(self, index: int, access_flags: int) -> MethodDef:
        require(index < len(self.method_ids), "method index out of range")
        owner, name, return_type, parameters = self.method_ids[index]
        return MethodDef(
            owner, name, return_type, parameters, access_flags
        )


class DexUniverse:
    def __init__(self, dex_files: list[DexFile]) -> None:
        self.dex_files = dex_files
        self.classes: dict[str, ClassDef] = {}
        for dex in dex_files:
            for descriptor, class_def in dex.classes.items():
                require(
                    descriptor not in self.classes,
                    f"duplicate class {descriptor}",
                )
                self.classes[descriptor] = class_def

    def class_def(self, descriptor: str) -> ClassDef:
        require(descriptor in self.classes, f"class missing: {descriptor}")
        return self.classes[descriptor]

    def hierarchy(self, descriptor: str) -> list[ClassDef]:
        result: list[ClassDef] = []
        seen: set[str] = set()
        current: str | None = descriptor
        while current and current in self.classes and current not in seen:
            seen.add(current)
            class_def = self.classes[current]
            result.append(class_def)
            current = class_def.superclass
        return result

    def fields(self, descriptor: str) -> list[FieldDef]:
        return [
            field
            for class_def in self.hierarchy(descriptor)
            for field in class_def.instance_fields
        ]

    def methods(self, descriptor: str) -> list[MethodDef]:
        return [
            method
            for class_def in self.hierarchy(descriptor)
            for method in class_def.methods
            if not method.access_flags & ACC_STATIC
        ]


@dataclass(frozen=True)
class Result:
    source: str
    dex_files: tuple[str, ...]
    preference_fragment: str
    preference_inflate_method: str
    preference_find_method: str
    preference_manager: str
    preference_manager_field: str
    preference_screen_field: str
    preference_children_candidates: tuple[str, ...]
    preference_key_candidates: tuple[str, ...]
    preference_text_fields: tuple[str, ...]
    preference_attach_method: str
    preference_parent_field: str
    switch_checked_setter: str
    list_entries_value_fields: tuple[str, ...]
    list_string_fields: tuple[str, ...]
    list_find_index_method: str
    list_set_value_method: str
    handler_class: str
    handler_context_field: str


def one(items: list, description: str):
    require(
        len(items) == 1,
        f"expected one {description}, found {len(items)}: {items[:8]}",
    )
    return items[0]


def methods_matching(
    methods: list[MethodDef],
    return_type: str,
    parameters: tuple[str, ...],
    name: str | None = None,
) -> list[MethodDef]:
    return [
        method
        for method in methods
        if method.return_type == return_type
        and method.parameters == parameters
        and (name is None or method.name == name)
    ]


def verify(apk: Path) -> Result:
    with zipfile.ZipFile(apk) as archive:
        dex_names = sorted(
            name
            for name in archive.namelist()
            if name.startswith("classes") and name.endswith(".dex")
        )
        require(dex_names, "APK has no classes*.dex")
        universe = DexUniverse(
            [DexFile(archive.read(name), name) for name in dex_names]
        )

    preference = "Landroidx/preference/Preference;"
    preference_group = "Landroidx/preference/PreferenceGroup;"
    preference_screen = "Landroidx/preference/PreferenceScreen;"
    recycler = "Landroidx/recyclerview/widget/RecyclerView;"
    context = "Landroid/content/Context;"
    string = "Ljava/lang/String;"

    fragment_candidates: list[tuple[ClassDef, MethodDef, MethodDef]] = []
    for class_def in universe.classes.values():
        if not class_def.descriptor.startswith("Landroidx/preference/"):
            continue
        inflate = methods_matching(
            class_def.methods, "V", ("I", string)
        )
        find = methods_matching(
            class_def.methods, preference, (string,)
        )
        has_recycler = any(
            field.type == recycler
            for field in universe.fields(class_def.descriptor)
        )
        if len(inflate) == 1 and len(find) == 1 and has_recycler:
            fragment_candidates.append((class_def, inflate[0], find[0]))
    fragment, inflate_method, find_method = one(
        fragment_candidates, "PreferenceFragment structural candidate"
    )

    manager_pairs: list[tuple[FieldDef, ClassDef, FieldDef]] = []
    for field in universe.fields(fragment.descriptor):
        manager = universe.classes.get(field.type)
        if manager is None:
            continue
        screen_fields = [
            candidate
            for candidate in universe.fields(manager.descriptor)
            if candidate.type == preference_screen
        ]
        if len(screen_fields) == 1:
            manager_pairs.append((field, manager, screen_fields[0]))
    manager_field, manager, screen_field = one(
        manager_pairs, "PreferenceManager field graph"
    )
    context_field = one(
        [field for field in universe.fields(manager.descriptor) if field.type == context],
        "PreferenceManager Context field",
    )

    child_fields = tuple(
        field.name
        for field in universe.class_def(preference_group).instance_fields
        if field.type == "Ljava/util/ArrayList;"
    )
    require(
        len(child_fields) == 1,
        "PreferenceGroup must declare exactly one ArrayList child field",
    )

    preference_fields = universe.class_def(preference).instance_fields
    key_fields = tuple(
        field.name for field in preference_fields if field.type == string
    )
    text_fields = tuple(
        field.name
        for field in preference_fields
        if field.type == "Ljava/lang/CharSequence;"
    )
    require(key_fields, "Preference has no String key candidate")
    require(
        len(text_fields) == 2,
        f"Preference CharSequence field count is {len(text_fields)}, expected 2",
    )

    attach_method = one(
        methods_matching(
            universe.methods(preference), "V", (manager.descriptor,)
        ),
        "Preference attach-manager method",
    )
    parent_field = one(
        [field for field in universe.fields(preference) if field.type == preference_group],
        "Preference parent field",
    )

    two_state = universe.class_def("Landroidx/preference/TwoStatePreference;")
    checked_setter = one(
        methods_matching(two_state.methods, "V", ("Z",)),
        "TwoStatePreference checked setter",
    )

    list_class = universe.class_def("Landroidx/preference/ListPreference;")
    list_arrays = tuple(
        field.name
        for field in list_class.instance_fields
        if field.type == "[Ljava/lang/CharSequence;"
    )
    list_strings = tuple(
        field.name
        for field in list_class.instance_fields
        if field.type == string
    )
    require(len(list_arrays) == 2, "ListPreference needs two CharSequence[] fields")
    require(len(list_strings) == 2, "ListPreference needs two String fields")
    find_index = one(
        methods_matching(list_class.methods, "I", (string,)),
        "ListPreference find-index method",
    )
    set_value = one(
        methods_matching(list_class.methods, "V", (string,)),
        "ListPreference set-value method",
    )

    handler_candidates: list[ClassDef] = []
    handler_contracts = (
        ("exists", "Z", (string,)),
        ("openFileDescriptor", "Landroid/os/ParcelFileDescriptor;", (string, string)),
        ("remove", "V", (string,)),
        ("renameTo", "V", (string, string)),
        ("size", "J", (string,)),
    )
    for class_def in universe.classes.values():
        if not class_def.descriptor.startswith("Lcom/qtrun/"):
            continue
        methods = universe.methods(class_def.descriptor)
        if all(
            len(methods_matching(methods, ret, params, name)) == 1
            for name, ret, params in handler_contracts
        ):
            handler_candidates.append(class_def)
    # Subclasses inherit the same contract; select its unique declaring owner.
    handler_owners = {
        one(
            methods_matching(
                universe.methods(candidate.descriptor), "Z", (string,), "exists"
            ),
            "handler exists method",
        ).owner
        for candidate in handler_candidates
    }
    require(handler_owners, "LogFileHandler contract not found")
    handler_owner = one(sorted(handler_owners), "LogFileHandler declaring class")
    handler_context = one(
        [field for field in universe.fields(handler_owner) if field.type == context],
        "LogFileHandler Context field",
    )

    required_methods = (
        ("Lcom/qtrun/sys/TestService;", "setLogFileHandler", "V", ("Ljava/lang/Object;",)),
        ("Lcom/qtrun/sys/TestService;", "archive", "V", (string,)),
        ("Lcom/qtrun/sys/Application;", "setString", "V", (string, string)),
        ("Lcom/qtrun/sys/Application;", "start", "V", ()),
    )
    for owner, name, return_type, parameters in required_methods:
        matches = methods_matching(
            universe.class_def(owner).methods,
            return_type,
            parameters,
            name,
        )
        one(matches, f"{owner}->{name}")

    return Result(
        source=str(apk),
        dex_files=tuple(dex_names),
        preference_fragment=fragment.descriptor,
        preference_inflate_method=inflate_method.signature,
        preference_find_method=find_method.signature,
        preference_manager=manager.descriptor,
        preference_manager_field=manager_field.name,
        preference_screen_field=screen_field.name,
        preference_children_candidates=child_fields,
        preference_key_candidates=key_fields,
        preference_text_fields=text_fields,
        preference_attach_method=attach_method.signature,
        preference_parent_field=parent_field.name,
        switch_checked_setter=checked_setter.signature,
        list_entries_value_fields=list_arrays,
        list_string_fields=list_strings,
        list_find_index_method=find_index.signature,
        list_set_value_method=set_value.signature,
        handler_class=handler_owner,
        handler_context_field=handler_context.name,
    )


def format_result(result: Result) -> str:
    return (
        f"PASS {result.source}\n"
        f"  dex={','.join(result.dex_files)}\n"
        f"  fragment={result.preference_fragment} "
        f"inflate={result.preference_inflate_method} "
        f"find={result.preference_find_method}\n"
        f"  manager={result.preference_manager} "
        f"field={result.preference_manager_field} "
        f"screen={result.preference_screen_field} "
        f"children={','.join(result.preference_children_candidates)}\n"
        f"  Preference key={','.join(result.preference_key_candidates)} "
        f"text={','.join(result.preference_text_fields)} "
        f"attach={result.preference_attach_method} "
        f"parent={result.preference_parent_field}\n"
        f"  switch={result.switch_checked_setter} "
        f"list-arrays={','.join(result.list_entries_value_fields)} "
        f"list-strings={','.join(result.list_string_fields)} "
        f"findIndex={result.list_find_index_method} "
        f"setValue={result.list_set_value_method}\n"
        f"  handler={result.handler_class} "
        f"context={result.handler_context_field}\n"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", nargs="+", type=Path, help="QuickTest APKs")
    parser.add_argument("--json", action="store_true", help="emit JSON")
    arguments = parser.parse_args()

    results: list[Result] = []
    failures: list[str] = []
    for path in arguments.inputs:
        try:
            results.append(verify(path))
        except (
            OSError,
            struct.error,
            zipfile.BadZipFile,
            VerificationError,
        ) as error:
            failures.append(f"FAIL {path}: {error}")

    if arguments.json:
        print(
            json.dumps(
                {
                    "results": [asdict(result) for result in results],
                    "failures": failures,
                },
                indent=2,
            )
        )
    else:
        for result in results:
            print(format_result(result), end="")
        for failure in failures:
            print(failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
