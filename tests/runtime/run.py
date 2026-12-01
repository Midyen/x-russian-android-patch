"""Run the translator's JVM regressions without an Android device or an account."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.request import urlopen


REPO = Path(__file__).resolve().parents[2]
RUNTIME_SOURCE = REPO / "extension/src/main/java"
TEST_SOURCE = Path(__file__).resolve().parent / "src"
JSON_URL = "https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar"
JSON_SHA256 = "3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796"


def java(name):
    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        return name
    return str(Path(java_home) / "bin" / (name + (".exe" if os.name == "nt" else "")))


def dependency(path, scratch):
    if path is None:
        path = scratch / "json-20250517.jar"
        with urlopen(JSON_URL, timeout=30) as response:
            path.write_bytes(response.read(256 * 1024))
    if hashlib.sha256(path.read_bytes()).hexdigest() != JSON_SHA256:
        raise ValueError(f"Unexpected org.json dependency hash in {path}")
    return path


def classpath(*paths):
    return os.pathsep.join(str(path) for path in paths)


def verify_launcher(production):
    classes = ["app.xrussian.translator.LauncherActivity", "app.xrussian.translator.AuthKeepAlive"]
    bytecode = [subprocess.check_output([java("javap"), "-classpath", str(production), "-p", "-c", name], text=True)
                for name in classes]
    intent_calls = re.findall(r"// Method android/content/Intent\.([^:]+):", bytecode[0])
    if intent_calls != ["getAction"] or "String android.intent.action.MAIN" not in bytecode[0]:
        raise AssertionError("Exported launcher should read only ACTION_MAIN, ignoring Intent data and extras")
    service_code = bytecode[1]
    if ("class app/xrussian/translator/LauncherActivity" not in service_code
            or "Method android/app/PendingIntent.getActivity:" not in service_code
            or "int 201326592" not in service_code
            or "getLaunchIntentForPackage" in service_code):
        raise AssertionError("Auth notification must return directly to the settings with an immutable PendingIntent")
    print("PASS: exported settings intent and explicit immutable OAuth notification return", flush=True)


def run(android_jar, json_jar, production):
    if not android_jar.is_file():
        raise FileNotFoundError(f"Install Android platform 36 or pass --android-jar: {android_jar}")
    with tempfile.TemporaryDirectory(prefix="xrt-jvm-") as temporary:
        scratch = Path(temporary)
        json_jar = dependency(json_jar, scratch)
        if production is None:
            production = scratch / "production"
            production.mkdir()
            subprocess.run([java("javac"), "--release", "11", "-encoding", "UTF-8", "-cp", str(android_jar),
                            "-d", str(production), *map(str, sorted(RUNTIME_SOURCE.rglob("*.java")))], check=True)
        classes = scratch / "tests"
        classes.mkdir()
        compile_cp = classpath(production, json_jar, android_jar)
        subprocess.run([java("javac"), "--release", "11", "-encoding", "UTF-8", "-cp", compile_cp,
                        "-d", str(classes), *map(str, sorted(TEST_SOURCE.rglob("*.java")))], check=True)
        verify_launcher(production)
        for name in ("TranslationRegression", "AndroidLoginRegression"):
            subprocess.run([java("java"), "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={scratch}",
                            f"-Dxrt.production.classPath={production}", "-cp", classpath(compile_cp, classes),
                            f"app.xrussian.translator.{name}"], cwd=scratch, check=True, timeout=180)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "."
    parser.add_argument("--android-jar", type=Path, default=Path(sdk) / "platforms/android-36/android.jar")
    parser.add_argument("--json-jar", type=Path, help="Use the pinned org.json JAR from local storage")
    parser.add_argument("--production", type=Path, help="Test compiled extension classes instead of rebuilding them")
    args = parser.parse_args()
    run(args.android_jar.resolve(), args.json_jar.resolve() if args.json_jar else None,
        args.production.resolve() if args.production else None)
