#!/usr/bin/env python3
"""Run the ARM64 spatial instrumentation suite on one explicitly connected device."""
import argparse
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import uuid
from datetime import datetime, timezone

PACKAGE = "com.aistudio.mediatool.debug"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
TEST_PREFIX = "com.aistudio.mediatool."
CLASSES = {
    "SofaNativeProbeTest": 2,
    "HrtfTrialNativeTest": 1,
    "HrtfEngineIntegrationTest": 2,
    "HrtfProfileStoreTest": 2,
    "HrtfLibraryDeletionTest": 2,
    "SteamAudioQualityTest": 3,
    "UltraConvolutionIntegrationTest": 5,
    "EnvironmentPropagationTest": 3,
    "SpatialQualityRegressionTest": 14,
    "DiscreteSurroundHrtfTest": 4,
    "EnvironmentRenderBudgetTest": 1,
    "EnvironmentRealtimeOutputTest": 2,
    "EnvironmentDryParityTest": 3,
    "SpatialExportEncodingTest": 1,
    "AudioAnalyzerIntegrationTest": 1,
}


def parse_result(log, returncode, expected):
    """Count actual successful test-end statuses, not starts or arbitrary OK strings."""
    codes = [int(n) for n in re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE:\s*(-?\d+)\s*$", log)]
    finished = codes.count(0)
    invalid = any(n < 0 for n in codes)
    final = re.findall(r"(?m)^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", log)
    success = (returncode == 0 and finished == expected and not invalid and final == ["-1"]
               and not re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|INSTRUMENTATION_ABORTED", log))
    metrics = re.findall(r"(?m)^INSTRUMENTATION_STATUS: spatial_quality=(.*)$", log)
    return {"passed": success, "completed_tests": finished, "expected_tests": expected, "metrics": metrics}


def run(command, timeout=60, check=True):
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
    log = (result.stdout + "\n" + result.stderr).replace("\r\n", "\n")
    if check and result.returncode != 0:
        raise RuntimeError("Command failed: " + " ".join(command[:4]) + "\n" + log)
    return result.returncode, log


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB serial, required when more than one device is connected")
    parser.add_argument("--report", type=pathlib.Path, default=pathlib.Path("spatial-quality-report.json"))
    parser.add_argument("--sofa", type=pathlib.Path, action="append", default=[],
                        help="Optional trusted SOFA on this computer; repeat for additional files")
    parser.add_argument("--require-aaudio", action="store_true", help="Fail if the exact Float32 AAudio stream cannot be tested")
    parser.add_argument("--commit", default="unknown", help="Commit SHA of the installed matching APKs")
    args = parser.parse_args()
    _, devices = run(["adb", "devices"])
    online = [line.split()[0] for line in devices.splitlines() if line.split()[1:2] == ["device"]]
    if args.serial:
        if args.serial not in online:
            raise RuntimeError("Selected device is not authorized/online")
        serial = args.serial
    elif len(online) == 1:
        serial = online[0]
    else:
        raise RuntimeError("Connect exactly one authorized device or use --serial")
    adb = ["adb", "-s", serial]
    _, abi = run(adb + ["shell", "getprop", "ro.product.cpu.abilist"])
    if "arm64-v8a" not in abi:
        raise RuntimeError("ARM64 Android device required; this app does not ship x86 native libraries")
    _, instrumentation = run(adb + ["shell", "pm", "list", "instrumentation"])
    if RUNNER not in instrumentation:
        raise RuntimeError("Install the matching debug app and androidTest APK first")
    _, model = run(adb + ["shell", "getprop", "ro.product.model"])
    _, sdk = run(adb + ["shell", "getprop", "ro.build.version.sdk"])
    report = {"commit": args.commit, "timestamp": datetime.now(timezone.utc).isoformat(),
              "model": model.strip(), "sdk": sdk.strip(), "abi": abi.strip(), "results": [],
              "sofa_fixtures_requested": len(args.sofa),
              "require_aaudio": args.require_aaudio,
              "scope": "ARM instrumentation; no physical listening or sustained realtime performance certification"}

    def execute(cls, expected, extra=(), fixture_sha=None):
        command = adb + ["shell", "am", "instrument", "-w", "-r", "-e", "class", TEST_PREFIX + cls,
                         *extra, RUNNER]
        try:
            rc, log = run(command, timeout=900, check=False)
            result = parse_result(log, rc, expected)
            result["output"] = log
        except subprocess.TimeoutExpired:
            result = {"passed": False, "completed_tests": 0, "expected_tests": expected,
                      "metrics": [], "output": "Instrumentation timed out"}
        result["class"] = cls
        if fixture_sha:
            result["fixture_sha256"] = fixture_sha
        report["results"].append(result)
        print(cls + ": " + ("PASS" if result["passed"] else "FAIL"), flush=True)

    try:
        for cls, count in CLASSES.items():
            extra = ("-e", "requireAAudio", "true") if cls == "EnvironmentRealtimeOutputTest" and args.require_aaudio else ()
            execute(cls, count, extra)
        for local in args.sofa:
            if not local.is_file() or not 1024 <= local.stat().st_size <= 64 * 1024 * 1024:
                raise ValueError("Invalid SOFA fixture size/path: " + str(local))
            digest = hashlib.sha256(local.read_bytes()).hexdigest()
            name = uuid.uuid4().hex + ".sofa"
            staging = "/data/local/tmp/spatial-quality-" + name
            private = "files/spatial_quality/" + name
            try:
                run(adb + ["push", str(local), staging], timeout=180)
                run(adb + ["shell", "chmod", "644", staging])
                run(adb + ["shell", "run-as", PACKAGE, "mkdir", "-p", "files/spatial_quality"])
                run(adb + ["shell", "run-as", PACKAGE, "cp", staging, private])
                execute("HrtfSofaFixtureTest", 1, ("-e", "sofaFixture", name), digest)
            finally:
                run(adb + ["shell", "rm", "-f", staging], check=False)
                run(adb + ["shell", "run-as", PACKAGE, "rm", "-f", private], check=False)
    finally:
        report["aaudio_tested"] = any(metric.startswith("aaudio_tested=true;")
                                    for item in report["results"] if item["class"] == "EnvironmentRealtimeOutputTest"
                                    for metric in item["metrics"])
        report["passed"] = (len(report["results"]) == len(CLASSES) + len(args.sofa)
                            and all(item["passed"] for item in report["results"])
                            and (not args.require_aaudio or report["aaudio_tested"]))
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        print("Report: " + str(args.report))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RuntimeError, ValueError, OSError, subprocess.TimeoutExpired) as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)
