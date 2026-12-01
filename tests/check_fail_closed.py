#!/usr/bin/env python3
"""Exercise a late compatibility failure against a private, original X APKM fixture."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import zipfile
import zlib


ANCHOR = b"Success(timelineType="
MUTANT_ANCHOR = b"Success(timelineType>"
PATCH = "Russian post translation"


def dex_string(data, index, ids):
    position = struct.unpack_from("<I", data, ids + index * 4)[0]
    while data[position] & 0x80:
        position += 1
    position += 1
    return position, data[position:data.index(0, position)]


def change_anchor(data):
    needle = ANCHOR + b"\x00"
    if needle not in data:
        return data, 0
    if data[:4] != b"dex\n":
        raise ValueError("A fixture DEX with the matcher anchor has an invalid header")
    count, ids = struct.unpack_from("<II", data, 56)
    output = bytearray(data)
    matches = 0
    for index in range(count):
        position, value = dex_string(data, index, ids)
        if value != ANCHOR:
            continue
        if index and dex_string(data, index - 1, ids)[1] >= MUTANT_ANCHOR:
            raise ValueError("Mutant anchor would invalidate the DEX string table order")
        if index + 1 < count and dex_string(data, index + 1, ids)[1] <= MUTANT_ANCHOR:
            raise ValueError("Mutant anchor would invalidate the DEX string table order")
        output[position:position + len(ANCHOR)] = MUTANT_ANCHOR
        matches += 1
    if matches:
        output[12:32] = hashlib.sha1(output[32:]).digest()
        struct.pack_into("<I", output, 8, zlib.adler32(output[12:]))
    return output, matches


def make_fixture(original, mutant):
    changed = 0
    with zipfile.ZipFile(original) as original_bundle:
        base = original_bundle.read("base.apk")
        buffer = io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(base)) as base_apk, zipfile.ZipFile(buffer, "w") as changed_apk:
            for entry in base_apk.infolist():
                data = base_apk.read(entry)
                if re.fullmatch(r"classes(?:[0-9]+)?\.dex", entry.filename):
                    data, replacements = change_anchor(data)
                    changed += replacements
                changed_apk.writestr(entry, data)
        if changed != 1:
            raise ValueError(f"Expected exactly one late timeline matcher string in this fixture, found {changed}")
        with zipfile.ZipFile(mutant, "w") as output:
            for entry in original_bundle.infolist():
                data = buffer.getvalue() if entry.filename == "base.apk" else original_bundle.read(entry)
                output.writestr(entry, data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path, help="Original X 12.41.0 APKM kept in private storage")
    parser.add_argument("--bundle", required=True, type=Path, help="The current standalone MPP")
    parser.add_argument("--cli", required=True, type=Path, help="Morphe Desktop 2.5.0 jar")
    parser.add_argument("--java", default="java", help="JDK 21 java executable")
    parser.add_argument("--output", type=Path, help="Optional directory for text report and log only")
    args = parser.parse_args()
    audit = Path(__file__).with_name("FailClosedAudit.java").resolve()

    with tempfile.TemporaryDirectory(prefix="xrt-private-negative-") as temporary:
        workspace = Path(temporary)
        fixture = workspace / "mutant.apkm"
        apk = workspace / "continued.apk"
        report_path = workspace / "patch-report.json"
        make_fixture(args.apk, fixture)
        result = subprocess.run([
            args.java, "-Xmx2g", "-jar", str(args.cli.resolve()), "patch", "-p", str(args.bundle.resolve()),
            "--exclusive", "--enable", PATCH, "--unsigned", "--continue-on-error", "--striplibs=arm64-v8a",
            "-o", str(apk), "-t", str(workspace / "patcher"), "-r", str(report_path), "--", str(fixture),
        ], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", timeout=180)
        report = json.loads(report_path.read_text(encoding="utf-8")) if report_path.exists() else {}
        if args.output:
            args.output.mkdir(parents=True, exist_ok=True)
            (args.output / "fail-closed.log").write_text(result.stdout, encoding="utf-8")
            (args.output / "fail-closed.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        failures = report.get("failedPatches", [])
        error = failures[0].get("error", "") if len(failures) == 1 and failures[0].get("name") == PATCH else ""
        if (
            report.get("packageVersion") != "12.41.0-prod.01"
            or report.get("appliedPatches") != []
            or "unsupported translation layout" not in error
            or "Expected one Translation ready timeline snapshot, found 0" not in error
            or not apk.is_file()
        ):
            raise RuntimeError(f"Patch did not fail closed at the intended late resolver:\n{result.stdout}")
        subprocess.run([
            args.java, "-Xmx2g", "-cp", str(args.cli.resolve()), str(audit), str(apk),
        ], check=True, timeout=90)


if __name__ == "__main__":
    main()
