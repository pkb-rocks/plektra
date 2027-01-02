"""Create only Plektra draft releases, resuming only from local creation receipts."""
import hashlib
import json
import subprocess
import sys
from urllib.parse import quote

REPO = '/repos/pkb-rocks/plektra'
RELEASES = REPO + '/releases'


def api(endpoint, *, pages=False, create=None, upload=None):
    command = ['gh', 'api', '--hostname', 'github.com', '-H', 'X-GitHub-Api-Version: 2026-03-10']
    data = None
    if create is not None:
        if endpoint != RELEASES or create.get('draft') is not True:
            raise ValueError('Only draft creation is allowed')
        data = json.dumps(create).encode()
        command += ['-X', 'POST', '--input', '-', '-H', 'Content-Type: application/json']
    elif upload is not None:
        command += ['-X', 'POST', '--input', str(upload), '-H', 'Content-Type: application/octet-stream']
    elif pages:
        command += ['--paginate', '--slurp']
    if not endpoint.startswith('https://uploads.github.com/'):
        endpoint = 'https://api.github.com' + endpoint
    result = json.loads(subprocess.check_output([*command, endpoint], input=data))
    return [item for page in result for item in page] if pages else result


def check_tag(tag, commit):
    ref = api(f'{REPO}/git/ref/tags/{tag}')
    if ref['ref'] != 'refs/tags/' + tag:
        raise ValueError(f'Unexpected tag reference for {tag}')
    obj = ref['object']
    seen = set()
    while obj['type'] == 'tag':
        sha = obj['sha']
        if sha in seen:
            raise ValueError(f'Cyclic tag {tag}')
        seen.add(sha)
        obj = api(f'{REPO}/git/tags/{sha}')['object']
    if obj['type'] == 'commit' and obj['sha'] == commit:
        return
    raise ValueError(f'{tag} does not point to {commit}')


def digest(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f'Expected a regular asset: {path}')
    with path.open('rb') as stream:
        return 'sha256:' + hashlib.file_digest(stream, 'sha256').hexdigest()


