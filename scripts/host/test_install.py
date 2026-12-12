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
