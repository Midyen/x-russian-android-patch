"""Build and compatibility checks for the independently loaded translation bundle."""

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from zipfile import ZipFile


PATCH = "Russian post translation"
CLI_SHA256 = {
    "2.3.0": "e0e49525e1fbe1108d6cfd7398d39e0cd489c58a753e63653c1e8f11a0099757",
    "2.5.0": "d64bb96a1a1e831225783787e1fedf5df6e3a61a9022c86d1a542432c97046be",
}
DEFAULT_CLI = "2.5.0"
MPP_RUNTIME = "extensions/xrt-standalone.mpe"
ROOT = Path(__file__).resolve().parents[2]
X_PACKAGE = "com.twitter.android"
# X Corp. has this signer in the original production APKs used in our compatibility checks.
X_SIGNER_SHA256 = "0fd9a0cfb07b65950997b4eaebdc53931392391aa406538a3b04073bc2ce2fe9"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def check_digest(path, digest, what):
    require(re.fullmatch(r"[a-fA-F0-9]{64}", digest), f"Invalid SHA-256 for {what}")
    require(sha256(path) == digest.lower(), f"SHA-256 mismatch for {what}")


def check_https(url):
    parsed = urlsplit(url)
    require(parsed.scheme == "https" and parsed.hostname and not parsed.username,
            "Downloads require an HTTPS URL without embedded credentials")


class HttpsRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        check_https(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def transfer(url, target, label, size_limit, token=None):
    check_https(url)
    request = Request(url, headers={"User-Agent": "XRT-compatibility/1"})
    if token:
        request.add_unredirected_header("Authorization", "Bearer " + token)
    try:
        with build_opener(HttpsRedirect()).open(request, timeout=60) as response:
            total = 0
            while chunk := response.read(64 * 1024):
                total += len(chunk)
                require(total <= size_limit, f"{label} exceeds download size limit")
                target.write(chunk)
    except OSError as error:
        code = getattr(error, "code", None)
        message = f"HTTP {code}" if code else type(error).__name__
        raise ValueError(f"Could not download {label} ({message})") from None


def download(url, digest, path, label):
    temporary = path.with_suffix(path.suffix + ".part")
    try:
        with temporary.open("wb") as target:
            transfer(url, target, label, size_limit=512 * 1024 * 1024)
        check_digest(temporary, digest, label)
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)
    return path


def console(java, cli, arguments, log=None):
    result = subprocess.run(
        [java, "-Xmx2500m", "-jar", str(cli), *map(str, arguments)],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8",
        errors="replace", timeout=480,
    )
    if log is not None:
        log.write_text(result.stdout, encoding="utf-8")
    if result.returncode:
        print("\n".join(result.stdout.splitlines()[-25:]))
        raise ValueError("Morphe command failed")
    return result.stdout


def check_bundle(java, cli, bundle, version):
    with ZipFile(bundle) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate MPP entries")
        require(archive.read("classes.dex").startswith(b"dex\n"), "No Android patcher DEX")
        require([entry for entry in names if entry.endswith(".mpe")] == [MPP_RUNTIME],
                "Unexpected app runtime extension in standalone patch")
        manifest = archive.read("META-INF/MANIFEST.MF").decode("utf-8")
        require(re.search(rf"(?m)^Version: {re.escape(version)}\r?$", manifest),
                "MPP version differs from the requested build version")

    output = console(java, cli, ["list-patches", "--patches", bundle, "--with-descriptions=false"])
    names = re.findall(r"(?m)^Name: (.*?)\r?$", output)
    require(names == [PATCH], f"Expected one standalone patch, found {names}")
    print(f"One public patch, Android loader DEX and unique runtime in {bundle.name}")


def fixture_catalog(args):
    if args.catalog:
        catalog = args.catalog.read_text(encoding="utf-8-sig")
    else:
        url = os.environ.get("XRT_FIXTURE_CATALOG_URL")
        require(url, "Configure XRT_FIXTURE_CATALOG_URL before running the APK matrix")
        with tempfile.TemporaryFile() as document:
            transfer(url, document, "fixture catalog", 128 * 1024, os.environ.get("XRT_FIXTURE_CATALOG_TOKEN"))
            document.seek(0)
            catalog = document.read().decode("utf-8")
    fixtures = json.loads(catalog)
    require(isinstance(fixtures, list) and 2 <= len(fixtures) <= 16,
            "Catalog must contain 2 to 16 different APK fixtures")
    versions = {fixture["version"] for fixture in fixtures}
    require(len(versions) == len(fixtures) and all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.-]{0,40}", v) for v in versions),
            "Every fixture must have a distinct, valid APK version")
    return fixtures


def fixture_file(spec, target, label, local):
    if local and "path" in spec:
        path = Path(spec["path"]).expanduser().resolve()
        check_digest(path, spec["sha256"], label)
        return path
    return download(spec["url"], spec["sha256"], target, label)


