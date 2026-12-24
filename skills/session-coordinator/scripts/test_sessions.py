import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parent / "sessions.py"


class SessionsTest(unittest.TestCase):
    def run_cli(self, state, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--state", str(state), *args],
            capture_output=True,
            text=True,
        )

    def test_bind_get_list_and_replace(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "sessions.json"
            res = self.run_cli(state, "list", "--project", "/workspace/app")
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertEqual(json.loads(res.stdout), [])

            res = self.run_cli(state, "get", "--environment", "249", "--project", "/workspace/app",
                               "--engine", "dsh", "--role", "review")
            self.assertEqual(res.returncode, 3)

            res = self.run_cli(state, "bind", "--environment", "249", "--project", "/workspace/app/",
                               "--engine", "dsh", "--role", "review",
                               "--session", "s-1", "--reason", "initial review", "--model", "deepseek")
            self.assertEqual(res.returncode, 0, res.stderr)

            res = self.run_cli(state, "bind", "--environment", "dev", "--project", "/workspace/app",
                               "--engine", "codex", "--role", "impl",
                               "--session", "c-1", "--reason", "implementation")
            self.assertEqual(res.returncode, 0, res.stderr)

            res = self.run_cli(state, "list", "--project", "/workspace/app")
            self.assertEqual(res.returncode, 0, res.stderr)
            items = json.loads(res.stdout)
            self.assertEqual(len(items), 2)

            res = self.run_cli(state, "list", "--project", "/workspace/app", "--engine", "dsh")
            self.assertEqual(res.returncode, 0, res.stderr)
            items = json.loads(res.stdout)
            self.assertEqual([i["session"] for i in items], ["s-1"])

            res = self.run_cli(state, "bind", "--environment", "249", "--project", "/workspace/app",
                               "--engine", "dsh", "--role", "review",
                               "--session", "s-2", "--reason", "replace", "--replace", "s-1")
            self.assertEqual(res.returncode, 0, res.stderr)
            updated = json.loads(res.stdout)
            self.assertEqual(updated["session"], "s-2")
            self.assertEqual(len(updated["history"]), 1)
            self.assertEqual(updated["history"][0]["session"], "s-1")


if __name__ == "__main__":
    unittest.main()
