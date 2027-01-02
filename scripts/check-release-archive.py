"""Check unsigned release ZIP contents and, for Play, bundletool's manifest on stdin."""
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
import zipfile


def check(path, version, code, fdroid, package=None):
    if package:
        root = ET.parse(sys.stdin).getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        app = root.find('application')
        if (root.get('package') != package or root.get(android + 'versionCode') != code
                or root.get(android + 'versionName') != version or app is None
                or app.get(android + 'debuggable', 'false') != 'false'
                or not any(service.get(android + 'permission') == 'android.permission.BIND_ACCESSIBILITY_SERVICE'
                           for service in app.findall('service'))):
            raise ValueError('Expected a non-debuggable Full Play bundle with matching package and version')
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError('Duplicate ZIP entry')
        if archive.testzip() is not None:
            raise ValueError('Corrupt release archive')
        if any(n.upper().startswith('META-INF/') and n.upper().endswith(('.SF', '.RSA', '.DSA', '.EC'))
               for n in names):
            raise ValueError('Unexpected JAR signature')
        if package:
            r8 = json.loads(archive.read('BUNDLE-METADATA/com.android.tools/r8.json'))
            if {'buildTimeNs', 'numberOfThreads'}.intersection(r8.get('compilation', {})):
                raise ValueError('Non-reproducible R8 compilation metrics in Play bundle')
        else:
            # apksigner verify also fails on damaged signatures. Reject a signing block independently.
            with open(path, 'rb') as raw:
                raw.seek(max(0, archive.start_dir - 16))
                if raw.read(16) == b'APK Sig Block 42':
                    raise ValueError('Unexpected APK signing block')
        assets = 'base/assets/' if package else 'assets/'
        sbom = json.loads(archive.read(assets + 'plektra-sbom.cdx.json'))
        component = sbom['metadata']['component']
        codes = [p['value'] for p in component['properties'] if p['name'] == 'android:versionCode']
        if sbom['bomFormat'] != 'CycloneDX' or component['version'] != version or codes != [code]:
            raise ValueError('Release SBOM mismatch')
        if (any(n.startswith(assets + 'models/plektra_lm/') or n.lower().endswith(('.onnx', '.onnx.data'))
                for n in names) or any(c.get('bom-ref', '').startswith('plektra:lm:') for c in sbom['components'])):
            raise ValueError('Unexpected bundled language model')
        native = r'[^/]+/lib/' if package else r'lib/'
        libs = [n for n in names if re.fullmatch(native + r'[^/]+/[^/]+\.so', n)]
        if {n.split('/')[-2] for n in libs} != {'arm64-v8a'}:
            raise ValueError('Expected only arm64-v8a native libraries')


def check_config(config, flavor, version, code, fdroid, commit):
    expected = {
        'GIT_COMMIT': commit, 'GIT_DIRTY': 'false',
        'FLAVOR': flavor, 'VERSION_NAME': version, 'VERSION_CODE': int(code),
        'IS_FDROID_BUILD': fdroid,
        'TYPING_TRAINING_UPLOAD_URL': 'https://plektra.pkb.rocks' if flavor.startswith('nightly') else '',
    }
    fields = dict(re.findall(r'public static final (?:String|boolean|int) (\w+) = ("[^"\n]*"|true|false|\d+);', config))
    for key, value in expected.items():
        if key not in fields or json.loads(fields[key]) != value:
            raise ValueError(f'Unexpected generated {key} for {flavor}')


if __name__ == '__main__':
    if sys.argv[1] == '--config-only':
        commit, flavor, version, code, mode = sys.argv[2:]
    else:
        commit, path, version, code, mode, *package = sys.argv[1:]
        check(path, version, code, mode == 'true', *package)
        flavor = Path(path).name.split('-')[1]
        if package:
            flavor = 'playNightly' if package[0].endswith('.nightly') else 'playStable'
    config = Path(__file__).resolve().parents[1] / 'app/build/generated/source/buildConfig' / flavor
    check_config((config / 'release/rocks/pkb/plektra/BuildConfig.java').read_text(),
                 flavor, version, code, mode == 'true', commit)
