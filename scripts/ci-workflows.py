#!/usr/bin/env python3
"""Enforce GitHub Actions workflow hardening invariants."""
import argparse
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS_DIR = ROOT / '.github/workflows'
HEX40_RE = re.compile(r'^[0-9a-f]{40}$')
HEX64_RE = re.compile(r'^[0-9a-f]{64}$')
BLOCK_SCALAR_RE = re.compile(r'^([|>])(?:([+-])(\d*)|(\d+)([+-]?))?$')
EXPR_OPEN_RE = re.compile(r'\$\{\{')
READ_ONLY_LEVELS = frozenset({'read', 'none'})
VALID_LEVELS = frozenset({'read', 'write', 'none'})
UNSUPPORTED_PREFIXES = ('{', '[', '&', '*', '!', '?', ':')
ON_FLOW_KEYS = frozenset({
    'branches',
    'branches-ignore',
    'tags',
    'tags-ignore',
    'paths',
    'paths-ignore',
    'types',
})


def _has_forbidden_dq_escape(segment: str) -> bool:
    """Return True if double-quoted YAML segment has hex/unicode/named or EOL escapes."""
    i = 0
    while i < len(segment):
        if segment[i] == '\\':
            if i + 1 < len(segment):
                if segment[i + 1] in ('x', 'u', 'U', 'N'):
                    return True
                i += 2
                continue
        i += 1
    trimmed = segment.rstrip('\r\n')
    trailing = len(trimmed) - len(trimmed.rstrip('\\'))
    return trailing % 2 == 1


def _has_escaped_dq_key(text: str) -> bool:
    """Return True when a mapping line uses backslashes inside a double-quoted key."""
    s = text.lstrip()
    if not s.startswith('"'):
        return False
    i = 1
    escaped = False
    saw_bs = False
    while i < len(s):
        ch = s[i]
        if escaped:
            escaped = False
        elif ch == '\\':
            escaped = True
            saw_bs = True
        elif ch == '"':
            rest = s[i + 1:].lstrip()
            return saw_bs and rest.startswith(':') and (len(rest) == 1 or rest[1].isspace())
        i += 1
    return False


def _allows_flow_value(stack: list[tuple[int, str]], depth: int, is_list_item: bool, key: str, val: str) -> bool:
    """Allow only single-line flow values explicitly supported by this guard."""
    raw = val.strip()
    in_top = depth == 0 and not is_list_item
    in_job = depth == 2 and bool(stack) and stack[0][1] == 'jobs' and not is_list_item
    if key == 'permissions' and (in_top or in_job) and raw.startswith('{') and raw.endswith('}'):
        inner = raw[1:-1]
        return not any(ch in inner for ch in ('{', '[', '&', '*', '!'))
    if not (raw.startswith('[') and raw.endswith(']')):
        return False
    inner = raw[1:-1]
    if any(ch in inner for ch in ('{', '[', '&', '*', '!')):
        return False
    if key == 'needs' and in_job:
        return True
    root_key = stack[0][1] if stack else None
    return root_key == 'on' and key in ON_FLOW_KEYS


def strip_yaml_comment(line: str) -> str:
    """Return a YAML line without any trailing comment outside quotes."""
    in_single = False
    in_double = False
    escaped = False
    i = 0
    while i < len(line):
        ch = line[i]
        if in_single:
            if ch == "'":
                if i + 1 < len(line) and line[i + 1] == "'":
                    i += 2
                    continue
                in_single = False
        elif in_double:
            if escaped:
                escaped = False
            elif ch == '\\':
                escaped = True
            elif ch == '"':
                in_double = False
        else:
            if ch == "'":
                in_single = True
            elif ch == '"':
                in_double = True
            elif ch == '#' and (i == 0 or line[i - 1].isspace()):
                return line[:i]
        i += 1
    return line


def strip_quotes(text: str) -> str:
    """Remove matching single or double YAML quotes around a scalar."""
    value = text.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        inner = value[1:-1]
        if value[0] == "'":
            return inner.replace("''", "'")
        return inner
    return value


def parse_yaml_kv(text: str) -> tuple[str, str] | None:
    """Split an unquoted mapping key: value line, returning None for non-mappings."""
    in_single = False
    in_double = False
    escaped = False
    i = 0
    while i < len(text):
        ch = text[i]
        if in_single:
            if ch == "'":
                if i + 1 < len(text) and text[i + 1] == "'":
                    i += 2
                    continue
                in_single = False
        elif in_double:
            if escaped:
                escaped = False
            elif ch == '\\':
                escaped = True
            elif ch == '"':
                in_double = False
        else:
            if ch == "'":
                in_single = True
            elif ch == '"':
                in_double = True
            elif ch == ':' and (i + 1 == len(text) or text[i + 1].isspace()):
                key = strip_quotes(text[:i])
                val = text[i + 1:].strip()
                return (key, val) if key else None
        i += 1
    return None


