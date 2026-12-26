import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from pairing.dispatcher import dispatcher, install


class CodexDispatcherTests(unittest.TestCase):
    def test_codex_and_legacy_routes_never_evaluate_phone_command(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            codex = root / 'codex tool'
            codex.write_text('#!/bin/sh\nprintf "codex\\n"\n')
            codex.chmod(0o700)
            script = root / 'dispatch'
            script.write_text(dispatcher(codex))
            script.chmod(0o700)
            for command, expected in [('pockethelm-codex-v1', 'codex'), ('', 'codex'),
                                      ("bash -lc 'ignored'", 'codex')]:
                result = subprocess.run([str(script)], env={**os.environ, 'SSH_ORIGINAL_COMMAND': command}, text=True, capture_output=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), expected)
            marker = root / 'must-not-exist'
            for command in ['pockethelm-zcode-v1', 'pockethelm-missing-v1', f'touch {marker}', f"bash -lc 'touch {marker}'"]:
                result = subprocess.run([str(script)], env={**os.environ, 'SSH_ORIGINAL_COMMAND': command}, text=True, capture_output=True)
                self.assertFalse(marker.exists())
                self.assertEqual(result.returncode, 0 if command.startswith('bash -lc ') else 64)

    def test_redeploy_only_keeps_enabled_codex_host(self):
        with tempfile.TemporaryDirectory() as root, patch.object(Path, "home", return_value=Path(root)):
            base = Path(root)
            cmd = base / ".local/share/pockethelm/host/pockethelmd"
            cmd.parent.mkdir(parents=True)
            cmd.write_text('#!/bin/sh\necho "$1"\n')
            cmd.chmod(0o700)
            retired_web = base / ".local/share/pockethelm/dsh/web-entry"
            retired_web.parent.mkdir(parents=True)
            retired_web.touch()
            proxy = base / "proxy"
            config = {"proxyPath": str(proxy), "codexBinary": "/bin/true",
                      "engineEndpoints": {"pockethelm-dsh-v1": ["/bin/echo", "dsh"]}}
            install(config)
            self.assertNotIn("pockethelm-server-v1", proxy.read_text())
            self.assertNotIn("pockethelm-dsh-web-v1", proxy.read_text())
            (cmd.parent / "enabled").write_text("v1")
            install(config)
            actual = subprocess.check_output([proxy], text=True, env={"SSH_ORIGINAL_COMMAND": "pockethelm-server-v1"})
            self.assertEqual(actual.strip(), "connect")
            self.assertNotIn("pockethelm-dsh-v1", proxy.read_text())

    def test_invalid_host_path_is_rejected(self):
        for path in [Path("relative"), Path("/tmp/bad\npath"), {"other": ["/bin/true"]}]:
            with self.assertRaises(ValueError):
                dispatcher('/bin/true', path)
