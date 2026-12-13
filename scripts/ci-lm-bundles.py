#!/usr/bin/env python3
"""Resolve, cache, download and SHA-256 verify the public LM bundles."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CATALOG = ROOT / 'app/src/main/assets/common/model_catalog.json'
SHA256_RE = re.compile(r'^[0-9a-f]{64}$')
CHUNK_SIZE = 1024 * 1024


def load_catalog(path: Path = DEFAULT_CATALOG):
    data = json.loads(path.read_text(encoding='utf-8'))
    tag = str(data.get('releaseTag', '')).strip()
    if not re.fullmatch(r'[A-Za-z0-9._-]+', tag):
        raise ValueError(f'Invalid releaseTag in {path}: {tag!r}')
    items = data.get('items')
    if not isinstance(items, list) or not items:
        raise ValueError(f'No model items in {path}')
    validated = []
    seen = set()
    for item in items:
        filename = item.get('filename', '')
        if not filename or Path(filename).name != filename or filename in ('.', '..'):
            raise ValueError(f'Invalid bundle filename: {filename!r}')
        if filename in seen:
            raise ValueError(f'Duplicate bundle filename: {filename}')
        seen.add(filename)
        url = item.get('url', '')
        if not isinstance(url, str) or not url.startswith('https://'):
            raise ValueError(f'Bundle URL must use https://: {url!r}')
        size = item.get('bytes')
        if not isinstance(size, int) or size <= 0:
            raise ValueError(f'Invalid bundle byte size for {filename}: {size!r}')
        digest = str(item.get('sha256', '')).lower()
        if not SHA256_RE.fullmatch(digest):
            raise ValueError(f'Invalid bundle sha256 for {filename}: {digest!r}')
        validated.append({
            'id': str(item.get('id', filename)),
            'filename': filename,
            'url': url,
            'bytes': size,
            'sha256': digest,
        })
    return tag, validated


def default_cache_dir(tag: str, env=None) -> Path:
    env = os.environ if env is None else env
    xdg = env.get('XDG_CACHE_HOME', '').strip()
    base = Path(xdg) if xdg else Path.home() / '.cache'
    return base / 'plektra' / 'lm-bundles' / tag


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as stream:
        while True:
            chunk = stream.read(CHUNK_SIZE)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def verify_bundle(directory: Path, item: dict, require_sidecar: bool = True) -> bool:
    zip_path = directory / item['filename']
    sidecar_path = directory / f"{item['filename']}.sha256"
    if zip_path.is_symlink() or sidecar_path.is_symlink():
        raise ValueError(f'Unexpected symlink in bundle directory: {zip_path.name}')
    if not zip_path.is_file():
        return False
    if zip_path.stat().st_size != item['bytes']:
        return False
    if file_sha256(zip_path) != item['sha256']:
        return False
    if require_sidecar:
        if not sidecar_path.is_file():
            return False
        fields = sidecar_path.read_text(encoding='utf-8').split()
        if not fields or fields[0].lower() != item['sha256']:
            return False
    return True


def write_sidecar(directory: Path, item: dict) -> None:
    sidecar_path = directory / f"{item['filename']}.sha256"
    if sidecar_path.is_symlink():
        raise ValueError(f'Unexpected symlink: {sidecar_path}')
    content = f"{item['sha256']}  {item['filename']}\n".encode('utf-8')
    fd, tmp_name = tempfile.mkstemp(dir=directory, prefix=f".{item['filename']}.sha256.")
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(content)
        os.replace(tmp_name, sidecar_path)
    except BaseException:
        if os.path.exists(tmp_name):
            os.unlink(tmp_name)
        raise


def download_bundle(directory: Path, item: dict, opener=urllib.request.urlopen) -> None:
    zip_path = directory / item['filename']
    if zip_path.is_symlink():
        raise ValueError(f'Unexpected symlink: {zip_path}')
    fd, tmp_name = tempfile.mkstemp(dir=directory, prefix=f".{item['filename']}.")
    h = hashlib.sha256()
    total = 0
    try:
        req = urllib.request.Request(item['url'], headers={'User-Agent': 'plektra-ci-lm-bundles'})
        with opener(req, timeout=120) as response, os.fdopen(fd, 'wb') as out:
            fd = -1
            while True:
                chunk = response.read(CHUNK_SIZE)
                if not chunk:
                    break
                total += len(chunk)
                if total > item['bytes']:
                    raise ValueError(
                        f"Downloaded size for {item['filename']} exceeds catalog bytes ({total} > {item['bytes']})")
                h.update(chunk)
                out.write(chunk)
        if total != item['bytes']:
            raise ValueError(
                f"Size mismatch for {item['filename']}: expected {item['bytes']}, got {total}")
        actual = h.hexdigest()
        if actual != item['sha256']:
            raise ValueError(
                f"SHA-256 mismatch for {item['filename']}: expected {item['sha256']}, got {actual}")
        os.replace(tmp_name, zip_path)
    except BaseException:
        if fd >= 0:
            os.close(fd)
        if os.path.exists(tmp_name):
            os.unlink(tmp_name)
        raise
    write_sidecar(directory, item)


def ensure_bundles(catalog_path: Path = DEFAULT_CATALOG, cache_dir: Path | None = None,
                   verify_only: bool = False, env=None, opener=urllib.request.urlopen) -> Path:
    env = os.environ if env is None else env
    tag, items = load_catalog(catalog_path)
    env_dir = env.get('PLEKTRA_LM_BUNDLES_DIR', '').strip()
    if env_dir:
        target = Path(env_dir).expanduser().resolve()
        if not target.is_dir():
            raise ValueError(f'PLEKTRA_LM_BUNDLES_DIR does not exist: {target}')
        for item in items:
            if not verify_bundle(target, item, require_sidecar=True):
                raise ValueError(
                    f"Missing or invalid {tag} model bundle in PLEKTRA_LM_BUNDLES_DIR ({target}): "
                    f"{item['filename']} (and .sha256 sidecar must match {catalog_path.name})")
        return target

    target = (cache_dir if cache_dir is not None else default_cache_dir(tag, env)).expanduser().resolve()
    if not verify_only:
        target.mkdir(parents=True, exist_ok=True)
    elif not target.is_dir():
        raise ValueError(f'LM bundle cache directory does not exist: {target}')

    for item in items:
        if verify_bundle(target, item, require_sidecar=True):
            continue
        if verify_bundle(target, item, require_sidecar=False):
            if verify_only:
                raise ValueError(f"Missing or mismatched .sha256 sidecar for {item['filename']} in {target}")
            write_sidecar(target, item)
            continue
        if verify_only:
            raise ValueError(f"Missing or invalid cached {tag} model bundle: {target / item['filename']}")
        print(f"Downloading {item['filename']} ({item['bytes']} bytes)...", file=sys.stderr, flush=True)
        download_bundle(target, item, opener=opener)
    return target


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--catalog', type=Path, default=DEFAULT_CATALOG)
    parser.add_argument('--cache-dir', type=Path)
    parser.add_argument('--verify-only', action='store_true')
    parser.add_argument('--catalog-hash', action='store_true',
                        help='Print the SHA-256 of the model catalog JSON and exit.')
    args = parser.parse_args(argv)
    if args.catalog_hash:
        print(file_sha256(args.catalog))
        return 0
    resolved = ensure_bundles(args.catalog, cache_dir=args.cache_dir, verify_only=args.verify_only)
    print(resolved)
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError, urllib.error.URLError) as error:
        sys.exit(f'LM bundle verification failed: {error}')