def _allowed_levels(scope: str) -> frozenset[str]:
    return READ_ONLY_LEVELS if scope == 'top' else VALID_LEVELS


def _validate_perm_entries(
    scope: str,
    entries: list[tuple[int, str, str]],
    source: str,
    header_line: int,
) -> list[str]:
    if not entries:
        return [f'{source}:{header_line}: permissions block must not be empty']
    errors = []
    allowed = _allowed_levels(scope)
    label = 'top-level' if scope == 'top' else 'job-level'
    for lineno, perm_key, level in entries:
        if level not in allowed:
            errors.append(
                f'{source}:{lineno}: {label} permission {perm_key!r} has disallowed level '
                f'{level!r} (expected one of {sorted(allowed)})'
            )
    return errors


def _validate_inline_permissions(
    scope: str,
    value: str,
    source: str,
    lineno: int,
) -> list[str]:
    raw = value.strip()
    if raw.startswith('{') and raw.endswith('}'):
        inner = raw[1:-1].strip()
        if not inner:
            return []
        entries: list[tuple[int, str, str]] = []
        for part in inner.split(','):
            kv = parse_yaml_kv(part.strip())
            if not kv or not kv[1]:
                return [f'{source}:{lineno}: malformed flow permissions entry {part.strip()!r}']
            entries.append((lineno, kv[0], strip_quotes(kv[1])))
        return _validate_perm_entries(scope, entries, source, lineno)
    scalar = strip_quotes(raw)
    if scalar == 'read-all':
        return []
    label = 'top-level' if scope == 'top' else 'job-level'
    return [
        f'{source}:{lineno}: {label} permissions {scalar!r} is disallowed; '
        'declare read-only top-level permissions and explicit job scopes'
    ]


def _validate_uses(value: str, source: str, lineno: int) -> list[str]:
    ref = strip_quotes(value)
    if not ref:
        return [f'{source}:{lineno}: empty uses reference']
    if ref.startswith('./') or ref.startswith('.\\'):
        if len(ref) <= 2:
            return [f'{source}:{lineno}: incomplete local action reference {ref!r}']
        return []
    if ref.startswith('docker://'):
        if '@sha256:' not in ref or not HEX64_RE.match(ref.split('@sha256:', 1)[1]):
            return [f'{source}:{lineno}: docker uses reference {ref!r} must pin a sha256 digest']
        return []
    if '@' not in ref:
        return [f'{source}:{lineno}: action reference {ref!r} must pin a 40-char commit SHA']
    action, rev = ref.rsplit('@', 1)
    if not action or any(ch.isspace() for ch in action) or not HEX40_RE.match(rev):
        return [
            f'{source}:{lineno}: action reference {ref!r} must pin a lowercase 40-char commit SHA '
            '(not a mutable tag or short SHA)'
        ]
    return []


def _logical_parent(stack: list[tuple[int, str]]) -> tuple[str | None, int]:
    if stack and stack[-1][1] == '-':
        parent = stack[-2][1] if len(stack) >= 2 else None
        return parent, len(stack) - 1
    return (stack[-1][1] if stack else None), len(stack)


def _unclosed_quote(value: str) -> str | None:
    """Return opening quote char if value begins a multiline single/double quoted scalar."""
    s = value.strip()
    if not s or s[0] not in ('"', "'"):
        return None
    quote = s[0]
    i = 1
    escaped = False
    while i < len(s):
        ch = s[i]
        if quote == "'":
            if ch == "'":
                if i + 1 < len(s) and s[i + 1] == "'":
                    i += 2
                    continue
                return None
        else:
            if escaped:
                escaped = False
            elif ch == '\\':
                escaped = True
            elif ch == '"':
                return None
        i += 1
    return quote


def _closes_quote(line: str, quote: str) -> bool:
    """Return True if line closes an active multiline single/double quoted scalar."""
    i = 0
    escaped = False
    while i < len(line):
        ch = line[i]
        if quote == "'":
            if ch == "'":
                if i + 1 < len(line) and line[i + 1] == "'":
                    i += 2
                    continue
                return True
        else:
            if escaped:
                escaped = False
            elif ch == '\\':
                escaped = True
            elif ch == '"':
                return True
        i += 1
    return False


