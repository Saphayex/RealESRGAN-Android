#!/usr/bin/env python3
"""Validate the application ZIP payload, model hashes and 16 KiB ELF segments."""
import argparse
import hashlib
import re
import struct
import sys
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile

MACHINE = {"arm64-v8a": 183, "x86_64": 62}
REQUIRED_MODELS = {
    "realesrgan-x4plus.param", "realesrgan-x4plus.bin",
    "realesr-animevideov3-x2.param", "realesr-animevideov3-x4.param",
    "realesr-animevideov3-x4.bin",
}

def require(condition, message):
    if not condition:
        raise ValueError(message)

def check_elf(payload, abi):
    require(payload[:6] == b"\x7fELF\x02\x01", "native library must be ELF64 LE")
    kind, machine = struct.unpack_from("<HH", payload, 16)
    require(kind == 3 and machine == MACHINE[abi], f"incorrect native ABI: {machine}")
    off = struct.unpack_from("<Q", payload, 32)[0]
    size, count = struct.unpack_from("<HH", payload, 54)
    require(size >= 56 and off + size * count <= len(payload), "malformed ELF program table")
    alignments = []
    for i in range(count):
        p_type, _, offset, vaddr, _, filesz, memsz, align = struct.unpack_from("<II6Q", payload, off + i * size)
        if p_type == 1:
            require(align >= 16_384 and (vaddr - offset) % 16_384 == 0,
                    f"PT_LOAD must be 16 KiB aligned; got {align}, offset={offset}, vaddr={vaddr}")
            require(offset + filesz <= len(payload) and filesz <= memsz, "malformed ELF LOAD")
            alignments.append(align)
    require(len(alignments) >= 2, "ELF does not have the expected LOAD segments")
    return alignments

def aligned_zip_entry(fp, info, expected, alignment):
    require(info.compress_type == ZIP_STORED, f"{info.filename} is compressed")
    fp.seek(info.header_offset)
    header = fp.read(30)
    require(header[:4] == b"PK\x03\x04", f"{info.filename}: invalid local ZIP header")
    name_len, extra_len = struct.unpack_from("<HH", header, 26)
    offset = info.header_offset + 30 + name_len + extra_len
    require(offset % alignment == 0, f"{info.filename}: misaligned offset {offset}")
    require(info.file_size == expected, f"{info.filename}: size mismatch")
    return offset

def main():
    args = argparse.ArgumentParser()
    args.add_argument("apk", type=Path)
    args.add_argument("abi", choices=MACHINE)
    ns = args.parse_args()
    lib = f"lib/{ns.abi}/librealesrgan_jni.so"
    model_prefix = "assets/models/"
    manifest = "assets/notices/REAL-ESRGAN-MODELS.sha256"
    with ZipFile(ns.apk) as z, ns.apk.open("rb") as fp:
        names = z.namelist()
        require(len(set(names)) == len(names), "duplicate ZIP entry")
        require(set(n for n in names if n.startswith("lib/")) == {lib}, "unexpected or missing JNI library")
        require("classes.dex" in names and "resources.arsc" in names, "missing DEX or resources")
        payload = z.read(lib)
        start = aligned_zip_entry(fp, z.getinfo(lib), len(payload), 16_384)
        print(f"{ns.abi} lib ZIP offset: {start}; ELF LOAD p_align: {check_elf(payload, ns.abi)}")
        digests = {}
        for line in z.read(manifest).decode("ascii").splitlines():
            if not line or line.startswith("#"):
                continue
            match = re.fullmatch(r"([a-fA-F0-9]{64})  ([A-Za-z0-9_.-]+\.(?:bin|param))", line)
            require(match is not None, f"invalid checksum line: {line!r}")
            hexdigest, name = match.groups()
            require(name not in digests, f"duplicate checksum for {name}")
            digests[name] = hexdigest.lower()
        require(REQUIRED_MODELS <= set(digests), "required model missing from checksum manifest")
        actual_names = {n[len(model_prefix):] for n in names if n.startswith(model_prefix) and n.endswith((".bin", ".param"))}
        require(actual_names == set(digests), "bundled models do not match checksum manifest")
        for name, expected in sorted(digests.items()):
            member = model_prefix + name
            model = z.read(member)
            actual = hashlib.sha256(model).hexdigest()
            require(expected == actual, f"SHA256 mismatch for {member}")
            aligned_zip_entry(fp, z.getinfo(member), len(model), 4)
            print(f"{actual}  {member}")
        require(z.testzip() is None, "CRC verification failed")

if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, OSError, struct.error) as error:
        print(f"APK payload check failed: {error}", file=sys.stderr)
        sys.exit(1)
