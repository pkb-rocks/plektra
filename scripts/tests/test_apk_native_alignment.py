import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('apk_alignment', Path(__file__).parents[1] / 'check-apk-native-alignment.py')
alignment = importlib.util.module_from_spec(spec)
spec.loader.exec_module(alignment)


def elf(page):
    data = bytearray(120)
    data[:6] = b'\x7fELF\x02\x01'
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<HH', data, 54, 56, 1)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 0, 0, 0, len(data), len(data), page)
    return bytes(data)


class NativeAlignmentTest(unittest.TestCase):
    def test_accepts_16k_and_larger_load_alignment(self):
        self.assertEqual([16384], alignment.elf_load_alignments(elf(16384)))
        self.assertEqual([65536], alignment.elf_load_alignments(elf(65536)))

    def test_rejects_4k_and_malformed_elf(self):
        for data in (elf(4096), b'not ELF', elf(16384)[:80]):
            with self.subTest(data=data[:6]), self.assertRaises(ValueError):
                alignment.elf_load_alignments(data)

    def test_checks_native_files_in_apk_and_rejects_zip_misalignment(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / 'test.apk'
            for compression, page, passes in ((zipfile.ZIP_DEFLATED, 16384, True),
                                               (zipfile.ZIP_DEFLATED, 4096, False),
                                               (zipfile.ZIP_STORED, 16384, False)):
                with zipfile.ZipFile(apk, 'w', compression) as archive:
                    archive.writestr('lib/arm64-v8a/libtest.so', elf(page))
                if passes:
                    self.assertEqual(1, len(alignment.check_apk(apk)))
                else:
                    with self.assertRaises(ValueError):
                        alignment.check_apk(apk)
