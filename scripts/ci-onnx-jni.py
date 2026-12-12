#!/usr/bin/env python3
"""Verify that the APK still defines the constructors ONNX Runtime calls via JNI."""
import argparse
from pathlib import Path
import subprocess


# ORT 1.23.0 calls these by name when returning a tensor or reporting an error.
# Looking for class names alone would miss a stripped package-private constructor.
REQUIRED = {
    'ai.onnxruntime.TensorInfo <init>(long[],java.lang.String[],int)',
    'ai.onnxruntime.OnnxTensor <init>(long,long,ai.onnxruntime.TensorInfo)',
    'ai.onnxruntime.OrtException <init>(int,java.lang.String)',
}


def check_constructors(lines):
    missing = REQUIRED.copy()
    for line in lines:
        if 'ai.onnxruntime.' in line and '<init>' in line:
            fields = line.split(maxsplit=5)
            if len(fields) == 6 and fields[:2] == ['M', 'd']:
                missing.discard(fields[5].strip())
    if missing:
        raise ValueError('Missing ONNX JNI constructors in DEX: ' + ', '.join(sorted(missing)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apkanalyzer', default='apkanalyzer')
    parser.add_argument('apks', nargs='+', type=Path)
    args = parser.parse_args()
    for apk in args.apks:
        try:
            output = subprocess.check_output(
                [args.apkanalyzer, 'dex', 'packages', '--defined-only', apk], text=True)
            check_constructors(output.splitlines())
        except (ValueError, OSError, subprocess.CalledProcessError) as error:
            parser.error(f'{apk}: {error}')
        print(f'{apk.name}: ONNX JNI constructors verified')


if __name__ == '__main__':
    main()
