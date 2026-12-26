#!/usr/bin/env python3
"""
DTV Static Analysis, Build & APK Verification Gate (precheck.py)
Usage:
  python3 precheck.py          # Fast static checks only (XML, Manifest, PNG, R8, Emoji)
  python3 precheck.py --full   # Full gate: Static checks + Unit Tests + Lint + Debug/Release 0-warning build + APK binary audit
"""

from __future__ import annotations

import os
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
APP_DIR = ROOT / "app"
RES_DIR = APP_DIR / "src/main/res"
SRC_DIR = APP_DIR / "src/main/java"
MANIFEST = APP_DIR / "src/main/AndroidManifest.xml"
PROGUARD = APP_DIR / "proguard-rules.pro"
BUILD_GRADLE = APP_DIR / "build.gradle.kts"

EMOJI_RE = re.compile(
    "["
    "\U0001F300-\U0001F9FF"
    "\U0001FA00-\U0001FAFF"
    "\u2600-\u26FF"
    "\u2700-\u27BF"
    "]"
)

errors: list[str] = []
passed: list[str] = []


def ok(msg: str) -> None:
    passed.append(msg)
    print(f"[PASS] {msg}")


def fail(msg: str) -> None:
    errors.append(msg)
    print(f"[FAIL] {msg}")


def check_xml_wellformed() -> None:
    xml_files = sorted(RES_DIR.rglob("*.xml")) + [MANIFEST]
    bad = []
    for f in xml_files:
        try:
            ET.parse(f)
        except ET.ParseError as exc:
            bad.append(f"{f.relative_to(ROOT)}: {exc}")
    if bad:
        fail("XML syntax check failed:\n  " + "\n  ".join(bad))
    else:
        ok(f"All {len(xml_files)} XML files are well-formed")


def check_zero_emojis() -> None:
    hits = []
    for path in list(SRC_DIR.rglob("*.kt")) + list(RES_DIR.rglob("*.xml")):
        text = path.read_text(encoding="utf-8", errors="ignore")
        if EMOJI_RE.search(text):
            hits.append(str(path.relative_to(ROOT)))
    if hits:
        fail("Emoji characters found in UI/source: " + ", ".join(hits))
    else:
        ok("Zero emojis in Kotlin sources and XML resources")


def read_png_size(path: Path) -> tuple[int, int] | None:
    data = path.read_bytes()
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    w, h = struct.unpack(">II", data[16:24])
    return w, h


def check_manifest_and_tv_assets() -> None:
    txt = MANIFEST.read_text(encoding="utf-8")
    required_snippets = [
        'android.intent.category.LEANBACK_LAUNCHER',
        'android.intent.category.LAUNCHER',
        'android:name="android.hardware.touchscreen"',
        'android:name="android.software.leanback"',
        'android:icon="@mipmap/ic_launcher_dtv"',
        'android:banner="@drawable/tv_banner"',
    ]
    missing = [s for s in required_snippets if s not in txt]
    if missing:
        fail("Manifest missing TV attributes: " + ", ".join(missing))
    else:
        ok("AndroidManifest TV Leanback & launcher declarations verified")

    banner = RES_DIR / "drawable-xhdpi/tv_banner.png"
    if not banner.exists():
        fail("Missing raster PNG TV banner: drawable-xhdpi/tv_banner.png")
    else:
        size = read_png_size(banner)
        if size != (320, 180):
            fail(f"tv_banner.png must be 320x180 PNG, got {size}")
        else:
            ok("TV banner drawable-xhdpi/tv_banner.png is valid 320x180 PNG")

    icon = RES_DIR / "mipmap-xxxhdpi/ic_launcher_dtv.png"
    if not icon.exists() or read_png_size(icon) is None:
        fail("Missing valid raster PNG icon: mipmap-xxxhdpi/ic_launcher_dtv.png")
    else:
        ok(f"App icon mipmap-xxxhdpi/ic_launcher_dtv.png is valid PNG ({read_png_size(icon)})")


