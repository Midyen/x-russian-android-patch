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


def apply(args, work, fixture, name, input_apk, selection):
    output = work / (name + ".apk")
    report_file = work / (name + ".json")
    mode_flag = "--bytecode-mode=STRIP_FAST" if args.cli_version == "2.3.0" else "--save-original=OFF"
    console(args.java, args.cli, [
        "patch", "--unsigned", "--striplibs=arm64-v8a", mode_flag,
        "-t", work / (name + "-scratch"), "-o", output, "-r", report_file,
        *selection, "--", input_apk,
    ], args.reports / (name + ".log"))
    report = json.loads(report_file.read_text(encoding="utf-8"))
    require(report.get("success") is True and not report.get("failedPatches") and output.is_file(),
            f"{name} reported a patch failure")
    require(report["packageName"] == "com.twitter.android" and report["packageVersion"] == fixture["version"],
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


def audit(args, original, apk, control=None):
    inputs = [str(original), str(apk)]
    if control is not None:
        inputs.append(str(control))
    subprocess.run([args.java, "-Xmx2500m", "-cp", str(args.cli), str(args.audit), *inputs],
                   check=True, timeout=120)


def compatibility_matrix(args):
    check_bundle(args.java, args.cli, args.bundle, args.version)
    fixtures = fixture_catalog(args)
    args.reports.mkdir(parents=True, exist_ok=True)
    results = []
    with tempfile.TemporaryDirectory(prefix="xrt-private-fixtures-") as temporary:
        work = Path(temporary)
        for index, fixture in enumerate(fixtures):
            label = f"fixture {fixture['version']}"
            archive_format = fixture.get("format", "apkm")
            require(archive_format in ("apkm", "xapk"), f"{label}: expected an APKM or XAPK fixture")
            input_apk = fixture_file(fixture, work / f"x-{index}.{archive_format}", label, bool(args.catalog))
            require(input_apk.suffix.lower() == f".{archive_format}", f"{label}: archive filename does not match its format")
            original = work / f"base-{index}.apk"
            with ZipFile(input_apk) as archive:
                candidates = [info for info in archive.infolist() if info.filename in ("base.apk", "com.twitter.android.apk")]
                require(len(candidates) == 1, f"{label}: expected one base X APK")
                info = candidates[0]
                require(info.file_size < 512 * 1024 * 1024, "APK fixture base is too large")
                with archive.open(info) as source, original.open("wb") as destination:
                    shutil.copyfileobj(source, destination)
            prefix = fixture["version"]
            print(f"Checking {label} alone")
            solo, summary = apply(args, work, fixture, prefix + "-solo", input_apk,
                                  ["--exclusive", "-p", args.bundle, "-e", PATCH])
            require(summary["patches"] == [PATCH], f"{label}: standalone bundle applied unexpected patches")
            audit(args, original, solo)
            results.append(summary)
            for number, combination in enumerate(fixture.get("combinations", [])):
                name = f"{prefix}-combined-{number + 1}"
                sources = combination["sources"]
                require(sources, f"{name} needs at least one other bundle")
                selection = []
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
                audit(args, original, apk, control)
                summary["other_bundles_sha256"] = [source["sha256"].lower() for source in sources]
                results.append(summary)
    require(any("-combined-" in row["mode"] for row in results), "No combined-source test in the fixture catalog")
    report = {"patch_version": args.version, "bundle_sha256": sha256(args.bundle),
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
    parser.add_argument("--version", default="1.0.0")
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
