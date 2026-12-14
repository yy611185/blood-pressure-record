"""Compare installed Release builds on a disposable Android benchmark device."""
import argparse
import hashlib
import json
import re
import statistics
import subprocess
import time
import zipfile
from pathlib import Path

PACKAGE = "com.yang.bloodpressure"
ACTIVITY = PACKAGE + "/com.example.bloodpressurerecord.MainActivity"


def inspect_apk(path):
    with zipfile.ZipFile(path) as apk:
        entries = apk.infolist()
        if any(e.filename.startswith("org/apache/poi/") for e in entries):
            raise ValueError("Unexpected Apache POI resources in Release")
        profile = apk.getinfo("assets/dexopt/baseline.prof")
        if not profile.file_size:
            raise ValueError("Empty baseline profile")
        return dict(apk_bytes=path.stat().st_size, profile_bytes=profile.file_size,
                    dex_bytes=sum(e.file_size for e in entries if e.filename.endswith(".dex")),
                    resources_bytes=apk.getinfo("resources.arsc").file_size)


def check_profiles(directory):
    startup = (directory / "startup-prof.txt").read_text(encoding="utf-8")
    baseline = (directory / "baseline-prof.txt").read_text(encoding="utf-8")
    for name in ("MainActivity", "AddMeasurementScreenKt", "HistoryScreenKt", "TrendScreenKt"):
        rules = startup if name == "MainActivity" else baseline
        if not re.search(r"Lcom/example/bloodpressurerecord/(?:\w+/)*" + name + ";", rules):
            raise ValueError(f"Missing profile coverage for {name}")


def measure(serial, runs, path):
    def shell(*args):
        return subprocess.check_output(["adb", "-s", serial, "shell", *args],
                                       text=True, timeout=40)

    def pss():
        dump = shell("dumpsys", "meminfo", PACKAGE)
        return int(re.search(r"TOTAL(?: PSS:)?\s+(\d+)", dump)[1])

    installed = shell("pm", "path", PACKAGE).strip().splitlines()
    if len(installed) != 1 or not installed[0].startswith("package:"):
        raise ValueError("Expected one installed APK")
    digest = shell("sha256sum", installed[0][8:]).split()[0]
    if digest != hashlib.sha256(path.read_bytes()).hexdigest():
        raise ValueError("Installed APK differs from input")
    samples = []
    for _ in range(runs):
        shell("am", "force-stop", PACKAGE)
        result = shell("am", "start", "-W", "-n", ACTIVITY)
        if ("Status: ok" not in result or "Warning:" in result or
                ("LaunchState:" in result and "LaunchState: COLD" not in result)):
            raise RuntimeError(result)
        samples.append(int(re.search(r"TotalTime:\s*(\d+)", result)[1]))
        time.sleep(3)
    foreground = pss()
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(10)
    return dict(device=shell("getprop", "ro.build.fingerprint").strip(),
                samples_ms=samples, median_ms=statistics.median(samples),
                foreground_kib=foreground, background_kib=pss())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--serial", help="Force-stop and launch the installed app on this test device")
    parser.add_argument("--runs", type=int, default=10)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--profiles", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    data = inspect_apk(args.apk)
    if args.profiles:
        check_profiles(args.profiles)
    if args.serial:
        if args.runs < 1:
            parser.error("runs must be positive")
        data.update(measure(args.serial, args.runs, args.apk))
    report = json.dumps(data, indent=2)
    print(report)
    if args.baseline and args.output and args.baseline.resolve() == args.output.resolve():
        parser.error("Use a separate output path to preserve the baseline")
    if args.output:
        args.output.write_text(report + "\n", encoding="utf-8")
    if args.baseline:
        old = json.loads(args.baseline.read_text(encoding="utf-8"))
        if old.get("device") != data.get("device"):
            parser.error("Different device builds or measurement modes")
        for key, ratio in [("apk_bytes", 1.02), ("median_ms", 1.15)]:
            if key in data and data[key] > old[key] * ratio:
                raise SystemExit(f"Regression: {key} {old[key]} -> {data[key]}")


if __name__ == "__main__":
    main()