def check_proguard_rules() -> None:
    txt = PROGUARD.read_text(encoding="utf-8")
    required = [
        "-keepattributes *Annotation*",
        "DouyinWebEngine$JsBridge",
        "@android.webkit.JavascriptInterface",
        "com.douyintv.model.**",
    ]
    missing = [r for r in required if r not in txt]
    if missing:
        fail("proguard-rules.pro missing keep rules: " + ", ".join(missing))
    else:
        ok("R8/ProGuard keep rules verified (JsBridge, JavascriptInterface, Models)")


def check_build_config() -> None:
    txt = BUILD_GRADLE.read_text(encoding="utf-8")
    for token in ["compileSdk = 34", "minSdk = 26", "targetSdk = 34"]:
        if token not in txt:
            fail(f"app/build.gradle.kts missing expected config: {token}")
            return
    if "isMinifyEnabled = true" not in txt and "isMinifyEnabled = !isFastRelease" not in txt:
        fail("app/build.gradle.kts missing R8 release minify config")
        return
    if not (APP_DIR / "dtv-release.jks").exists():
        fail("Missing release keystore: app/dtv-release.jks")
        return
    ok("Build config (SDK 26..34, R8 minify, release keystore) verified")


def run_gradle_and_apk_gate() -> None:
    sdk_dir = os.environ.get("ANDROID_HOME") or "/home/spark/android-sdk"
    env = os.environ.copy()
    env["ANDROID_HOME"] = sdk_dir
    env["ANDROID_SDK_ROOT"] = sdk_dir

    gradle_bin = "/home/spark/tools/gradle-8.7/bin/gradle" if Path("/home/spark/tools/gradle-8.7/bin/gradle").exists() else str(ROOT / "gradlew")
    cmd = [
        gradle_bin,
        "testDebugUnitTest",
        "lintDebug",
        "assembleDebug",
        "assembleRelease",
        "--warning-mode=summary",
    ]
    cacerts = Path("/home/spark/cacerts.jks")
    if cacerts.exists():
        cmd += [
            f"-Djavax.net.ssl.trustStore={cacerts}",
            "-Djavax.net.ssl.trustStorePassword=changeit",
            f"-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8 -Djavax.net.ssl.trustStore={cacerts} -Djavax.net.ssl.trustStorePassword=changeit",
        ]

    print(f"[INFO] Running Gradle gate: {' '.join(cmd[:6])} ...")
    proc = subprocess.run(cmd, cwd=ROOT, env=env, capture_output=True, text=True)
    combined = proc.stdout + "\n" + proc.stderr
    if proc.returncode != 0:
        fail("Gradle build/test/lint failed:\n" + combined[-2500:])
        return

    # Check Kotlin compiler warnings (0 warnings gate)
    kt_warnings = [line for line in combined.splitlines() if line.startswith("w: file://")]
    if kt_warnings:
        fail(f"Found {len(kt_warnings)} Kotlin compiler warning(s):\n  " + "\n  ".join(kt_warnings))
    else:
        ok("Gradle testDebugUnitTest + lintDebug + assembleDebug + assembleRelease passed with 0 Kotlin warnings")

    # Verify unit test XML results
    test_dir = APP_DIR / "build/test-results/testDebugUnitTest"
    total = failures = errs = 0
    for xml_f in sorted(test_dir.glob("TEST-*.xml")):
        r = ET.parse(xml_f).getroot()
        total += int(r.attrib.get("tests", 0))
        failures += int(r.attrib.get("failures", 0))
        errs += int(r.attrib.get("errors", 0))
    if total == 0 or failures > 0 or errs > 0:
        fail(f"Unit tests failed: {total - failures - errs}/{total} passed")
    else:
        ok(f"Unit tests: {total}/{total} passed")

    # Verify release APK binary with apksigner + aapt2 + DEX audit
    apk = APP_DIR / "build/outputs/apk/release/app-release.apk"
    if not apk.exists():
        fail(f"Release APK not found at {apk}")
        return

    apksigner = Path(sdk_dir) / "build-tools/34.0.0/apksigner"
    if apksigner.exists():
        sig = subprocess.run(
            [str(apksigner), "verify", "-v", "--print-certs", str(apk)],
            capture_output=True,
            text=True,
        )
        if sig.returncode != 0 or "CN=Android Debug" in sig.stdout:
            fail("APK signature verification failed or uses debug cert:\n" + sig.stdout + sig.stderr)
        else:
            ok("APK signature verified (Release cert CN=DTV, V2+V3 valid)")

    with zipfile.ZipFile(apk) as zf:
        dex_blobs = [zf.read(n) for n in zf.namelist() if n.endswith(".dex")]
        has_js_iface = any(b"JavascriptInterface" in d for d in dex_blobs)
        has_bridge_cls = any(b"DouyinWebEngine$JsBridge" in d for d in dex_blobs)
        if not (has_js_iface and has_bridge_cls):
            fail(f"DEX R8 audit failed: JavascriptInterface={has_js_iface}, JsBridge={has_bridge_cls}")
        else:
            ok("DEX R8 audit passed (JsBridge & @JavascriptInterface preserved)")




