#!/usr/bin/env python3
"""Root-backed test setup for the administrator's Android test device.

Keeps PocketHelm's test permissions as a device baseline. Reapplies them after
installation because Android/MIUI can remove UID permissions and wakepath rules
when the instrumentation package is uninstalled. Never starts a model session.
"""
import argparse
import json
from pathlib import Path
import re
import shlex
import sqlite3
import subprocess
import time
import xml.etree.ElementTree as ET

APP = "com.gmch.codexremote"
TEST = APP + ".test"
RUNNER = TEST + "/androidx.test.runner.AndroidJUnitRunner"
ROOT = Path(__file__).resolve().parents[2]
WAKE_URI = "content://com.lbe.security.miui.permmgr/StartActivityRuleList"
WAKE_DB = "/data/data/com.lbe.security.miui/databases/wake_path.db"


class Device:
    def __init__(self, serial=None, *, preview=False):
        self.app = APP + (".preview" if preview else "")
        self.test_package = self.app + ".test"
        self.runner = self.test_package + "/androidx.test.runner.AndroidJUnitRunner"
        self.adb = ["adb"] + (["-s", serial] if serial else [])

    def run(self, *args, timeout=60):
        result = subprocess.run(self.adb + list(args), capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise RuntimeError(result.stdout.strip() + "\n" + result.stderr.strip())
        return result.stdout.strip()

    def root(self, command):
        # adb joins shell arguments. Quote the entire su command, including operators.
        return self.run("shell", "su -c " + shlex.quote(command))

    def installed(self, package):
        result = subprocess.run(self.adb + ["shell", "pm", "path", package], capture_output=True, text=True, timeout=30)
        if result.returncode and (result.stdout.strip() or result.stderr.strip()):
            raise RuntimeError(result.stdout.strip() + "\n" + result.stderr.strip())
        return result.returncode == 0 and result.stdout.startswith("package:")

    def setup(self):
        if "uid=0(" not in self.root("id"):
            raise RuntimeError("This test device requires the configured root access")
        if self.run("shell", "am", "get-current-user") != "0":
            raise RuntimeError("This setup supports the administrator's owner-user test device")
        if not self.installed(self.app):
            raise RuntimeError("Install PocketHelm before configuring test permissions")
        # CAMERA is PocketHelm's only dangerous permission (QR pairing). Grant both
        # runtime permission and the UID/package AppOps, which MIUI tracks separately.
        self.root(f"pm grant --user 0 {self.app} android.permission.CAMERA")
        self.root(f"cmd appops set --uid {self.app} CAMERA allow")
        self.root(f"cmd appops set {self.app} CAMERA allow")
        permissions = self.run("shell", "dumpsys", "package", self.app)
        if "android.permission.CAMERA: granted=true" not in permissions:
            raise RuntimeError("Camera runtime permission was not granted")
        if self.run("shell", "getprop", "ro.miui.ui.version.name"):
            # The native provider inserts package-pair rules and refreshes system_server.
            # Its unique pair index makes repeats harmless. Do not edit the live DB.
            for caller, callee in ((self.app, self.test_package), (self.test_package, self.app)):
                result = self.root(f"content insert --user 0 --uri {WAKE_URI} "
                                   f"--bind callerPkgName:s:{caller} --bind calleePkgName:s:{callee} "
                                   "--bind userSettings:i:0")
                if "Error" in result or "Exception" in result:
                    raise RuntimeError("MIUI rejected the test launch rule")
            raw = subprocess.check_output(self.adb + ["exec-out", "su -c " + shlex.quote("cat " + WAKE_DB)], timeout=30)
            with sqlite3.connect(":memory:") as db:
                db.deserialize(raw)
                for caller, callee in ((self.app, self.test_package), (self.test_package, self.app)):
                    rule = db.execute("SELECT userSettings FROM StartActivityRuleList "
                                      "WHERE callerPkgName=? AND calleePkgName=?", (caller, callee)).fetchone()
                    if rule != (0,):
                        raise RuntimeError("Could not verify the MIUI test launch rule")
        # MIUI's install observer can reset background launch after the first write.
        # Set these last and verify the settled modes before starting any activity.
        if self.run("shell", "getprop", "ro.miui.ui.version.name"):
            targets = [(package, op) for package in (self.app, self.test_package)
                       if self.installed(package) for op in ("10021", "10032")]
            for _ in range(5):
                for package, op in targets:
                    self.root(f"cmd appops set {package} {op} allow")
                time.sleep(0.8)
                # Verify the entire set after the last write. A reset can affect
                # the first package while the second is being configured.
                for package, op in targets:
                    actual = self.root(f"cmd appops get {package} {op}")
                    modes = re.findall(r":\s*(allow|ignore|deny|default|foreground|ask)\b", actual)
                    if not modes or any(mode != "allow" for mode in modes):
                        break
                else:
                    break
            else:
                raise RuntimeError(f"Could not verify {package} AppOp {op}: {actual}")
        print("Verified root, camera, background launch and test-package launch permissions", flush=True)

    def install(self):
        apks = (ROOT / "android/app/build/outputs/apk/release/app-release.apk",
                ROOT / "android/app/build/outputs/apk/androidTest/release/app-release-androidTest.apk")
        if not all(path.is_file() for path in apks):
            raise RuntimeError("Build the signed release and release androidTest APKs first")
        packages = (self.app, self.test_package)
        for package, apk in zip(packages, apks):
            metadata = json.loads((apk.parent / "output-metadata.json").read_text())
            if metadata["applicationId"] != package:
                raise RuntimeError(f"Expected {package}. Check --preview and -PpockethelmPreview.")
        for index, apk in enumerate(apks):
            remote = f"/data/local/tmp/pockethelm-device-test-{index}.apk"
            try:
                self.run("push", str(apk), remote)
                if "Success" not in self.root(f"pm install -r -g -t --pkg {packages[index]} {remote}"):
                    raise RuntimeError("Root package installation failed")
            finally:
                self.root("rm -f " + remote)

    def allow_test_dialog(self):
        """Fallback for an OEM update: handle only our exact launch-confirmation dialog."""
        activities = self.run("shell", "dumpsys", "activity", "activities")
        if not re.search(r"(?:topResumedActivity|mResumedActivity|ResumedActivity):?[^\n]*"
                         r"com\.miui\.securitycenter/com\.miui\.wakepath\.ui\.ConfirmStartActivity", activities):
            return False
        path = "/data/local/tmp/pockethelm-test-permission.xml"
        try:
            self.root("uiautomator dump " + path)
            raw = self.root("cat " + path)
            tree = ET.fromstring(raw)
            text = " ".join(node.get("text", "") for node in tree.iter("node"))
            if self.app not in text:
                raise RuntimeError("A launch dialog outside the PocketHelm test scope appeared")
            for node in tree.iter("node"):
                if node.get("text") not in ("始终允许", "允许", "Always allow", "Allow"):
                    continue
                bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
                if bounds:
                    x1, y1, x2, y2 = map(int, bounds.groups())
                    self.root(f"input tap {(x1+x2)//2} {(y1+y2)//2}")
                    print("Handled PocketHelm's OEM test launch confirmation using root", flush=True)
                    return True
            raise RuntimeError("Could not locate the OEM launch permission action")
        finally:
            self.root("rm -f " + path)

    def test(self, classes, output, timeout, fixture_port=None, upgrade=None):
        if not self.installed(self.test_package):
            raise RuntimeError("Install the release androidTest APK first, or use --install")
        output.parent.mkdir(parents=True, exist_ok=True)
        dialogs = 0
        with output.open("w") as log:
            extra = ["-e", "fixturePort", str(fixture_port)] if fixture_port else []
            if upgrade:
                extra.extend(["-e", "fromVersion", upgrade[0], "-e", "toVersion", upgrade[1]])
            process = subprocess.Popen(self.adb + ["shell", "am", "instrument", "-w", "-r", *extra, "-e", "class", classes, self.runner],
                                       stdout=log, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + timeout
            try:
                while process.poll() is None:
                    if time.monotonic() >= deadline:
                        raise TimeoutError("Instrumentation timed out; see the private test log")
                    dialogs += self.allow_test_dialog()
                    time.sleep(1)
                if process.returncode:
                    raise RuntimeError("Instrumentation transport failed")
            finally:
                if process.poll() is None:
                    self.root(f"am force-stop {self.app}")
                    self.root(f"am force-stop {self.test_package}")
                    process.kill()
                    process.wait(timeout=10)
        result = output.read_text()
        passed = re.search(r"OK \((\d+) tests?\)", result)
        if not passed or "FAILURES!!!" in result or "INSTRUMENTATION_FAILED" in result:
            raise RuntimeError("Device tests failed; see " + str(output))
        print(f"PASS: {passed.group(1)} device tests; OEM confirmation dialogs handled: {dialogs}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="Administrator-configured adb device serial")
    parser.add_argument("--preview", action="store_true", help="Target only the PocketHelm 2 preview package")
    parser.add_argument("--install", action="store_true", help="Root-install the existing signed release/test APKs")
    parser.add_argument("--class", dest="classes", help="Instrumentation classes or Class#method, comma-separated")
    parser.add_argument("--fixture-port", type=int, help="Local adb reverse port of the isolated host fixture")
    parser.add_argument("--upgrade", nargs=2, metavar=("FROM", "TO"), help="Versions for StoreUpgradeDeviceTest")
    parser.add_argument("--out", type=Path, default=Path.home() / ".local/state/pockethelm/device-test/instrument.txt")
    parser.add_argument("--timeout", type=int, default=360)
    args = parser.parse_args()
    if args.upgrade and not all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", v) for v in args.upgrade):
        parser.error("Invalid upgrade version")
    device = Device(args.serial, preview=args.preview)
    try:
        if args.install:
            device.install()
            # MIUI can reset the first package while the second package is
            # being configured. Let its install observer finish before setup.
            if device.run("shell", "getprop", "ro.miui.ui.version.name"):
                time.sleep(3)
        device.setup()
        if args.classes:
            device.test(args.classes, args.out, args.timeout, args.fixture_port, args.upgrade)
    finally:
        if args.classes and device.installed(device.test_package):
            device.root(f"pm uninstall {device.test_package}")
            # The OEM removes pair rules at uninstall; retain the baseline and reapply
            # after the next installation as well. Do not restore background ops to ignore.
            device.setup()


if __name__ == "__main__":
    main()
