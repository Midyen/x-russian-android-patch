"""Prepare private X fixtures using Aptoide's public app and split download API."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
from urllib.parse import urlsplit
from zipfile import ZipFile, ZipInfo

from check import X_PACKAGE, require, sha256, transfer


API = "https://ws75.aptoide.com/api/7"
STORE = "store_name=apps"
STABLE = "not_apk_tags=alpha,beta/use_qa_index=true"
MAX_APK_BYTES = 512 * 1024 * 1024
MORPHE_PLAY_STORE_UPDATES = {
    "url": "https://github.com/MorpheApp/morphe-patches/releases/download/v2.4.0/patches-2.4.0.mpp",
    "sha256": "880d559a3a09846d729b6801638c84a7de446918198d590fa557b68c27a17cd2",
    "enable": ["Disable Play Store updates"],
}


def get_json(path):
    document = io.BytesIO()
    transfer(f"{API}/{path}", document, "Aptoide metadata", 1024 * 1024)
    payload = json.loads(document.getvalue())
    require(payload["info"]["status"] == "OK", "Aptoide did not return valid X release metadata")
    return payload


def release_identity(record):
    file = record["file"]
    version = file["vername"]
    require(record["package"] == X_PACKAGE and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]{0,40}", version),
            "Aptoide returned an unexpected app or version")
    require(type(record["id"]) is int and record["id"] > 0 and type(file["vercode"]) is int and file["vercode"] > 0,
            "Aptoide returned an invalid release identifier")
    return record["id"], version, file["vercode"]


def stable(record):
    file = record["file"]
    return not re.search(r"(?i)alpha|beta|(?:^|[-.])(?:dev|rc)\b", file["vername"]) and not (
        {str(tag).lower() for tag in file.get("tags", [])} & {"alpha", "beta", "testing"}
    )


def latest_releases():
    response = get_json(f"app/get/{STORE}/package_name={X_PACKAGE}/aab=1/{STABLE}")["nodes"]
    latest = response["meta"]["data"]
    candidates = [latest, *response["versions"]["list"]]
    previous = {}
    for candidate in candidates:
        _, version, code = release_identity(candidate)
        if stable(candidate) and (version not in previous or code > previous[version]["file"]["vercode"]):
            previous[version] = candidate
    newest = sorted(previous.values(), key=lambda record: record["file"]["vercode"], reverse=True)[:2]
    require(len(newest) == 2, "Aptoide returned fewer than two distinct stable X versions")
    for candidate in newest:
        app_id, version, code = release_identity(candidate)
        if candidate is latest:
            yield latest
            continue
        pinned = get_json(f"app/get/{STORE}/app_id={app_id}/aab=1")["nodes"]["meta"]["data"]
        require(release_identity(pinned) == (app_id, version, code) and stable(pinned),
                f"Aptoide changed the selected build for X {version}")
        yield pinned


def select_splits(items, required):
    """Use a single arm64-v8a ABI, one display density, and English when available."""
    groups = {kind: [item for item in items if item["type"] == kind] for kind in ("ABI", "DENSITY", "LOCALE")}
    require(set(required) <= groups.keys() and all(item["type"] in groups for item in items),
            "Aptoide declared an unsupported configuration split type")
    require(not groups["ABI"] or any(item["name"].endswith(".arm64_v8a") for item in groups["ABI"]),
            "X has no ARM64 split in the Aptoide response")
    chosen = []
    for kind, choices in groups.items():
        if kind == "ABI":
            choices = [item for item in choices if item["name"].endswith(".arm64_v8a")]
        elif kind == "LOCALE":
            choices = [item for item in choices if item["name"].endswith(".en")]
        require(kind not in required or choices, f"X is missing a required {kind} split")
        if choices:
            selected = min(choices, key=lambda item: (not item["name"].endswith(".mdpi"), item["name"]))
            chosen.append(selected)
    return chosen


def file_path(item):
    for key in ("path", "path_alt"):
        value = item.get(key, "")
        parsed = urlsplit(value)
        if parsed.scheme == "https" and parsed.hostname == "pool.apk.aptoide.com" and parsed.path.endswith(".apk"):
            return value
    raise ValueError("Aptoide did not return a public HTTPS APK download")


def get_apk(item, destination):
    size = item["filesize"]
    md5 = item["md5sum"]
    require(type(size) is int and 0 < size <= MAX_APK_BYTES and re.fullmatch(r"[0-9a-f]{32}", md5),
            "Aptoide returned invalid APK size or transport checksum")
    with destination.open("wb") as target:
        transfer(file_path(item), target, destination.name, size)
    require(destination.stat().st_size == size, f"Truncated APK: {destination.name}")
    # This checksum detects a changed CDN payload. check.py independently verifies the X signature.
    with destination.open("rb") as source:
        require(hashlib.file_digest(source, "md5").hexdigest() == md5,
                f"Aptoide checksum mismatch for {destination.name}")


def store_apk(archive, name, path):
    with path.open("rb") as source, archive.open(ZipInfo(name), "w") as entry:
        shutil.copyfileobj(source, entry)


def prepare_archive(record, work):
    app_id, version, code = release_identity(record)
    print(f"Fetching signed APKs for X {version} from Aptoide")
    base = work / f"{version}.apk"
    get_apk(record["file"], base)
    bundle = record["aab"]
    if not bundle:
        return base

    parts = select_splits(bundle["splits"], bundle["required_split_types"])
    modules = get_json(f"app/getDynamicSplits/{STORE}/app_id={app_id}")["list"]
    for module in modules:
        if "INSTALL_TIME" in module["delivery_types"]:
            parts.append(module)
            parts.extend(select_splits(module.get("splits", []), module.get("required_split_types", [])))
    parts.sort(key=lambda item: item["name"])
    names = [item["name"] for item in parts]
    require(len(names) <= 32 and len(names) == len(set(names))
            and all(re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", name) and not name.startswith(".") for name in names),
            "Aptoide returned invalid split names")
    entries = [{"file": f"{X_PACKAGE}.apk", "id": "base"}]
    archive_path = work / f"{version}.xapk"
    scratch = work / "split.apk"
    with ZipFile(archive_path, "w") as archive:
        store_apk(archive, entries[0]["file"], base)
        for item, name in zip(parts, names):
            get_apk(item, scratch)
            entries.append({"file": f"{name}.apk", "id": name})
            store_apk(archive, entries[-1]["file"], scratch)
        archive.writestr(ZipInfo("manifest.json"), json.dumps({
            "xapk_version": 2, "name": "X", "package_name": X_PACKAGE,
            "version_name": version, "version_code": str(code), "split_apks": entries, "split_configs": names,
        }))
    scratch.unlink(missing_ok=True)
    base.unlink()
    return archive_path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True, type=Path, help="Private runner directory for APKs and catalog")
    args = parser.parse_args()
    try:
        work = args.directory.resolve()
        work.mkdir(parents=True, exist_ok=True)
        fixtures = []
        for index, record in enumerate(latest_releases()):
            archive = prepare_archive(record, work)
            fixture = {"version": record["file"]["vername"], "format": archive.suffix[1:],
                       "path": str(archive), "sha256": sha256(archive)}
            if index == 0:
                fixture["combinations"] = [{
                    "sources": [MORPHE_PLAY_STORE_UPDATES],
                    "exclusive": True,
                    "verify_version_code_change": True,
                }]
            fixtures.append(fixture)
        (work / "catalog.json").write_text(json.dumps(fixtures, indent=2) + "\n", encoding="utf-8")
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.exit(1, f"Could not prepare public X fixtures: {error}\n")


if __name__ == "__main__":
    main()