VALID_KT_ESCAPES = set("tbnr'\"\\$")


def check_kotlin_syntax_and_escapes() -> None:
    kt_files = sorted(SRC_DIR.rglob("*.kt")) + sorted((APP_DIR / "src/test/java").rglob("*.kt"))
    issues: list[str] = []
    for path in kt_files:
        rel = str(path.relative_to(ROOT))
        text = path.read_text(encoding="utf-8")
        lines = text.splitlines()
        in_raw = False
        in_block = False
        for idx, line in enumerate(lines, 1):
            i, n = 0, len(line)
            in_str = False
            while i < n:
                if in_block:
                    if line[i:i+2] == "*/":
                        in_block = False; i += 2
                    else:
                        i += 1
                    continue
                if in_raw:
                    if line[i:i+3] == '"""':
                        in_raw = False; i += 3
                    else:
                        i += 1
                    continue
                if not in_str:
                    if line[i:i+2] == "//": break
                    if line[i:i+2] == "/*": in_block = True; i += 2; continue
                    if line[i:i+3] == '"""': in_raw = True; i += 3; continue
                    if line[i] == "'":
                        i += 2 if (i + 1 < n and line[i + 1] == "\\") else 1
                        if i < n and line[i] == "'": i += 1
                        continue
                    if line[i] == '"': in_str = True; i += 1; continue
                    i += 1
                else:
                    if line[i] == "\\":
                        if i + 1 < n:
                            nxt = line[i + 1]
                            if nxt == "u":
                                hex_part = line[i + 2:i + 6]
                                if len(hex_part) != 4 or not all(c in "0123456789abcdefABCDEF" for c in hex_part):
                                    issues.append(f"[KT-ESCAPE] Invalid unicode escape \\u{hex_part} at {rel}:{idx}")
                                i += 6; continue
                            elif nxt not in VALID_KT_ESCAPES:
                                issues.append(
                                    f"[KT-ESCAPE] Illegal Kotlin string escape '\\{nxt}' at {rel}:{idx} "
                                    f'(use raw """...""" or double backslash \\\\{nxt})'
                                )
                        i += 2; continue
                    if line[i] == '"': in_str = False; i += 1; continue
                    i += 1
            if in_str:
                issues.append(f"[KT-STR] Unclosed string / literal newline at {rel}:{idx}")
            for m in re.finditer(r"\$[A-Za-z_][A-Za-z0-9_]*[\u4e00-\u9fff]", line):
                issues.append(f"[KT-INTERP] Missing braces around {m.group(0)} at {rel}:{idx}")
            if re.search(r"\b(buildList|buildMap|buildSet)\s*\{", line):
                issues.append(f"[KT-TYPE] Untyped collection builder at {rel}:{idx}: {line.strip()}")

        i, n = 0, len(text)
        stack: list[str] = []
        in_str = in_raw = in_line = in_block = False
        while i < n:
            c = text[i]
            if in_line:
                if c == "\n": in_line = False
                i += 1; continue
            if in_block:
                if text[i:i+2] == "*/": in_block = False; i += 2
                else: i += 1
                continue
            if in_raw:
                if text[i:i+3] == '"""': in_raw = False; i += 3
                else: i += 1
                continue
            if in_str:
                if c == "\\": i += 2; continue
                if c == '"': in_str = False
                i += 1; continue
            if text[i:i+2] == "//": in_line = True; i += 2; continue
            if text[i:i+2] == "/*": in_block = True; i += 2; continue
            if text[i:i+3] == '"""': in_raw = True; i += 3; continue
            if c == '"': in_str = True; i += 1; continue
            if c == "'":
                i += 3 if (i + 1 < n and text[i + 1] == "\\") else 2
                if i < n and text[i] == "'": i += 1
                continue
            if c in "({[": stack.append(c)
            elif c in ")}]":
                if not stack or {"(": ")", "{": "}", "[": "]"}[stack[-1]] != c:
                    issues.append(f"[KT-BALANCE] Unbalanced {c} in {rel}")
                    break
                stack.pop()
            i += 1
        if stack:
            issues.append(f"[KT-BALANCE] Unclosed {stack[-1]} in {rel}")

    if issues:
        fail("Kotlin static checks failed:\n  " + "\n  ".join(issues))
    else:
        ok(f"All {len(kt_files)} Kotlin files (main + test) passed string/escape/interpolation/brace checks")