def _has_anchor_or_alias(value: str) -> bool:
    return value.lstrip().startswith(('&', '*'))


def validate_workflow_text(text: str, *, source: str = '<workflow>') -> None:
    """Validate a single GitHub Actions workflow YAML document."""
    errors: list[str] = []
    stack: list[tuple[int, str]] = []
    block_mode: dict | None = None
    quoted_run_char: str | None = None
    plain_run_bounds: tuple[int, int] | None = None
    perm_mode: dict | None = None
    top_perm_seen = False

    def flush_perm() -> None:
        nonlocal perm_mode
        if perm_mode is not None:
            errors.extend(
                _validate_perm_entries(
                    perm_mode['scope'],
                    perm_mode['entries'],
                    source,
                    perm_mode['start_line'],
                )
            )
            perm_mode = None

    for lineno, raw_line in enumerate(text.splitlines(), 1):
        stripped_any = raw_line.lstrip(' ')
        raw_indent = len(raw_line) - len(stripped_any)

        if quoted_run_char is not None:
            if EXPR_OPEN_RE.search(raw_line) or (
                quoted_run_char == '"' and _has_forbidden_dq_escape(raw_line)
            ):
                errors.append(
                    f'{source}:{lineno}: template expression or YAML escape inside run: '
                    'is disallowed; pass inputs or contexts via env:'
                )
            if _closes_quote(raw_line, quoted_run_char):
                quoted_run_char = None
            continue

        if block_mode is not None:
            if stripped_any == '':
                continue
            if block_mode['content_indent'] is None:
                if raw_indent >= block_mode['min_indent']:
                    block_mode['content_indent'] = (
                        block_mode['explicit_indent']
                        if block_mode['explicit_indent'] is not None
                        else raw_indent
                    )
                else:
                    block_mode = None
            elif raw_indent < block_mode['content_indent']:
                block_mode = None

            if block_mode is not None:
                if block_mode['kind'] == 'run' and EXPR_OPEN_RE.search(raw_line):
                    errors.append(
                        f'{source}:{lineno}: template expression ${{{{ ... }}}} inside run: '
                        'is disallowed; pass inputs or contexts via env:'
                    )
                continue

        if plain_run_bounds is not None:
            if stripped_any == '':
                continue
            clean_plain = strip_yaml_comment(raw_line)
            plain_trimmed = clean_plain.strip()
            if plain_trimmed == '':
                continue
            plain_raw_indent, plain_key_indent = plain_run_bounds
            still_plain = raw_indent > plain_key_indent or (
                raw_indent > plain_raw_indent and parse_yaml_kv(plain_trimmed) is None
            )
            if still_plain:
                if EXPR_OPEN_RE.search(raw_line):
                    errors.append(
                        f'{source}:{lineno}: template expression ${{{{ ... }}}} inside run: '
                        'is disallowed; pass inputs or contexts via env:'
                    )
                continue
            plain_run_bounds = None

        clean = strip_yaml_comment(raw_line).rstrip()
        content = clean.strip()
        if not content or content in ('---', '...'):
            continue

        if '\t' in raw_line[:raw_indent]:
            errors.append(f'{source}:{lineno}: tabs are invalid in YAML indentation')
            continue

        if perm_mode is not None:
            if raw_indent > perm_mode['indent']:
                kv = parse_yaml_kv(clean.lstrip(' '))
                if not kv or not kv[1] or kv[1].lstrip().startswith(UNSUPPORTED_PREFIXES):
                    errors.append(f'{source}:{lineno}: malformed permissions entry {content!r}')
                else:
                    perm_mode['entries'].append((lineno, kv[0], strip_quotes(kv[1])))
                continue
            flush_perm()

        trimmed = clean.lstrip(' ')
        is_list_item = trimmed == '-' or trimmed.startswith('- ')
        if is_list_item:
            while stack and stack[-1][0] > raw_indent:
                stack.pop()
            if trimmed == '-':
                stack.append((raw_indent, '-'))
                continue
            rest = trimmed[2:]
            extra = len(rest) - len(rest.lstrip(' '))
            key_indent = raw_indent + 2 + extra
            body = rest.lstrip(' ')
        else:
            key_indent = raw_indent
            while stack and stack[-1][0] >= key_indent:
                stack.pop()
            body = trimmed

        if body.lstrip().startswith(UNSUPPORTED_PREFIXES):
            errors.append(
                f'{source}:{lineno}: unsupported YAML flow, anchor, alias, explicit-key, or tag syntax '
                'rejected fail-closed'
            )
            continue

        if _has_escaped_dq_key(body):
            errors.append(
                f'{source}:{lineno}: escaped double-quoted YAML mapping keys are unsupported'
            )
            continue

        parent, depth = _logical_parent(stack)
        kv = parse_yaml_kv(body)
        if not kv:
            continue
        key, val = kv

        in_top = depth == 0 and not is_list_item
        in_job = depth == 2 and stack[0][1] == 'jobs' and not is_list_item

        if val and val.lstrip().startswith(UNSUPPORTED_PREFIXES):
            if not _allows_flow_value(stack, depth, is_list_item, key, val):
                errors.append(
                    f'{source}:{lineno}: unsupported YAML flow, anchor, alias, explicit-key, or tag syntax '
                    f'on {key!r} rejected fail-closed'
                )
                continue

        stack.append((key_indent, key))

        if val:
            scalar_match = BLOCK_SCALAR_RE.match(val)
            if scalar_match:
                if (key == 'permissions' and (in_top or in_job)) or (
                    key == 'uses' and (parent == 'steps' or in_job)
                ):
                    if key == 'permissions' and in_top:
                        top_perm_seen = True
                    errors.append(
                        f'{source}:{lineno}: {key!r} must not use a YAML block scalar'
                    )
                    kind = 'other'
                else:
                    kind = 'run' if key == 'run' and parent == 'steps' else 'other'
                digit = scalar_match.group(3) or scalar_match.group(4) or ''
                explicit_indent = (key_indent + int(digit)) if digit else None
                block_mode = {
                    'kind': kind,
                    'min_indent': key_indent + 1,
                    'explicit_indent': explicit_indent,
                    'content_indent': None,
                }
                continue

        if key == 'permissions' and (in_top or in_job):
            scope = 'top' if in_top else 'job'
            if in_top:
                top_perm_seen = True
            if not val:
                perm_mode = {
                    'scope': scope,
                    'indent': key_indent,
                    'entries': [],
                    'start_line': lineno,
                }
            else:
                errors.extend(_validate_inline_permissions(scope, val, source, lineno))
        elif key == 'uses' and (parent == 'steps' or in_job):
            errors.extend(_validate_uses(val, source, lineno))
        elif key == 'run' and parent == 'steps':
            if val:
                is_dq = val.lstrip().startswith('"')
                if EXPR_OPEN_RE.search(val) or (is_dq and _has_forbidden_dq_escape(val)):
                    errors.append(
                        f'{source}:{lineno}: template expression or YAML escape inside run: '
                        'is disallowed; pass inputs or contexts via env:'
                    )
                unclosed = _unclosed_quote(val)
                if unclosed is not None:
                    quoted_run_char = unclosed
                elif not val.lstrip().startswith(('"', "'")):
                    plain_run_bounds = (raw_indent, key_indent)
            else:
                plain_run_bounds = (raw_indent, key_indent)

    flush_perm()
    if quoted_run_char is not None:
        errors.append(f'{source}: unterminated quoted run: scalar')
    if not top_perm_seen:
        errors.append(f'{source}: missing top-level read-only permissions: declaration')
    if errors:
        raise ValueError('\n'.join(errors))


def validate_workflows(directory: Path = WORKFLOWS_DIR) -> list[Path]:
    """Validate all YAML workflows in directory and return checked paths."""
    paths = sorted([*directory.glob('*.yml'), *directory.glob('*.yaml')])
    if not paths:
        raise ValueError(f'No workflow files found in {directory}')
    errors: list[str] = []
    for path in paths:
        try:
            validate_workflow_text(path.read_text(), source=str(path))
        except ValueError as err:
            errors.append(str(err))
    if errors:
        raise ValueError('\n'.join(errors))
    return paths


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest='command', required=True)
    check_parser = subparsers.add_parser('check', help='Verify workflow security invariants')
    check_parser.add_argument('--workflows-dir', type=Path, default=WORKFLOWS_DIR)
    args = parser.parse_args()
    if args.command == 'check':
        checked = validate_workflows(args.workflows_dir)
        print(
            f'Checked {len(checked)} workflow(s): least-privilege permissions, '
            'pinned action SHAs, and safe shell env boundaries verified.'
        )
        return 0
    return 1


if __name__ == '__main__':
    try:
        sys.exit(main())
    except ValueError as error:
        sys.exit(str(error))
