import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from install import (DSH_ROUTE, MANAGED_MARKER, launcher_script,
    profile_patch, validate_endpoints, write_patch)
from pairing.dispatcher import dispatcher


class LauncherTests(unittest.TestCase):
    def test_launcher_injects_node_dir_and_execs_absolute_dsh(self):
        body = launcher_script('/opt/node tools/bin/dsh')
        self.assertIn("export PATH='/opt/node tools/bin':$PATH", body)
        self.assertIn("exec '/opt/node tools/bin/dsh' --profile acp", body)
        self.assertTrue(body.startswith('#!/bin/bash\n'))

    def test_shared_host_opt_in_survives_launcher_refresh_and_can_be_disabled(self):
        from unittest.mock import patch
        from install import install, LAUNCHER_RELATIVE
        with tempfile.TemporaryDirectory() as folder:
            home = Path(folder) / 'private home'
            launcher = home / LAUNCHER_RELATIVE
            config = {'dsh': {'binary': '/bin/true', 'provider': 'test', 'model': 'test'},
                      'engineEndpoints': {DSH_ROUTE: [str(launcher)]}}
            with patch('install.Path.home', return_value=home):
                install(config, shared_host=True, launcher_only=True)
                enabled = launcher.read_text()
                self.assertIn('shared_host.py', enabled)
                self.assertTrue(launcher.with_name('shared_host.py').exists())
                install(config, launcher_only=True)
                self.assertEqual(launcher.read_text(), enabled)
                install(config, shared_host=False, launcher_only=True)
                self.assertNotIn('shared_host.py', launcher.read_text())
                self.assertFalse((home / '.dsh').exists())

    def test_plain_path_is_not_quoted(self):
        body = launcher_script('/usr/bin/dsh')
        self.assertIn('export PATH=/usr/bin:$PATH', body)
        self.assertIn('exec /usr/bin/dsh --profile acp', body)

    def test_launcher_exports_selected_home_even_with_wrong_inherited_value(self):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            binary = root / 'fake dsh'
            binary.write_text('#!/bin/sh\nprintf "%s\\n" "$DSH_HOME"\n')
            binary.chmod(0o700)
            for home in [root / 'custom data', Path.home() / '.dsh']:
                script = root / 'entry'
                script.write_text(launcher_script(binary, home))
                script.chmod(0o700)
                result = subprocess.check_output([str(script)], env={**os.environ, 'DSH_HOME': '/wrong'}, text=True)
                self.assertEqual(result.strip(), str(home))


    def test_install_and_launcher_use_the_same_custom_profile(self):
        from unittest.mock import patch
        from install import install
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            home = root / 'home'
            home.mkdir()
            custom = root / 'custom data'
            (custom / 'profiles/acp').mkdir(parents=True)
            binary = root / 'dsh'
            binary.write_text('#!/bin/sh\nprintf "%s\\n" "$DSH_HOME"\n')
            binary.chmod(0o700)
            launcher = home / '.local/share/pockethelm/dsh/acp-entry'
            config = {'dsh': {'binary': str(binary), 'provider': 'deepseek-official',
                'model': 'test-model', 'dshHome': str(custom)},
                'engineEndpoints': {DSH_ROUTE: [str(launcher)]},
                'codexBinary': '/bin/true', 'proxyPath': str(root / 'dispatcher')}
            with patch('install.Path.home', return_value=home):
                install(config)
            self.assertIn('model: test-model', (custom / 'profiles/acp/cordis.patch.yml').read_text())
            result = subprocess.check_output([str(launcher)], env={**os.environ, 'DSH_HOME': '/wrong'}, text=True)
            self.assertEqual(result.strip(), str(custom))