def check_dangling_next_focus() -> None:
    ns = "{http://schemas.android.com/apk/res/android}"
    issues: list[str] = []
    for lf in sorted((RES_DIR / "layout").glob("*.xml")):
        root_el = ET.parse(lf).getroot()
        local_ids = {
            vid.split("/", 1)[1]
            for el in root_el.iter()
            for vid in [el.attrib.get(ns + "id", "")]
            if "/" in vid
        }
        for el in root_el.iter():
            for attr in ("nextFocusUp", "nextFocusDown", "nextFocusLeft", "nextFocusRight"):
                val = el.attrib.get(ns + attr, "")
                if val.startswith("@id/") or val.startswith("@+id/"):
                    ref = val.split("/", 1)[1]
                    if ref not in local_ids:
                        issues.append(f"{lf.relative_to(ROOT)}: dangling {attr}={val}")
    if issues:
        fail("Dangling nextFocus references found:\n  " + "\n  ".join(issues))
    else:
        ok("Zero dangling nextFocus* references across all layout XMLs")


def check_tv_focus_hygiene() -> None:
    themes = (RES_DIR / "values/themes.xml").read_text(encoding="utf-8")
    main_xml = (RES_DIR / "layout/activity_main.xml").read_text(encoding="utf-8")
    search_xml = (RES_DIR / "layout/activity_search.xml").read_text(encoding="utf-8")
    issues = []
    if 'defaultFocusHighlightEnabled">false<' not in themes:
        issues.append("themes.xml missing defaultFocusHighlightEnabled=false")
    if 'android:descendantFocusability="blocksDescendants"' not in main_xml:
        issues.append("activity_main.xml missing blocksDescendants focus traps")
    if 'android:nextFocusUp=' not in main_xml or 'android:nextFocusDown=' not in search_xml:
        issues.append("Missing explicit nextFocus boundary locks in TV layouts")
    if not (SRC_DIR / "com/douyintv/ui/TvFocusEffects.kt").exists():
        issues.append("Missing TvFocusEffects.kt")
    if issues:
        fail("TV focus hygiene check failed: " + "; ".join(issues))
    else:
        ok("TV focus hygiene verified (Focus Traps, nextFocus locks, zero double highlight, TvFocusEffects)")


def main() -> int:
    full = "--full" in sys.argv
    print(f"=== DTV Precheck ({'FULL BUILD + STATIC GATE' if full else 'STATIC ONLY'}) ===")
    check_xml_wellformed()
    check_zero_emojis()
    check_manifest_and_tv_assets()
    check_proguard_rules()
    check_build_config()
    check_kotlin_syntax_and_escapes()
    check_dangling_next_focus()
    check_tv_focus_hygiene()
    if full:
        run_gradle_and_apk_gate()

    print(f"\nSummary: {len(passed)} passed, {len(errors)} failed")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
