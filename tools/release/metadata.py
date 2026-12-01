"""Generate Morphe's repository metadata from a tested release artifact."""

import argparse
import base64
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re


def stable_version(version):
    if not re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", version):
        raise ValueError("A stable release needs a numeric x.y.z version")
    return tuple(map(int, version.split(".")))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--compatibility", type=Path, required=True)
    parser.add_argument("--previous", type=Path)
    parser.add_argument("--key-file", type=Path)
    args = parser.parse_args()
    try:
        if not re.fullmatch(r"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+", args.repository):
            raise ValueError("Pass GitHub OWNER/REPO")
        version = stable_version(args.version)
        if args.bundle.name != f"x-russian-translation-{args.version}.mpp" or not args.bundle.is_file():
            raise ValueError("Bundle filename does not match the release version")
        tested = json.loads(args.compatibility.read_text(encoding="utf-8"))
        results = tested["results"]
        stable = sorted({item["version"] for item in results})
        if (tested["patch_version"] != args.version or not tested["static_artifact_validation"] or len(stable) < 2
                or not any(item.get("other_source_changed_apk_payload") is True
                           and "-combined-" in item["mode"] for item in results)):
            raise ValueError("Publish only after this release version has passed the compatibility matrix")
        public_key = args.key_file.read_text(encoding="utf-8").strip() if args.key_file else ""
        if public_key and len(base64.b64decode(public_key, validate=True)) != 32:
            raise ValueError("Invalid embedded signer public key")
        if not public_key and hashlib.sha256(args.bundle.read_bytes()).hexdigest() != tested["bundle_sha256"]:
            raise ValueError("The published bundle differs from the compatibility-tested bundle")
        if args.previous and args.previous.is_file():
            previous = json.loads(args.previous.read_text(encoding="utf-8"))
            if previous.get("version") and stable_version(previous["version"]) > version:
                raise ValueError("The source already advertises a newer release")
            if previous.get("public_key") and previous["public_key"] != public_key:
                raise ValueError("Publication changes an existing signer; keep the same secret or rotate explicitly")
        metadata = {
            "created_at": datetime.now(timezone.utc).isoformat(timespec="seconds").removesuffix("+00:00"),
            "description": "Один патч перевода X. Проверенные сборки X: " + ", ".join(stable) + ".",
            "download_url": f"https://github.com/{args.repository}/releases/download/v{args.version}/{args.bundle.name}",
            "signature_download_url": "",
            "version": args.version,
        }
        if public_key:
            metadata["public_key"] = public_key
        print(json.dumps(metadata, ensure_ascii=False, indent=2))
    except (ValueError, KeyError, TypeError, OSError) as exc:
        parser.exit(1, f"Release metadata rejected: {exc}\n")


if __name__ == "__main__":
    main()
