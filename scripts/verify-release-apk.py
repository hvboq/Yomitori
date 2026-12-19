#!/usr/bin/env python3
"""Verify a signed Yomitori ARM64 release APK before or after publishing."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

DEFAULT_EXPECTED_PACKAGE = "app.yomitori.yakuyomi"
DEFAULT_EXPECTED_TARGET_SDK = 36
MODELS_V6_MANIFEST_URL = b"https://raw.githubusercontent.com/hvboq/yomitori-engine/models-v6/models.json"
REQUIRED_DEX_CLASSES = (
    "Lli/joye/yakuyomi/engine/NcnnBackend;",
    "Lmihon/source/aidoku/AixSourceManager;",
    "Lmihon/source/aidoku/AidokuWasmRuntime;",
    "Lmihon/source/aidoku/AixImportPreview;",
    "Lmihon/source/aidoku/AixSourceJson$$serializer;",
    "Leu/kanade/tachiyomi/extension/util/ExtensionInstallService;",
)
EXPECTED_BUNDLED_AIX_ASSETS = [
    "assets/bundled_aix/ja.mangamura.aix",
    "assets/bundled_aix/ja.rawkuma.aix",
    "assets/bundled_aix/ko.eleventoon.aix",
    "assets/bundled_aix/multi.ehentai.aix",
    "assets/bundled_aix/multi.mangadex.aix",
]
FORBIDDEN_BUNDLED_AIX_ASSETS = {
    "assets/bundled_aix/multi.hitomi.aix",
}
FORBIDDEN_DEX_MARKERS = (
    b"Yomitori-development",
    b"yomitori-engine-development",
    b"Yomitori-workspace",
    b"/Users/user/",
    b"C:\\Users\\",
    b"hvboq-android-release.jks",
)


def parse_version_tuple(name: str) -> tuple[int, ...]:
    parts: list[int] = []
    for token in re.split(r"[^0-9]+", name):
        if token:
            parts.append(int(token))
    return tuple(parts)


def find_build_tools_dir(explicit: str | None) -> Path:
    required_tools = ("apksigner", "zipalign", "aapt2", "dexdump")
    if explicit:
        bt = Path(explicit)
        missing = [t for t in required_tools if not (bt / t).is_file()]
        if missing:
            raise SystemExit(f"Build-tools dir {bt} missing tools: {', '.join(missing)}")
        return bt

    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk_root:
        raise SystemExit("ANDROID_HOME or ANDROID_SDK_ROOT must be set (or pass --build-tools-dir)")

    bt_root = Path(sdk_root) / "build-tools"
    if not bt_root.is_dir():
        raise SystemExit(f"build-tools directory not found at {bt_root}")

    candidates = []
    for child in bt_root.iterdir():
        if child.is_dir() and all((child / t).is_file() for t in required_tools):
            candidates.append((parse_version_tuple(child.name), child.name, child))

    if not candidates:
        raise SystemExit(f"No build-tools directory under {bt_root} contains {', '.join(required_tools)}")

    candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)
    return candidates[0][2]


def run_cmd(cmd: list[str]) -> str:
    proc = subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if proc.returncode != 0:
        raise SystemExit(f"Command failed ({proc.returncode}): {' '.join(cmd)}\n{proc.stdout}")
    return proc.stdout


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_xmltree_nodes(xml_text: str) -> list[tuple[int, str, list[str]]]:
    """Return (indent, header, attribute_lines) tuples for each E:/A: block in aapt2 xmltree output."""
    nodes: list[tuple[int, str, list[str]]] = []
    for raw_line in xml_text.splitlines():
        if not raw_line.strip():
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        stripped = raw_line.strip()
        if stripped.startswith("E: "):
            nodes.append((indent, stripped, []))
        elif stripped.startswith("A: ") and nodes:
            nodes[-1][2].append(stripped)
    return nodes


def verify_manifest(xml_text: str) -> dict[str, object]:
    nodes = parse_xmltree_nodes(xml_text)

    # 1. WRITE_EXTERNAL_STORAGE maxSdkVersion == 29
    write_storage_max_sdk: int | None = None
    found_write_storage = False
    for _indent, header, attrs in nodes:
        if not header.startswith("E: uses-permission "):
            continue
        joined = "\n".join(attrs)
        if 'android.permission.WRITE_EXTERNAL_STORAGE' in joined:
            found_write_storage = True
            match = re.search(
                r"android:maxSdkVersion\([^)]*\)(?:=\([^)]*\)|=)(0x[0-9a-fA-F]+|\d+)",
                joined,
            )
            if match:
                write_storage_max_sdk = int(match.group(1), 0)
            break
    if not found_write_storage or write_storage_max_sdk != 29:
        raise SystemExit(
            f"Manifest check failed: WRITE_EXTERNAL_STORAGE found={found_write_storage}, "
            f"maxSdkVersion={write_storage_max_sdk} (expected 29)"
        )

    # 2. No BROWSABLE category on any intent-filter mentioning aix
    aix_filters_checked = 0
    for idx, (indent, header, _attrs) in enumerate(nodes):
        if not header.startswith("E: intent-filter "):
            continue
        block_lines: list[str] = []
        for sub_indent, sub_header, sub_attrs in nodes[idx + 1 :]:
            if sub_indent <= indent:
                break
            block_lines.append(sub_header)
            block_lines.extend(sub_attrs)
        block_text = "\n".join(block_lines)
        if re.search(r"aix", block_text, re.IGNORECASE):
            aix_filters_checked += 1
            if "android.intent.category.BROWSABLE" in block_text:
                raise SystemExit(f"Manifest check failed: BROWSABLE found on .aix intent-filter:\n{block_text}")

    # 3. ExtensionInstallService foregroundServiceType includes shortService (0x800)
    service_fg_type: int | None = None
    found_service = False
    for _indent, header, attrs in nodes:
        if not header.startswith("E: service "):
            continue
        joined = "\n".join(attrs)
        if "ExtensionInstallService" in joined:
            found_service = True
            match = re.search(
                r"android:foregroundServiceType\([^)]*\)(?:=\([^)]*\)|=)(0x[0-9a-fA-F]+|\d+)",
                joined,
            )
            if match:
                service_fg_type = int(match.group(1), 0)
            break
    if not found_service or service_fg_type is None or (service_fg_type & 0x800) == 0:
        raise SystemExit(
            f"Manifest check failed: ExtensionInstallService found={found_service}, "
            f"foregroundServiceType={hex(service_fg_type) if service_fg_type is not None else None} "
            "(expected bit 0x800 shortService)"
        )

    return {
        "writeExternalStorageMaxSdkVersion": write_storage_max_sdk,
        "aixIntentFiltersChecked": aix_filters_checked,
        "browsableOnAixFilters": False,
        "extensionInstallServiceForegroundType": f"0x{service_fg_type:08x}",
    }


def verify_dex(apk_path: Path, dexdump_bin: Path, expected_short_sha: str | None) -> dict[str, object]:
    total_classes = 0
    found_classes: set[str] = set()
    ncnn_native_methods = 0
    models_url_found = False
    short_sha_found = expected_short_sha is None
    short_sha_bytes = expected_short_sha.encode("utf-8") if expected_short_sha else b""
    forbidden_hits: list[str] = []

    with tempfile.TemporaryDirectory(prefix="yomitori-dex-") as tmpdir:
        with zipfile.ZipFile(apk_path, "r") as zf:
            dex_names = sorted(
                name for name in zf.namelist() if re.fullmatch(r"classes\d*\.dex", name)
            )
            if not dex_names:
                raise SystemExit("APK contains no classes*.dex entries")

            for dex_name in dex_names:
                dex_bytes = zf.read(dex_name)
                if MODELS_V6_MANIFEST_URL in dex_bytes:
                    models_url_found = True
                if not short_sha_found and short_sha_bytes in dex_bytes:
                    short_sha_found = True
                for marker in FORBIDDEN_DEX_MARKERS:
                    if marker in dex_bytes:
                        label = f"{dex_name}:{marker.decode('utf-8', errors='replace')}"
                        forbidden_hits.append(label)

                dex_file = Path(tmpdir) / dex_name
                dex_file.write_bytes(dex_bytes)

                dump_out = run_cmd([str(dexdump_bin), "-f", str(dex_file)])
                current_class: str | None = None
                for line in dump_out.splitlines():
                    cls_match = re.search(r"Class descriptor\s*:\s*'([^']+)'", line)
                    if cls_match:
                        total_classes += 1
                        current_class = cls_match.group(1)
                        if current_class in REQUIRED_DEX_CLASSES:
                            found_classes.add(current_class)
                        continue
                    if (
                        current_class == "Lli/joye/yakuyomi/engine/NcnnBackend;"
                        and "access" in line
                        and "NATIVE" in line
                    ):
                        ncnn_native_methods += 1

    missing_classes = [cls for cls in REQUIRED_DEX_CLASSES if cls not in found_classes]
    if missing_classes:
        raise SystemExit(f"R8 DEX check failed: missing required classes: {missing_classes}")
    if ncnn_native_methods < 12:
        raise SystemExit(
            f"R8 DEX check failed: NcnnBackend native method count={ncnn_native_methods} (expected >= 12)"
        )
    if not models_url_found:
        raise SystemExit("R8 DEX check failed: models-v6 manifest URL not found in DEX")
    if not short_sha_found:
        raise SystemExit(f"R8 DEX check failed: expected short SHA '{expected_short_sha}' not found in DEX")
    if forbidden_hits:
        raise SystemExit(f"R8 DEX check failed: forbidden private/secret markers found: {forbidden_hits}")

    return {
        "dexFileCount": len(dex_names),
        "dexClassCount": total_classes,
        "ncnnBackendNativeMethodCount": ncnn_native_methods,
        "verifiedClasses": list(REQUIRED_DEX_CLASSES),
        "dexContainsModelsV6ManifestUrl": models_url_found,
        "dexContainsExpectedShortSha": short_sha_found,
        "dexPrivateRepoReferences": len(forbidden_hits),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify a Yomitori ARM64 release APK.")
    parser.add_argument("--apk", required=True, help="Path to the APK file")
    parser.add_argument("--build-tools-dir", help="Explicit Android SDK build-tools directory")
    parser.add_argument("--expected-package", default=DEFAULT_EXPECTED_PACKAGE)
    parser.add_argument("--expected-version-code", required=True, type=int)
    parser.add_argument("--expected-version-name", required=True)
    parser.add_argument("--expected-target-sdk", default=DEFAULT_EXPECTED_TARGET_SDK, type=int)
    parser.add_argument("--expected-cert-sha256")
    parser.add_argument("--expected-short-sha")
    parser.add_argument("--out-json", help="Optional path to write verification JSON summary")
    args = parser.parse_args()

    apk_path = Path(args.apk).resolve()
    if not apk_path.is_file():
        raise SystemExit(f"APK not found: {apk_path}")

    bt_dir = find_build_tools_dir(args.build_tools_dir)
    apksigner = bt_dir / "apksigner"
    zipalign = bt_dir / "zipalign"
    aapt2 = bt_dir / "aapt2"
    dexdump = bt_dir / "dexdump"

    # 1. apksigner verification
    sign_out = run_cmd([str(apksigner), "verify", "--verbose", "--print-certs", str(apk_path)])
    if "Verified using v2 scheme (APK Signature Scheme v2): true" not in sign_out:
        raise SystemExit("apksigner check failed: APK Signature Scheme v2 not verified")
    if "Android Debug" in sign_out:
        raise SystemExit("apksigner check failed: APK is signed with Android Debug certificate")
    cert_match = re.search(
        r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})",
        sign_out,
    )
    if not cert_match:
        raise SystemExit("apksigner check failed: could not parse Signer #1 certificate SHA-256 digest")
    cert_sha256 = cert_match.group(1).lower()
    if args.expected_cert_sha256 and cert_sha256 != args.expected_cert_sha256.strip().lower():
        raise SystemExit(
            f"apksigner check failed: cert SHA-256 {cert_sha256} != expected {args.expected_cert_sha256.lower()}"
        )

    # 2. zipalign 16 KiB check
    run_cmd([str(zipalign), "-c", "-P", "16", "-v", "4", str(apk_path)])

    # 3. aapt2 badging check
    badging = run_cmd([str(aapt2), "dump", "badging", str(apk_path)])
    pkg_match = re.search(
        r"package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']+)'",
        badging,
    )
    if not pkg_match:
        raise SystemExit("aapt2 badging check failed: could not parse package line")
    pkg_name, version_code_str, version_name = pkg_match.groups()
    version_code = int(version_code_str)
    if pkg_name != args.expected_package:
        raise SystemExit(f"Package mismatch: {pkg_name} != {args.expected_package}")
    if version_code != args.expected_version_code:
        raise SystemExit(f"versionCode mismatch: {version_code} != {args.expected_version_code}")
    if version_name != args.expected_version_name:
        raise SystemExit(f"versionName mismatch: {version_name} != {args.expected_version_name}")

    target_match = re.search(r"targetSdkVersion:'(\d+)'", badging)
    target_sdk = int(target_match.group(1)) if target_match else None
    if target_sdk != args.expected_target_sdk:
        raise SystemExit(f"targetSdkVersion mismatch: {target_sdk} != {args.expected_target_sdk}")
    if "application-debuggable" in badging:
        raise SystemExit("APK check failed: application-debuggable is present")

    # 4. AndroidManifest xmltree check
    xmltree = run_cmd([str(aapt2), "dump", "xmltree", str(apk_path), "--file", "AndroidManifest.xml"])
    manifest_summary = verify_manifest(xmltree)

    # 5. Native libraries and bundled .aix assets check
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = zf.namelist()
        so_entries = sorted(
            name for name in names if name.startswith("lib/") and name.endswith(".so")
        )
        bundled_aix_entries = sorted(
            name for name in names if name.startswith("assets/bundled_aix/") and name.endswith(".aix")
        )
    non_arm64 = [name for name in so_entries if not name.startswith("lib/arm64-v8a/")]
    if non_arm64:
        raise SystemExit(f"Native lib check failed: non-arm64 libraries present: {non_arm64}")
    if "lib/arm64-v8a/libyakuyomi_ncnn.so" not in so_entries:
        raise SystemExit("Native lib check failed: lib/arm64-v8a/libyakuyomi_ncnn.so missing")
    if any("libonnxruntime.so" in name for name in so_entries):
        raise SystemExit("Native lib check failed: libonnxruntime.so must not be present")
    forbidden_bundled = sorted(FORBIDDEN_BUNDLED_AIX_ASSETS.intersection(bundled_aix_entries))
    if forbidden_bundled:
        raise SystemExit(f"Bundled .aix check failed: forbidden duplicate assets present: {forbidden_bundled}")
    if bundled_aix_entries != EXPECTED_BUNDLED_AIX_ASSETS:
        raise SystemExit(
            f"Bundled .aix check failed: found {bundled_aix_entries}, expected {EXPECTED_BUNDLED_AIX_ASSETS}"
        )

    # 6. DEX check
    dex_summary = verify_dex(apk_path, dexdump, args.expected_short_sha)

    summary = {
        "apkFile": apk_path.name,
        "apkSize": apk_path.stat().st_size,
        "apkSha256": sha256_file(apk_path),
        "buildToolsDir": str(bt_dir),
        "package": pkg_name,
        "versionCode": version_code,
        "versionName": version_name,
        "targetSdkVersion": target_sdk,
        "nonDebuggable": True,
        "apksignerV2Verified": True,
        "certificateSha256": cert_sha256,
        "zipalign16KiBVerified": True,
        "arm64NativeLibraryCount": len(so_entries),
        "arm64NativeLibraries": so_entries,
        "libyakuyomiNcnnPresent": True,
        "libonnxruntimePresent": False,
        "bundledAixAssetCount": len(bundled_aix_entries),
        "bundledAixAssets": bundled_aix_entries,
        **manifest_summary,
        **dex_summary,
    }

    output = json.dumps(summary, indent=2, ensure_ascii=False)
    print(output)
    if args.out_json:
        out_path = Path(args.out_json)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(output + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