class Draft:
    def __init__(self, channel, tag, commit, notes, paths, checksums):
        self.channel = channel
        markdown = notes.read_bytes()
        self.notes_sha256 = hashlib.sha256(markdown).hexdigest()
        body = markdown.decode('utf-8').strip()
        if not body:
            raise ValueError(f'Empty release notes: {notes}')
        self.tag = tag
        self.commit = commit
        self.payload = dict(tag_name=tag, target_commitish=commit, name=f'Plektra {tag.split("/")[-1]}',
                            body=body, draft=True, prerelease=channel == 'nightly')
        self.folder = paths[0].parent
        self.receipt = self.folder / 'github-draft.json'
        self.hashes = {p.name: digest(p) for p in paths}
        if ''.join(f'{h[7:]}  {name}\n' for name, h in self.hashes.items()).encode() != checksums:
            raise ValueError(f'Changed assets for {tag}')
        self.hashes['SHA256SUMS.txt'] = 'sha256:' + hashlib.sha256(checksums).hexdigest()
        if digest(self.folder / 'SHA256SUMS.txt') != self.hashes['SHA256SUMS.txt']:
            raise ValueError(f'Changed checksum file for {tag}')
        self.plan = hashlib.sha256(json.dumps([REPO, self.payload, self.hashes]).encode()).hexdigest()

    def inspect(self, releases):
        check_tag(self.tag, self.commit)
        matches = [r for r in releases if r['tag_name'] == self.tag]
        if self.receipt.is_symlink():
            raise ValueError(f'Invalid receipt for {self.tag}')
        if not self.receipt.exists():
            if matches:
                raise ValueError(f'Release exists without a local creation receipt: {self.tag}')
            return None
        record = json.loads(self.receipt.read_text())
        if (record['plan'] != self.plan or len(matches) != 1 or matches[0]['id'] != record['id']):
            raise ValueError(f'Changed plan or release for {self.tag}')
        self.validate(matches[0])
        self.assets(record['id'])
        return record['id']

    def validate(self, release):
        # Existing tags take precedence over target_commitish on GitHub.
        if (release['draft'] is not True or release.get('published_at') is not None
                or any(release[k] != v for k, v in self.payload.items() if k != 'target_commitish')):
            raise ValueError(f'Expected unchanged draft for {self.tag}')

    def assets(self, release_id):
        rows = api(f'{RELEASES}/{release_id}/assets?per_page=100', pages=True)
        names = [row['name'] for row in rows]
        if len(set(names)) != len(names):
            raise ValueError('Duplicate release asset')
        for row in rows:
            name = row['name']
            if (name not in self.hashes or row['state'] != 'uploaded'
                    or row.get('digest') != self.hashes[name]
                    or row['size'] != (self.folder / name).stat().st_size):
                raise ValueError(f'Unexpected or incomplete asset for {self.tag}: {name}')
        # List responses can be alphabetical. Recover upload order, breaking
        # ties between assets created in the same second by their GitHub IDs.
        apk_rows = [r for r in rows if r['name'].endswith('.apk')]
        if (any(not r.get('created_at') or type(r.get('id')) is not int for r in apk_rows)
                or len({r['id'] for r in apk_rows}) != len(apk_rows)):
            raise ValueError(f'Cannot verify APK upload order for {self.tag}')
        apks = [r['name'] for r in sorted(apk_rows, key=lambda r: (r['created_at'], r['id']))]
        if apks != [n for n in self.hashes if n.endswith('.apk')][:len(apks)]:
            raise ValueError(f'Full APK must come first for {self.tag}')
        return set(names)

    def refresh(self, release_id):
        check_tag(self.tag, self.commit)
        release = api(f'{RELEASES}/{release_id}')
        self.validate(release)
        url = f'https://uploads.github.com{RELEASES}/{release_id}/assets'
        if release['id'] != release_id or release['upload_url'].split('{')[0] != url:
            raise ValueError(f'Unexpected upload destination for {self.tag}')
        return url

    def execute(self):
        release_id = self.inspect(api(RELEASES + '?per_page=100', pages=True))
        if release_id is None:
            created = api(RELEASES, create=self.payload)
            self.validate(created)
            release_id = created['id']
            with self.receipt.open('x') as out:
                json.dump({'id': release_id, 'plan': self.plan}, out)
        existing = self.assets(release_id)
        for name, expected in self.hashes.items():
            if name in existing:
                continue
            path = self.folder / name
            if digest(path) != expected:
                raise ValueError(f'Local asset changed: {path}')
            url = self.refresh(release_id)
            uploaded = api(url + '?name=' + quote(name), upload=path)
            if (uploaded['name'] != name or uploaded['state'] != 'uploaded'
                    or uploaded.get('digest') != expected):
                raise ValueError(f'Upload verification failed: {name}')
        self.refresh(release_id)
        if self.assets(release_id) != set(self.hashes):
            raise ValueError(f'Incomplete draft for {self.tag}')
        print(f'Verified GitHub draft {self.tag} (release {release_id})', file=sys.stderr)


def prepare_drafts(drafts, execute=None):
    if [d.channel for d in drafts] != ['stable', 'nightly'] or drafts[0].commit != drafts[1].commit:
        raise ValueError('Expected Stable and Nightly from one commit')
    plans = {
        d.channel: {
            'repository': REPO, 'release': d.payload, 'markdown_sha256': d.notes_sha256,
            'assets': [{'name': name, 'digest': value} for name, value in d.hashes.items()],
        } for d in drafts
    }
    approval = hashlib.sha256(json.dumps(plans, sort_keys=True).encode()).hexdigest()
    print(json.dumps({'plans': plans, 'approval': approval}, ensure_ascii=False, indent=2), flush=True)
    if execute is None:
        return
    if execute != approval:
        raise ValueError('Release plan changed. Preview both GitHub drafts again before execution.')
    releases = api(RELEASES + '?per_page=100', pages=True)
    for draft in drafts:
        draft.inspect(releases)
    for draft in drafts:
        for name, expected in draft.hashes.items():
            if digest(draft.folder / name) != expected:
                raise ValueError(f'Local asset changed: {name}')
    for draft in drafts:
        draft.execute()
