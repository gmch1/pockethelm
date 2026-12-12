"""Run the Android preview against a temporary Go service with a synthetic Codex engine."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    adb = ["adb", "-s", args.serial, "reverse"]
    with tempfile.TemporaryDirectory(prefix="pockethelm-host-test-") as work:
        port = Path(work, "port")
        binary = Path(work, "fixture")
        subprocess.run(["go", "test", "-c", "-o", binary, "./internal/host"], cwd=ROOT / "server", check=True)
        server = subprocess.Popen([binary, "-test.run=^TestPhoneFixture$", "-test.v"],
                                  env=dict(os.environ, POCKETHELM_UI_FIXTURE=str(port)))
        try:
            deadline = time.monotonic() + 10
            while not port.exists() or not port.stat().st_size:
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Go test fixture failed to start")
                time.sleep(0.05)
            local = int(subprocess.check_output(adb + ["--no-rebind", "tcp:0", "tcp:" + str(int(port.read_text()))]))
            try:
                subprocess.run([sys.executable, ROOT / "scripts/android/device_test.py", "--serial", args.serial,
                                "--preview", "--install", "--class", "com.gmch.codexremote.HostServiceDeviceTest",
                                "--timeout", "70", "--fixture-port", str(local), "--out", args.out], check=True)
                if server.wait(timeout=10):
                    raise RuntimeError("Go fixture did not confirm delivery")
            finally:
                subprocess.run(adb + ["--remove", "tcp:" + str(local)], check=True)
        finally:
            if server.poll() is None:
                server.kill()
            server.wait()


if __name__ == "__main__":
    main()
