#!/usr/bin/env python3
"""Reject 64-bit APK libraries with incompatible ELF or ZIP alignment."""
import argparse
from pathlib import Path
import struct
import sys
import zipfile

PAGE = 16384
ABIS = {'arm64-v8a', 'x86_64'}


def elf_load_alignments(data):
    if len(data) < 64 or data[:5] != b'\x7fELF\x02' or data[5] not in (1, 2):
        raise ValueError('invalid 64-bit ELF header')
    endian = '<' if data[5] == 1 else '>'
    offset = struct.unpack_from(endian + 'Q', data, 32)[0]
    size, count = struct.unpack_from(endian + 'HH', data, 54)
    if size < 56 or count == 0 or offset + size * count > len(data):
        raise ValueError('invalid ELF program headers')
    alignments = []
    for index in range(count):
        entry = offset + size * index
        kind, _, file_offset, address, _, _, _, alignment = struct.unpack_from(endian + 'IIQQQQQQ', data, entry)
        if kind != 1:
            continue
        if alignment < PAGE or alignment & (alignment - 1) or file_offset % PAGE != address % PAGE:
            raise ValueError(f'LOAD segment is not 16 KB-aligned (alignment={alignment})')
        alignments.append(alignment)
    if not alignments:
        raise ValueError('ELF has no LOAD segments')
    return alignments


def check_apk(path):
    checked = []
    with zipfile.ZipFile(path) as archive, Path(path).open('rb') as raw:
        for entry in archive.infolist():
            parts = entry.filename.split('/')
            if len(parts) != 3 or parts[0] != 'lib' or parts[1] not in ABIS or not parts[2].endswith('.so'):
                continue
            try:
                alignments = elf_load_alignments(archive.read(entry))
                if entry.compress_type == zipfile.ZIP_STORED:
                    raw.seek(entry.header_offset)
                    header = raw.read(30)
                    if len(header) != 30 or header[:4] != b'PK\x03\x04':
                        raise ValueError('invalid ZIP local header')
                    name_size, extra_size = struct.unpack_from('<HH', header, 26)
                    if (entry.header_offset + 30 + name_size + extra_size) % PAGE:
                        raise ValueError('uncompressed library is not ZIP-aligned to 16 KB')
                checked.append((entry.filename, alignments))
            except (ValueError, struct.error) as error:
                raise ValueError(f'{entry.filename}: {error}') from error
    return checked


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apks', nargs='+', type=Path)
    args = parser.parse_args()
    for apk in args.apks:
        try:
            checked = check_apk(apk)
        except (ValueError, OSError, zipfile.BadZipFile) as error:
            print(f'{apk.name}: FAIL: {error}', file=sys.stderr)
            return 1
        print(f'{apk.name}: 16 KB ELF/ZIP alignment passed ({len(checked)} native libraries)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