def android_sdk_tools():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    require(sdk, "Set ANDROID_HOME to an Android SDK with Build Tools 36.0.0")
    tools = Path(sdk) / "build-tools" / "36.0.0"
    signer = tools / "lib" / "apksigner.jar"
    aapt2 = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    require(signer.is_file() and aapt2.is_file(), "The APK matrix needs apksigner and aapt2 from Build Tools 36.0.0")
    return signer, aapt2


def verify_signer(java, signer, path, label):
    result = subprocess.run([java, "-jar", str(signer), "verify", "--print-certs", str(path)],
                            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60)
    certificates = re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})\s*$", result.stdout)
    require(result.returncode == 0 and certificates == [X_SIGNER_SHA256],
            f"{label} does not verify with the known X APK signing certificate")


def apk_identity(aapt2, apk):
    badging = subprocess.run([str(aapt2), "dump", "badging", str(apk)], capture_output=True,
                            text=True, encoding="utf-8", errors="replace", timeout=60)
    identity = re.search(r"(?m)^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging.stdout)
    require(badging.returncode == 0 and identity, f"Could not read package identity from {apk.name}")
    return identity.groups()


def verify_original(args, sdk_tools, archive, archive_format, version, original):
    signer, aapt2 = sdk_tools
    if archive_format == "apk":
        original = archive
        verify_signer(args.java, signer, original, f"X {version} base APK")
        count = 1
    else:
        with ZipFile(archive) as source:
            apks = [info for info in source.infolist() if info.filename.endswith(".apk")]
            require(apks and len({info.filename for info in apks}) == len(apks)
                    and sum(info.file_size for info in apks) <= 768 * 1024 * 1024,
                    f"X {version}: invalid APK split archive")
            bases = [info for info in apks if info.filename in ("base.apk", f"{X_PACKAGE}.apk")]
            require(len(bases) == 1, f"X {version}: expected one base X APK")
            split = original.with_suffix(".split.apk")
            try:
                for info in apks:
                    extracted = original if info == bases[0] else split
                    with source.open(info) as member, extracted.open("wb") as destination:
                        shutil.copyfileobj(member, destination)
                    verify_signer(args.java, signer, extracted, f"X {version} / {info.filename}")
            finally:
                split.unlink(missing_ok=True)
            count = len(apks)

    package, version_code, version_name = apk_identity(aapt2, original)
    require(package == X_PACKAGE and version_name == version,
            f"The signed base APK does not identify itself as X {version}")
    return original, count, version_code


def apply(args, work, fixture, name, input_apk, selection):
    output = work / (name + ".apk")
    report_file = work / (name + ".json")
    mode_flag = "--bytecode-mode=STRIP_FAST" if args.cli_version == "2.3.0" else "--save-original=OFF"
    output_log = console(args.java, args.cli, [
        "patch", "--unsigned", "--striplibs=arm64-v8a", mode_flag,
        "-t", work / (name + "-scratch"), "-o", output, "-r", report_file,
        *selection, "--", input_apk,
    ], args.reports / (name + ".log"))
    errors = re.findall(r"(?m)^[ \t]*(?:ERROR|SEVERE):[^\r\n]*", output_log)
    require(not errors, f"{name} logged a patch error: {'; '.join(errors[:3])}")
    report = json.loads(report_file.read_text(encoding="utf-8"))
    require(report.get("success") is True and not report.get("failedPatches") and output.is_file(),
            f"{name} reported a patch failure")
    require(report["packageName"] == X_PACKAGE and report["packageVersion"] == fixture["version"],
            f"{name} patched an unexpected app or version")
    steps = report.get("stepResults", [])
    require({step["step"] for step in steps} == {"PATCHING", "REBUILDING"}
            and all(step["success"] is True for step in steps), f"{name} did not complete both stages")
    names = report.get("appliedPatches", [])
    require(all(isinstance(patch, str) for patch in names), f"{name} returned unexpected patch names")
    summary = {
        "version": fixture["version"], "input_format": fixture.get("format", "apkm"),
        "input_sha256": fixture["sha256"].lower(),
        "mode": name, "patches": names, "apk_sha256": sha256(output),
    }
    return output, summary


def apk_payload(path):
    # ZIP timestamps, compression and v1 signing metadata do not change app contents.
    with ZipFile(path) as archive:
        return {entry.filename: (entry.file_size, entry.CRC) for entry in archive.infolist()
                if not entry.is_dir() and not entry.filename.startswith("META-INF/")}


def audit(args, original, apk, control=None):
    inputs = [str(original), str(apk)]
    if control is not None:
        inputs.append(str(control))
    subprocess.run([args.java, "-Xmx2500m", "-cp", str(args.cli), str(args.audit), *inputs],
                   check=True, timeout=120)


def compatibility_matrix(args):
    check_bundle(args.java, args.cli, args.bundle, args.version)
    fixtures = fixture_catalog(args)
    sdk_tools = android_sdk_tools()
    args.reports.mkdir(parents=True, exist_ok=True)
    results = []
    with tempfile.TemporaryDirectory(prefix="xrt-private-fixtures-") as temporary:
        work = Path(temporary)
        for index, fixture in enumerate(fixtures):
            label = f"fixture {fixture['version']}"
            archive_format = fixture.get("format", "apkm")
            require(archive_format in ("apk", "apkm", "xapk"), f"{label}: expected an APK, APKM or XAPK fixture")
            input_apk = fixture_file(fixture, work / f"x-{index}.{archive_format}", label, bool(args.catalog))
            require(input_apk.suffix.lower() == f".{archive_format}", f"{label}: archive filename does not match its format")
            prefix = fixture["version"]
            original, count, version_code = verify_original(
                args, sdk_tools, input_apk, archive_format, prefix, work / f"base-{index}.apk"
            )
            print(f"Verified X signature on {count} original APKs for {prefix}")
            print(f"Checking {label} alone")
            solo, summary = apply(args, work, fixture, prefix + "-solo", input_apk,
                                  ["--exclusive", "-p", args.bundle, "-e", PATCH])
            require(summary["patches"] == [PATCH], f"{label}: standalone bundle applied unexpected patches")
            summary["verified_apk_signatures"] = count
            audit(args, original, solo)
            results.append(summary)
            for number, combination in enumerate(fixture.get("combinations", [])):
                name = f"{prefix}-combined-{number + 1}"
                sources = combination["sources"]
                require(sources, f"{name} needs at least one other bundle")
                selection = ["--exclusive"] if combination.get("exclusive") else []
                for source_index, source in enumerate(sources):
                    patch_file = fixture_file(source, work / f"{name}-{source_index}.mpp", name, bool(args.catalog))
                    selection.extend(["-p", patch_file])
                    for disabled in source.get("disable", []):
                        selection.extend(["-d", disabled])
                    for enabled in source.get("enable", []):
                        selection.extend(["-e", enabled])
                control, baseline = apply(args, work, fixture, name + "-control", input_apk, selection)
                require(baseline["patches"] and PATCH not in baseline["patches"], f"{name} has no independent control patches")
                apk, summary = apply(args, work, fixture, name, input_apk,
                                     [*selection, "-p", args.bundle, "-e", PATCH])
                require(Counter(summary["patches"]) == Counter([*baseline["patches"], PATCH]),
                        f"{name} changed the selected patches of another source")
                require(apk_payload(solo) != apk_payload(apk),
                        f"{name} matches the translator-only APK payload; another source made no changes")
                if combination.get("verify_version_code_change"):
                    aapt2 = sdk_tools[1]
                    _, control_code, _ = apk_identity(aapt2, control)
                    _, combined_code, _ = apk_identity(aapt2, apk)
                    require(control_code != version_code and control_code == combined_code,
                            f"{name} did not retain the other source's manifest versionCode change")
                    summary["manifest_version_codes"] = {
                        "original": int(version_code), "control": int(control_code), "combined": int(combined_code),
                    }
                audit(args, original, apk, control)
                summary["verified_apk_signatures"] = count
                summary["other_bundles_sha256"] = [source["sha256"].lower() for source in sources]
                summary["other_source_changed_apk_payload"] = True
                results.append(summary)
    require(any("-combined-" in row["mode"] for row in results), "No combined-source test in the fixture catalog")
    report = {"patch_version": args.version, "bundle_sha256": sha256(args.bundle), "original_signer_sha256": X_SIGNER_SHA256,
              "morphe_desktop": args.cli_version, "static_artifact_validation": True, "results": results}
    (args.reports / "compatibility.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"Patched and inspected {len(fixtures)} X versions and {len(results)} selections")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("fetch-cli", "bundle", "matrix"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--cli", type=Path, required=True)
    parser.add_argument("--cli-version", choices=CLI_SHA256, default=DEFAULT_CLI)
    parser.add_argument("--bundle", type=Path)
    parser.add_argument("--version", default="1.0.2")
    parser.add_argument("--catalog", type=Path, help="Local fixture list; allows local files")
    parser.add_argument("--reports", type=Path, default=ROOT / "build" / "compatibility")
    parser.add_argument("--audit", type=Path, default=ROOT / "tests" / "PatchedApkAudit.java")
    args = parser.parse_args()
    try:
        cli_label = "Morphe Desktop " + args.cli_version
        cli_digest = CLI_SHA256[args.cli_version]
        if args.command == "fetch-cli":
            args.cli.parent.mkdir(parents=True, exist_ok=True)
            if not args.cli.is_file():
                cli_url = (f"https://github.com/MorpheApp/morphe-desktop/releases/download/v{args.cli_version}/"
                           f"morphe-desktop-{args.cli_version}-all.jar")
                download(cli_url, cli_digest, args.cli, cli_label)
            check_digest(args.cli, cli_digest, cli_label)
            return
        require(args.bundle and args.bundle.is_file(), "Provide the built Android MPP via --bundle")
        check_digest(args.cli, cli_digest, cli_label)
        if args.command == "bundle":
            check_bundle(args.java, args.cli, args.bundle, args.version)
        else:
            require(args.audit.is_file(), "Missing emitted-APK audit")
            compatibility_matrix(args)
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Compatibility check failed: {error}\n")


if __name__ == "__main__":
    main()
