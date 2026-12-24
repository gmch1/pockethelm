import os
import subprocess
import unittest
from unittest.mock import patch
from install import user_manager


class UserManagerTest(unittest.TestCase):
    def probe(self, group):
        return subprocess.CompletedProcess([], 0, stdout=group + "\n")

    @patch("install.subprocess.run")
    def test_normal_user_bus(self, run):
        run.return_value = self.probe(f"/user.slice/user-{os.getuid()}.slice/user@{os.getuid()}.service")
        self.assertEqual(user_manager(), ["systemctl", "--user"])
        run.assert_called_once()

    @patch("install.subprocess.run")
    def test_local_account_when_session_bus_is_gone(self, run):
        run.side_effect = [subprocess.CompletedProcess([], 1), self.probe(f"/user@{os.getuid()}.service")]
        manager = user_manager()
        self.assertEqual(manager[:2], ["systemctl", "--user"])
        self.assertTrue(manager[2].endswith("@.host"))

    @patch("install.subprocess.run")
    def test_reject_other_manager(self, run):
        run.return_value = self.probe("/system.slice")
        with self.assertRaises(RuntimeError):
            user_manager()

    def test_install_check_preserves_dsh_web_route(self):
        import tempfile
        from pathlib import Path
        import install as host_install

        with tempfile.TemporaryDirectory() as tmp:
            fake_home = Path(tmp)
            web_entry = fake_home / ".local/share/pockethelm/dsh/web-entry"
            web_entry.parent.mkdir(parents=True)
            web_entry.write_text("#!/bin/bash\n")
            web_entry.chmod(0o700)
            codex_bin = fake_home / "codex"
            codex_bin.write_text("#!/bin/bash\n")
            codex_bin.chmod(0o700)
            captured = {}

            def capture_dispatcher(codex, routes):
                captured["routes"] = dict(routes)
                return "#!/bin/bash\n"

            with patch.object(Path, "home", return_value=fake_home), \
                 patch.object(host_install, "dispatcher", side_effect=capture_dispatcher), \
                 patch.object(host_install.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)):
                host_install.install({"codexBinary": str(codex_bin), "proxyPath": str(fake_home / "proxy")}, check_only=True)

            self.assertIn("pockethelm-server-v1", captured["routes"])
            self.assertEqual(captured["routes"].get("pockethelm-dsh-web-v1"), [str(web_entry)])