class ProfilePatchTests(unittest.TestCase):
    def test_official_provider_has_no_llm_entry(self):
        text = profile_patch('deepseek-official', 'deepseek-v4-flash')
        self.assertNotIn('llm-pi-ai', text)
        self.assertIn(MANAGED_MARKER, text)
        for field in ('provider: deepseek-official', 'model: deepseek-v4-flash', 'sessionListPageSize: 100'):
            self.assertIn(field, text)

    def test_custom_provider_adds_llm_entry_with_derived_env(self):
        text = profile_patch('qwen-token-plan-cn', 'deepseek-v4.1-flash-1017', page_size=2)
        self.assertIn('apiKeyEnv: QWEN_TOKEN_PLAN_CN_API_KEY', text)
        self.assertIn('provider: qwen-token-plan-cn', text)
        self.assertIn('model: deepseek-v4.1-flash-1017', text)
        self.assertIn('sessionListPageSize: 2', text)
        # acp entry must stay complete even with the llm entry present.
        self.assertIn('id: acp', text)


class WritePatchTests(unittest.TestCase):
    def test_manual_edits_without_marker_are_refused(self):
        with tempfile.TemporaryDirectory() as folder:
            patch = Path(folder) / 'cordis.patch.yml'
            patch.write_text('- id: mine\n  name: custom\n')
            with self.assertRaises(ValueError):
                write_patch(patch, profile_patch('deepseek-official', 'm'))
            self.assertIn('mine', patch.read_text())  # untouched on refusal

    def test_untouched_template_is_replaced(self):
        with tempfile.TemporaryDirectory() as folder:
            patch = Path(folder) / 'cordis.patch.yml'
            patch.write_text('# template comment\n[]\n')
            write_patch(patch, profile_patch('deepseek-official', 'm'))
            self.assertIn(MANAGED_MARKER, patch.read_text())

    def test_managed_patch_is_replaced_and_force_overrides(self):
        with tempfile.TemporaryDirectory() as folder:
            patch = Path(folder) / 'cordis.patch.yml'
            write_patch(patch, profile_patch('deepseek-official', 'old'))
            patch.write_text('manual override without marker\n')
            with self.assertRaises(ValueError):
                write_patch(patch, profile_patch('deepseek-official', 'new'))
            write_patch(patch, profile_patch('deepseek-official', 'new'), force=True)
            self.assertIn('model: new', patch.read_text())


class ValidateEndpointsTests(unittest.TestCase):
    def test_exact_registration_passes(self):
        argv = validate_endpoints({'engineEndpoints': {DSH_ROUTE: ['/x/acp-entry']}}, Path('/x/acp-entry'))
        self.assertEqual(argv, ['/x/acp-entry'])

    def test_missing_or_wrong_registration_names_the_snippet(self):
        for endpoints in (None, {}, {DSH_ROUTE: ['/other/acp-entry']}, {DSH_ROUTE: ['/x/acp-entry', 'extra']}):
            with self.assertRaises(ValueError) as ctx:
                validate_endpoints({'engineEndpoints': endpoints} if endpoints is not None else {}, Path('/x/acp-entry'))
            self.assertIn(DSH_ROUTE, str(ctx.exception))
            self.assertIn('/x/acp-entry', str(ctx.exception))


class DispatcherIntegrationTests(unittest.TestCase):
    def test_dsh_route_executes_registered_launcher_and_unknown_still_64(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            entry = root / 'acp-entry'
            entry.write_text('#!/bin/sh\necho dsh-launcher\n')
            entry.chmod(0o700)
            script = root / 'dispatch'
            script.write_text(dispatcher('/bin/true', {DSH_ROUTE: [str(entry)]}))
            script.chmod(0o700)
            ok = subprocess.run([str(script)], env={**os.environ, 'SSH_ORIGINAL_COMMAND': DSH_ROUTE},
                text=True, capture_output=True)
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertEqual(ok.stdout.strip(), 'dsh-launcher')
            legacy = subprocess.run([str(script)], env={**os.environ, 'SSH_ORIGINAL_COMMAND': ''},
                text=True, capture_output=True)
            self.assertEqual(legacy.returncode, 0)  # falls through to codex proxy stub
            unknown = subprocess.run([str(script)], env={**os.environ, 'SSH_ORIGINAL_COMMAND': 'pockethelm-bogus-v1'},
                text=True, capture_output=True)
            self.assertEqual(unknown.returncode, 64)


if __name__ == '__main__':
    unittest.main()
