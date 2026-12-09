#!/usr/bin/env python3
"""
Low-Value Test Auditor for Plektra.

Analyzes all unit and instrumented test files in app/src/{test,testDebug,androidTest}
using static code signals, JUnit XML execution timings, git churn history, and CI
multiplication analysis to rank tests by signal-to-cost ratio.

Usage:
    python3 scripts/audit_low_value_tests.py
    python3 scripts/audit_low_value_tests.py --markdown report.md --json report.json
    python3 scripts/audit_low_value_tests.py --tier 1,2 --show-methods
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field, asdict
from pathlib import Path
from typing import Dict, List, Optional, Tuple


REPO_ROOT = Path(__file__).resolve().parent.parent

TEST_ROOTS = [
    REPO_ROOT / "app/src/test",
    REPO_ROOT / "app/src/testDebug",
    REPO_ROOT / "app/src/androidTest",
]

# Patterns for static signal detection
RE_TEST_ANNOTATION = re.compile(r"@Test\b")
RE_ROBOLECTRIC = re.compile(r"RobolectricTestRunner")
RE_NATIVE_GRAPHICS = re.compile(r"GraphicsMode\.Mode\.NATIVE")
RE_PIXEL_BITMAP = re.compile(
    r"\b(Bitmap\.createBitmap|getPixel|getPixels|PathMeasure|android\.graphics\.Region|Canvas\s*\()"
)
RE_VIEW_LAYOUT_MEASURE = re.compile(r"\.(measure|layout)\s*\(")
RE_REFLECTION = re.compile(
    r"\b(getDeclaredField|getDeclaredMethod|declaredMember|isAccessible\s*=|java\.lang\.reflect)"
)
RE_SOURCE_INSPECTION = re.compile(r"src/main|\.readText\s*\(|Files\.readString")
RE_SLEEP_TIMING = re.compile(
    r"\b(Thread\.sleep|System\.nanoTime|System\.currentTimeMillis|measureTimeMillis|measureNanoTime)\b"
)
RE_CONCURRENCY = re.compile(
    r"\b(CountDownLatch|CyclicBarrier|Semaphore|Executors\.|AtomicBoolean|Thread\s*\(|shadowOf\s*\(\s*Looper)"
)
RE_MOCKS = re.compile(
    r"\b(Mockito\.mock|mock\s*\(|mockk\s*\(|Mockito\.verify|verify\s*\(|whenever\s*\(|every\s*\{|org\.mockito|io\.mockk)"
)
RE_ASSERTION = re.compile(
    r"\b(assertEquals|assertNotEquals|assertTrue|assertFalse|assertNull|assertNotNull|"
    r"assertSame|assertNotSame|assertArrayEquals|assertThrows|assertThat|fail|verify)\s*[\(\{<]"
)
RE_SHARED_PREFS = re.compile(r"getSharedPreferences|SettingsManager\.(get|set)[A-Z]")
RE_SETTINGS_GET_SET = re.compile(r"(SettingsManager|SpeechSettings|MainBackgroundPreferences)\.(get|set)[A-Z]\w*\s*\(")
RE_BUILD_ACTIVITY = re.compile(r"Robolectric\.build(Activity|Service)\s*\(")
RE_TEMPLATE_TEST = re.compile(r"Example(Unit|Instrumented)Test|assertEquals\s*\(\s*4\s*,\s*2\s*\+\s*2\s*\)")
RE_COSMETIC_FILE = re.compile(
    r"(Theme|Color|(?<![a-z])Led(?=[A-Z]|$)|CornerButton|MainBackground|Showcase|Appearance|Geometry|Contour|RoundedLayout|ActionLabels)"
)
RE_SETTINGS_DEFAULT_FILE = re.compile(
    r"(DefaultsTest|PresetTest|SettingsTest|SettingLink|BuildConfigTest|IdentityTest|TutorialDevsChoice)",
    re.IGNORECASE,
)
RE_BEHAVIORAL_E2E_FILE = re.compile(
    r"(E2ETest|DeviceBehaviorTest|AospKeyboardViewTest|ClipboardHistoryPrivacyTest|SuggestionControllerNextWordTest|InputEventRouter|NotesActivityTest|QuickLauncherActivityTest)"
)
RE_CORE_DOMAIN_PATH = re.compile(
    r"(core/|backup/|telex/|ProtocolTest|ParserTest|SymSpell|Normalization|Casing|ModifierStateController|"
    r"TextInputController|AutoCorrectionManager|InputContextState|ClipboardHistoryPrivacy|"
    r"AccidentalKeyPress|PhysicalKeyResolver|TrackpadCoordinateMapper|MarkdownListEditing|"
    r"SpeechApiClient|SpeechComposingEditor|SpeechSessionController|OpenAiLiveSpeechClient)"
)
RE_HELPER_ONLY = re.compile(r"^Fake[A-Z]|Helper\.kt$|Fixture\.kt$")


@dataclass
class MethodInfo:
    name: str
    line: int
    lines: int
    assertions: int
    time_sec: Optional[float] = None
    flags: List[str] = field(default_factory=list)


@dataclass
class FileAudit:
    rel_path: str
    class_name: str
    source_set: str
    line_count: int
    test_count: int
    assertion_count: int
    is_robolectric: bool
    is_native_graphics: bool
    uses_reflection: bool
    reads_source_files: bool
    uses_sleep_or_timing: bool
    uses_concurrency: bool
    uses_mocks: bool
    uses_build_activity_or_service: bool
    pixel_bitmap_hits: int
    view_measure_hits: int
    settings_get_set_hits: int
    reflection_hits: int
    mock_hits: int
    git_commits: int
    time_sec: Optional[float]
    ms_per_test: Optional[float]
    score: int
    tier: int
    tier_label: str
    reasons: List[str]
    keep_signals: List[str]
    methods: List[MethodInfo] = field(default_factory=list)


def load_junit_timings() -> Tuple[Dict[str, float], Dict[Tuple[str, str], float]]:
    """Load latest JUnit XML timings per suite class and per (class, method)."""
    suite_times: Dict[str, float] = {}
    method_times: Dict[Tuple[str, str], float] = {}
    results_dir = REPO_ROOT / "app/build/test-results"
    if not results_dir.is_dir():
        return suite_times, method_times

    # Prefer testNightlyDebugUnitTest if it has the most suites, fallback to any
    xml_files = sorted(results_dir.glob("*/TEST-*.xml"))
    for xml_path in xml_files:
        try:
            root = ET.parse(xml_path).getroot()
        except ET.ParseError:
            continue
        cls = root.attrib.get("name", "")
        t = float(root.attrib.get("time", 0.0))
        # Keep the max observed time across variants so we don't underreport
        if cls not in suite_times or t > suite_times[cls]:
            suite_times[cls] = t
        for tc in root.findall("testcase"):
            mname = tc.attrib.get("name", "")
            mt = float(tc.attrib.get("time", 0.0))
            key = (cls, mname)
            if key not in method_times or mt > method_times[key]:
                method_times[key] = mt
    return suite_times, method_times


def load_git_churn_by_basename() -> Dict[str, int]:
    """Count commits touching each test filename (across pastiera->plektra rename)."""
    churn: Dict[str, int] = {}
    try:
        out = subprocess.check_output(
            [
                "git",
                "log",
                "--name-only",
                "--pretty=format:",
                "--",
                "app/src/test*",
                "app/src/androidTest*",
            ],
            cwd=REPO_ROOT,
            text=True,
            stderr=subprocess.DEVNULL,
        )
    except Exception:
        return churn
    for line in out.splitlines():
        line = line.strip()
        if not line:
            continue
        base = os.path.basename(line)
        churn[base] = churn.get(base, 0) + 1
    return churn


def parse_ci_repetitions() -> Tuple[int, List[str]]:
    """Inspect .github/workflows/ci.yml to count full-suite unit test runs per PR."""
    ci_path = REPO_ROOT / ".github/workflows/ci.yml"
    if not ci_path.is_file():
        return 1, []
    text = ci_path.read_text(encoding="utf-8", errors="ignore")
    tasks = re.findall(r":app:(test\w+UnitTest)(?!\s+--tests)", text)
    targeted = re.findall(r":app:test\w+UnitTest\s+--tests\s+([\w.]+)", text)
    return max(1, len(tasks)), tasks + [f"(targeted) {t}" for t in targeted]


def extract_methods(text: str, fqcn: str, method_times: Dict[Tuple[str, str], float]) -> List[MethodInfo]:
    """Extract @Test methods and per-method static metrics."""
    lines = text.splitlines()
    methods: List[MethodInfo] = []
    i = 0
    while i < len(lines):
        if RE_TEST_ANNOTATION.search(lines[i]):
            # Find the fun declaration within the next 6 lines
            fun_line = None
            fun_name = None
            for j in range(i, min(i + 8, len(lines))):
                m = re.search(r"\bfun\s+(`[^`]+`|\w+)\s*\(", lines[j])
                if m:
                    fun_line = j
                    fun_name = m.group(1).strip("`")
                    break
            if fun_line is not None and fun_name is not None:
                # Find method body by brace counting
                brace_depth = 0
                started = False
                end_line = fun_line
                for k in range(fun_line, len(lines)):
                    ln = lines[k]
                    if "{" in ln:
                        brace_depth += ln.count("{")
                        started = True
                    if "}" in ln:
                        brace_depth -= ln.count("}")
                    end_line = k
                    if started and brace_depth <= 0:
                        break
                body = "\n".join(lines[i : end_line + 1])
                assertions = len(RE_ASSERTION.findall(body))
                flags = []
                if RE_NATIVE_GRAPHICS.search(body):
                    flags.append("native-graphics")
                if RE_PIXEL_BITMAP.search(body):
                    flags.append("pixel/bitmap")
                if RE_REFLECTION.search(body):
                    flags.append("reflection")
                if RE_SLEEP_TIMING.search(body):
                    flags.append("sleep/timing")
                if RE_CONCURRENCY.search(body):
                    flags.append("concurrency")
                if RE_SOURCE_INSPECTION.search(body):
                    flags.append("source-regex")
                if assertions == 0:
                    flags.append("no-assertions")
                methods.append(
                    MethodInfo(
                        name=fun_name,
                        line=fun_line + 1,
                        lines=end_line - fun_line + 1,
                        assertions=assertions,
                        time_sec=method_times.get((fqcn, fun_name)),
                        flags=flags,
                    )
                )
                i = end_line + 1
                continue
        i += 1
    return methods


def detect_fqcn(text: str, path: Path) -> str:
    pkg_m = re.search(r"^\s*package\s+([\w.]+)", text, re.MULTILINE)
    pkg = pkg_m.group(1) if pkg_m else ""
    cls_m = re.search(r"\bclass\s+(\w+)", text)
    cls = cls_m.group(1) if cls_m else path.stem
    return f"{pkg}.{cls}" if pkg else cls


def audit_file(
    path: Path,
    suite_times: Dict[str, float],
    method_times: Dict[Tuple[str, str], float],
    churn_map: Dict[str, int],
) -> Optional[FileAudit]:
    if RE_HELPER_ONLY.search(path.name):
        return None
    text = path.read_text(encoding="utf-8", errors="ignore")
    test_count = len(RE_TEST_ANNOTATION.findall(text))
    if test_count == 0:
        return None

    rel_path = str(path.relative_to(REPO_ROOT))
    parts = path.relative_to(REPO_ROOT / "app/src").parts
    source_set = parts[0] if parts else "test"
    fqcn = detect_fqcn(text, path)
    lines = text.splitlines()
    line_count = len(lines)
    assertion_count = len(RE_ASSERTION.findall(text))

    is_robolectric = bool(RE_ROBOLECTRIC.search(text))
    is_native_graphics = bool(RE_NATIVE_GRAPHICS.search(text))
    reflection_hits = len(RE_REFLECTION.findall(text))
    uses_reflection = reflection_hits > 0
    reads_source_files = bool(RE_SOURCE_INSPECTION.search(text))
    uses_sleep_or_timing = bool(RE_SLEEP_TIMING.search(text))
    uses_concurrency = bool(RE_CONCURRENCY.search(text))
    mock_hits = len(RE_MOCKS.findall(text))
    uses_mocks = mock_hits > 0
    uses_build_activity = bool(RE_BUILD_ACTIVITY.search(text))
    pixel_hits = len(RE_PIXEL_BITMAP.findall(text))
    measure_hits = len(RE_VIEW_LAYOUT_MEASURE.findall(text))
    settings_gs_hits = len(RE_SETTINGS_GET_SET.findall(text))
    git_commits = churn_map.get(path.name, 0)

    time_sec = suite_times.get(fqcn)
    ms_per_test = (time_sec * 1000.0 / test_count) if (time_sec is not None and test_count > 0) else None

    methods = extract_methods(text, fqcn, method_times)

    # --- Scoring Model ---
    # Higher score = lower value / stronger purge candidate.
    score = 0
    reasons: List[str] = []
    keep_signals: List[str] = []

    # 1. Template / boilerplate junk
    if RE_TEMPLATE_TEST.search(text) or path.name in ("ExampleUnitTest.kt", "ExampleInstrumentedTest.kt"):
        score += 100
        reasons.append("Android Studio boilerplate template test")

    # 2. Debug / showcase / easter-egg only
    if source_set == "testDebug" or "Showcase" in path.name or "MainBackground" in path.name:
        score += 55
        reasons.append("Debug-only showcase or cosmetic easter-egg test")

    # 3. Native graphics / pixel / canvas / brittle layout geometry
    if is_native_graphics:
        score += 40
        reasons.append(f"Slow @GraphicsMode(NATIVE) pixel/rendering test ({pixel_hits} bitmap/path ops)")
    elif pixel_hits >= 2:
        score += 30
        reasons.append(f"Bitmap/canvas pixel inspection ({pixel_hits} ops)")

    if measure_hits >= 2:
        score += 20
        reasons.append(f"Hardcoded View measure/layout geometry assertions ({measure_hits} calls)")

    # 4. Reflection / private internals coupling
    if uses_reflection:
        pts = 25 + min(20, reflection_hits * 3)
        score += pts
        reasons.append(f"Reflects into private internals ({reflection_hits} reflection calls)")

    # 5. Source-code regex inspection
    if reads_source_files and "SettingLink" in path.name:
        score += 30
        reasons.append("Regex-scans .kt source files on disk")

    # 6. Flakiness / timing / sleep / real threads
    if uses_sleep_or_timing:
        score += 25
        reasons.append("Uses Thread.sleep or wall-clock timing (flakiness risk)")
    if uses_concurrency:
        score += 15
        reasons.append("Uses real threads/latches/looper synchronization (flakiness risk)")

    # 7. Trivial SharedPreferences / Settings getter-setter roundtrip
    if settings_gs_hits >= 3 and (settings_gs_hits / max(1, test_count)) >= 2.0 and not RE_CORE_DOMAIN_PATH.search(rel_path):
        score += 35
        reasons.append(f"Settings/SharedPreferences getter-setter roundtrip ({settings_gs_hits} get/set calls)")
    elif RE_SETTINGS_DEFAULT_FILE.search(path.name):
        score += 30
        reasons.append("Tests static defaults, presets, link registry, or BuildConfig constants")

    # 8. Cosmetic / visual / theme / LED / corner styling
    if RE_COSMETIC_FILE.search(path.name):
        score += 25
        reasons.append("Cosmetic/visual/theme/LED/geometry styling test")

    # 9. Robolectric overhead vs test count / value
    if is_robolectric:
        if test_count <= 2:
            score += 25
            reasons.append(f"Boots full Robolectric runtime for only {test_count} test(s)")
        elif test_count <= 5 and not uses_build_activity:
            score += 12
            reasons.append(f"Uses Robolectric for {test_count} small tests (likely only needs Context/Prefs)")
        if uses_build_activity:
            score += 15
            reasons.append("Instantiates full Android Activity/Service under Robolectric")

    # 10. Runtime cost
    if time_sec is not None:
        if time_sec >= 2.0:
            score += 25
            reasons.append(f"Very slow suite ({time_sec:.2f}s)")
        elif time_sec >= 0.75:
            score += 12
            reasons.append(f"Slow suite ({time_sec:.2f}s)")
        if ms_per_test is not None and ms_per_test >= 300:
            score += 15
            reasons.append(f"High per-test cost ({ms_per_test:.0f}ms/test)")

    # 11. High git churn + brittle signals
    if git_commits >= 8 and (uses_reflection or is_native_graphics or measure_hits >= 2 or is_robolectric):
        score += 15
        reasons.append(f"High churn ({git_commits} commits) on brittle/Robolectric test")
    elif git_commits >= 15:
        score += 8
        reasons.append(f"Very high git churn ({git_commits} commits)")

    # 12. Over-mocked
    if mock_hits >= 10:
        score += 15
        reasons.append(f"Heavy mocking ({mock_hits} mock/verify references)")

    # 13. Micro-file fragmentation / trivial one-liner tests
    if test_count == 1 and line_count < 60:
        score += 20
        reasons.append(f"Single tiny test file ({line_count} LOC)")
    elif test_count <= 2 and line_count <= 28:
        score += 30
        reasons.append(f"Trivial micro-test file ({test_count} tests, {line_count} LOC)")

    # 14. Weak/missing assertions
    if assertion_count < test_count:
        score += 20
        reasons.append(f"Low assertion density ({assertion_count} assertions across {test_count} tests)")

    # --- Protective Keep Signals (subtract from purge score) ---
    if not is_robolectric and not uses_mocks and not uses_reflection and not RE_TEMPLATE_TEST.search(text):
        score -= 20
        keep_signals.append("Fast pure-JVM unit test (no Robolectric/mocks/reflection)")

    if RE_CORE_DOMAIN_PATH.search(rel_path):
        score -= 18
        keep_signals.append("Covers core keyboard/input/suggestion/backup/protocol logic")

    if time_sec is not None and time_sec < 0.15 and test_count >= 5 and not is_robolectric:
        score -= 10
        keep_signals.append(f"High throughput ({test_count} tests in {time_sec*1000:.0f}ms)")

    # Classify into Tiers
    # Keep behavioral E2E / high-churn integration suites in T2-SLIM/REWRITE rather than blind T1-DELETE
    is_behavioral_e2e = bool(RE_BEHAVIORAL_E2E_FILE.search(path.name))
    if score >= 55 and not is_behavioral_e2e:
        tier = 1
        tier_label = "T1-DELETE"
    elif score >= 35 or (score >= 55 and is_behavioral_e2e):
        tier = 2
        tier_label = "T2-SLIM/REWRITE"
    elif score >= 10:
        tier = 3
        tier_label = "T3-TRIM/CONSOLIDATE"
    else:
        tier = 4
        tier_label = "T4-KEEP"

    return FileAudit(
        rel_path=rel_path,
        class_name=fqcn,
        source_set=source_set,
        line_count=line_count,
        test_count=test_count,
        assertion_count=assertion_count,
        is_robolectric=is_robolectric,
        is_native_graphics=is_native_graphics,
        uses_reflection=uses_reflection,
        reads_source_files=reads_source_files,
        uses_sleep_or_timing=uses_sleep_or_timing,
        uses_concurrency=uses_concurrency,
        uses_mocks=uses_mocks,
        uses_build_activity_or_service=uses_build_activity,
        pixel_bitmap_hits=pixel_hits,
        view_measure_hits=measure_hits,
        settings_get_set_hits=settings_gs_hits,
        reflection_hits=reflection_hits,
        mock_hits=mock_hits,
        git_commits=git_commits,
        time_sec=round(time_sec, 3) if time_sec is not None else None,
        ms_per_test=round(ms_per_test, 1) if ms_per_test is not None else None,
        score=score,
        tier=tier,
        tier_label=tier_label,
        reasons=reasons,
        keep_signals=keep_signals,
        methods=methods,
    )


def collect_all_audits() -> List[FileAudit]:
    suite_times, method_times = load_junit_timings()
    churn_map = load_git_churn_by_basename()
    audits: List[FileAudit] = []
    for root in TEST_ROOTS:
        if not root.is_dir():
            continue
        for path in sorted(root.rglob("*.kt")) + sorted(root.rglob("*.java")):
            a = audit_file(path, suite_times, method_times, churn_map)
            if a is not None:
                audits.append(a)
    audits.sort(key=lambda x: (-x.score, -(x.time_sec or 0.0), x.rel_path))
    return audits


def format_markdown(audits: List[FileAudit], ci_reps: int, ci_tasks: List[str], show_methods: bool = False) -> str:
    total_files = len(audits)
    total_tests = sum(a.test_count for a in audits)
    total_loc = sum(a.line_count for a in audits)
    total_time = sum(a.time_sec or 0.0 for a in audits)

    lines: List[str] = []
    lines.append("# Plektra Low-Value Test Audit Report\n")
    lines.append(f"- **Test files audited**: {total_files}")
    lines.append(f"- **Total `@Test` methods**: {total_tests}")
    lines.append(f"- **Total test LOC**: {total_loc:,}")
    lines.append(f"- **Measured suite runtime (single variant from JUnit XML)**: {total_time:.2f}s")
    lines.append(f"- **CI full-suite multiplier (`.github/workflows/ci.yml`)**: **{ci_reps}x** full runs + targeted pre-runs (~{total_time * ci_reps:.1f}s pure test execution per PR, excluding Gradle/compile overhead)\n")

    lines.append("## Summary by Tier\n")
    lines.append("| Tier | Meaning | Files | % Files | `@Test`s | % Tests | LOC | Measured Time | % Time |")
    lines.append("|---|---|---:|---:|---:|---:|---:|---:|---:|")
    for t, label, desc in [
        (1, "T1-DELETE", "Immediate delete (junk, cosmetic/pixel/LED, trivial prefs/defaults, boilerplate)"),
        (2, "T2-SLIM/REWRITE", "High-cost / brittle / flaky (trim bloat, drop reflection/sleep/Robolectric)"),
        (3, "T3-TRIM/CONSOLIDATE", "Trim/consolidate (over-fragmented small Robolectric/mock/constant tests)"),
        (4, "T4-KEEP", "Keep (fast, high-signal core behavior)"),
    ]:
        sub = [a for a in audits if a.tier == t]
        f_cnt = len(sub)
        t_cnt = sum(a.test_count for a in sub)
        l_cnt = sum(a.line_count for a in sub)
        tm = sum(a.time_sec or 0.0 for a in sub)
        lines.append(
            f"| **{label}** | {desc} | {f_cnt} | {f_cnt*100/max(1,total_files):.1f}% | "
            f"{t_cnt} | {t_cnt*100/max(1,total_tests):.1f}% | {l_cnt:,} | {tm:.2f}s | {tm*100/max(0.01,total_time):.1f}% |"
        )

    t12 = [a for a in audits if a.tier in (1, 2)]
    t123 = [a for a in audits if a.tier in (1, 2, 3)]
    lines.append("")
    lines.append(
        f"> **Purge impact (T1 + T2)**: Removing {len(t12)} files ({sum(a.test_count for a in t12)} tests, "
        f"{sum(a.test_count for a in t12)*100/max(1,total_tests):.1f}% of tests, "
        f"{sum(a.line_count for a in t12):,} LOC) eliminates "
        f"**{sum(a.time_sec or 0.0 for a in t12):.2f}s ({sum(a.time_sec or 0.0 for a in t12)*100/max(0.01,total_time):.1f}%)** of measured test time."
    )
    lines.append(
        f"> **Aggressive purge impact (T1 + T2 + T3)**: {len(t123)} files ({sum(a.test_count for a in t123)} tests, "
        f"{sum(a.test_count for a in t123)*100/max(1,total_tests):.1f}% of tests, "
        f"{sum(a.line_count for a in t123):,} LOC) eliminates "
        f"**{sum(a.time_sec or 0.0 for a in t123):.2f}s ({sum(a.time_sec or 0.0 for a in t123)*100/max(0.01,total_time):.1f}%)** of measured test time.\n"
    )

    for t, heading in [
        (1, "## Tier 1 — Immediate Delete Candidates"),
        (2, "## Tier 2 — High-Cost / Brittle Suites (Slim, Decouple, or Rewrite)"),
        (3, "## Tier 3 — Trim / Consolidate Candidates"),
        (4, "## Tier 4 — Keep (High-Signal Core Tests)"),
    ]:
        sub = [a for a in audits if a.tier == t]
        lines.append(f"{heading} ({len(sub)} files, {sum(a.test_count for a in sub)} tests)\n")
        lines.append("| Score | File | Tests | LOC | Time | Churn | Top Signals |")
        lines.append("|---:|---|---:|---:|---:|---:|---|")
        for a in sub:
            tm_s = f"{a.time_sec:.2f}s" if a.time_sec is not None else "-"
            sig = "; ".join(a.reasons[:3]) if a.reasons else "; ".join(a.keep_signals[:2])
            lines.append(
                f"| {a.score} | `{a.rel_path}` | {a.test_count} | {a.line_count} | {tm_s} | {a.git_commits} | {sig} |"
            )
        lines.append("")

    if show_methods:
        lines.append("## Flagged Individual `@Test` Methods (Slow or Brittle)\n")
        flagged: List[Tuple[str, MethodInfo]] = []
        for a in audits:
            for m in a.methods:
                if m.flags or (m.time_sec is not None and m.time_sec >= 0.3):
                    flagged.append((a.rel_path, m))
        flagged.sort(key=lambda x: (-(x[1].time_sec or 0.0), -len(x[1].flags)))
        lines.append("| File:Line | Method | Time | Flags |")
        lines.append("|---|---|---:|---|")
        for rel, m in flagged[:80]:
            tm_s = f"{m.time_sec:.2f}s" if m.time_sec is not None else "-"
            lines.append(f"| `{rel}:{m.line}` | `{m.name}` | {tm_s} | {', '.join(m.flags) or 'slow'} |")
        lines.append("")

    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit low-value tests in Plektra.")
    parser.add_argument("--tier", help="Comma-separated tiers to print (e.g. 1,2)", default="1,2,3,4")
    parser.add_argument("--min-score", type=int, default=None, help="Only include files with score >= N")
    parser.add_argument("--markdown", help="Write full markdown report to path")
    parser.add_argument("--json", dest="json_path", help="Write machine-readable JSON report to path")
    parser.add_argument("--show-methods", action="store_true", help="Include flagged individual @Test methods")
    args = parser.parse_args()

    tiers = {int(x.strip()) for x in args.tier.split(",") if x.strip()}
    audits = collect_all_audits()
    ci_reps, ci_tasks = parse_ci_repetitions()

    filtered = [
        a for a in audits
        if a.tier in tiers and (args.min_score is None or a.score >= args.min_score)
    ]

    if args.markdown:
        md = format_markdown(audits, ci_reps, ci_tasks, show_methods=args.show_methods)
        Path(args.markdown).write_text(md, encoding="utf-8")
        print(f"Wrote Markdown report to {args.markdown}")

    if args.json_path:
        payload = {
            "summary": {
                "total_files": len(audits),
                "total_tests": sum(a.test_count for a in audits),
                "total_loc": sum(a.line_count for a in audits),
                "measured_time_sec": round(sum(a.time_sec or 0.0 for a in audits), 3),
                "ci_full_suite_runs": ci_reps,
                "ci_tasks": ci_tasks,
            },
            "files": [asdict(a) for a in audits],
        }
        Path(args.json_path).write_text(json.dumps(payload, indent=2), encoding="utf-8")
        print(f"Wrote JSON report to {args.json_path}")

    # Print concise terminal summary
    total_files = len(audits)
    total_tests = sum(a.test_count for a in audits)
    total_time = sum(a.time_sec or 0.0 for a in audits)
    print(f"Plektra Test Audit: {total_files} files | {total_tests} @Tests | {total_time:.2f}s measured | {ci_reps}x CI runs")
    print("-" * 100)
    for t in (1, 2, 3, 4):
        sub = [a for a in audits if a.tier == t]
        tm = sum(a.time_sec or 0.0 for a in sub)
        tc = sum(a.test_count for a in sub)
        print(
            f"Tier {t} ({sub[0].tier_label if sub else '-'}): "
            f"{len(sub):3d} files ({len(sub)*100/max(1,total_files):4.1f}%) | "
            f"{tc:4d} tests ({tc*100/max(1,total_tests):4.1f}%) | "
            f"{tm:5.2f}s ({tm*100/max(0.01,total_time):4.1f}%)"
        )
    print("-" * 100)
    for a in filtered:
        tm_s = f"{a.time_sec:5.2f}s" if a.time_sec is not None else "    - "
        print(f"[{a.tier_label:19s}] score={a.score:3d}  tests={a.test_count:2d}  {tm_s}  churn={a.git_commits:2d}  {a.rel_path}")
        if a.reasons:
            print(f"    reasons: {'; '.join(a.reasons)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
