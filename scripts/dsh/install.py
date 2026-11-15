#!/usr/bin/env python3
"""Deploy the dsh ACP engine endpoint on the development host.

Reads the same private deployment config as pair.py. Requires a "dsh" section
(binary/provider/model) and an engineEndpoints registration for
pockethelm-dsh-v1 in that config. Generates a fixed-argv launcher under
~/.local/share/pockethelm/dsh/, initializes and configures the dsh `acp`
profile (user-layer patch carrying a COMPLETE config), then rewrites the
forced-command dispatcher through the existing zcode installer so the Codex
and ZCode routes are preserved alongside the new one.

No daemon restart, no network listener, no credential handling: the acp
profile uses the developer account's existing dsh login under the default
DSH_HOME (~/.dsh). This script never edits the private deployment config; it
validates it and prints the exact snippet the operator must add.
"""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from pairing.config import DEFAULT_CONFIG, load
from pairing.server import atomic

DSH_ROUTE = 'pockethelm-dsh-v1'
MANAGED_MARKER = 'managed-by: pockethelm scripts/dsh/install.py'
LAUNCHER_RELATIVE = '.local/share/pockethelm/dsh/acp-entry'
TEMPLATE_PATCH_BODY = '[]'  # what dsh writes into a fresh profile's user layer


def load_zcode_installer():
    path = Path(__file__).resolve().parents[1] / 'zcode' / 'install.py'
    spec = importlib.util.spec_from_file_location('pockethelm_zcode_install', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def launcher_script(dsh_binary):
    """Fixed-argv launcher body; dsh's node dir must lead PATH for its shebang."""
    dsh_dir = shlex.quote(str(Path(dsh_binary).parent))
    return ('#!/bin/bash\nset -euo pipefail\n'
            f'export PATH={dsh_dir}:$PATH\n'
            f'exec {shlex.quote(str(dsh_binary))} --profile acp\n')


def profile_patch(provider, model, page_size=100):
    """User-layer patch with a COMPLETE acp config; user layers REPLACE, not merge."""
    lines = [f'# {MANAGED_MARKER}']
    if provider != 'deepseek-official':
        lines += [
            '- id: llm-pi-ai',
            '  name: "@deepseek-ai/dsh-llm-pi-ai"',
            '  config:',
            '    providers:',
            f'      {provider}:',
            f'        apiKeyEnv: {provider.upper().replace("-", "_")}_API_KEY',
        ]
    lines += [
        '- id: acp',
        '  name: "@deepseek-ai/dsh-acp"',
        '  config:',
        f'    provider: {provider}',
        f'    model: {model}',
        f'    sessionListPageSize: {page_size}',
    ]
    return '\n'.join(lines) + '\n'


def is_untouched_template(text):
    body = [line.strip() for line in text.splitlines() if line.strip() and not line.strip().startswith('#')]
    return not body or body == [TEMPLATE_PATCH_BODY]


def write_patch(path, text, force=False):
    """Overwrite the user-layer patch only when we own it or it is untouched."""
    if path.exists():
        current = path.read_text()
        if MANAGED_MARKER not in current and not is_untouched_template(current) and not force:
            raise ValueError(f'{path} has manual edits and no {MANAGED_MARKER}; pass --force to overwrite')
    atomic(path, text, 0o600)


def ensure_profile(dsh_binary, dsh_home):
    """Run bare `dsh --profile acp` once so the shipped template materializes."""
    if (dsh_home / 'profiles/acp').is_dir():
        return False
    env = os.environ.copy()
    env['DSH_HOME'] = str(dsh_home)
    result = subprocess.run([str(dsh_binary), '--profile', 'acp'], stdin=subprocess.DEVNULL,
        capture_output=True, text=True, timeout=120, env=env)
    if result.returncode != 0:
        raise RuntimeError(f'dsh --profile acp failed to initialize (rc={result.returncode}): {result.stderr[-400:]}')
    if not (dsh_home / 'profiles/acp').is_dir():
        raise RuntimeError('dsh exited 0 but the acp profile directory was not created')
    return True


def validate_endpoints(config, launcher_path):
    endpoints = config.get('engineEndpoints') or {}
    argv = endpoints.get(DSH_ROUTE)
    if argv != [str(launcher_path)]:
        snippet = json.dumps({'engineEndpoints': {DSH_ROUTE: [str(launcher_path)]}}, indent=2)
        raise ValueError(f'deployment config must register exactly:\n{snippet}\n'
            f'(current value: {json.dumps(endpoints)})')
    return argv


def install(config, force=False):
    dsh_config = config.get('dsh')
    if not isinstance(dsh_config, dict):
        raise ValueError('deployment config needs a "dsh" section: {"binary": "/abs/dsh", "provider": "...", "model": "..."}')
    binary = Path(dsh_config['binary'])
    if not binary.is_absolute() or not binary.is_file() or not os.access(binary, os.X_OK):
        raise ValueError(f'dsh binary must be an absolute executable path: {binary}')
    provider = dsh_config['provider']
    model = dsh_config['model']
    if not provider or not model:
        raise ValueError('dsh.provider and dsh.model are required (user-layer patch replaces bundle defaults)')
    page_size = dsh_config.get('sessionListPageSize', 100)
    if not isinstance(page_size, int) or page_size < 1:
        raise ValueError('dsh.sessionListPageSize must be a positive integer')

    dsh_home = Path(dsh_config.get('dshHome', Path.home() / '.dsh'))
    launcher = Path.home() / LAUNCHER_RELATIVE
    validate_endpoints(config, launcher)

    created = ensure_profile(binary, dsh_home)
    write_patch(dsh_home / 'profiles/acp/cordis.patch.yml',
        profile_patch(provider, model, page_size), force=force)
    atomic(launcher, launcher_script(binary), 0o700)

    load_zcode_installer().install(config)  # rewrites dispatcher: codex + zcode + engineEndpoints
    print(f'dsh endpoint deployed: route {DSH_ROUTE} -> {launcher}')
    print(f'acp profile: {dsh_home}/profiles/acp (initialized now: {created}), provider={provider} model={model}')


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--config', type=Path, default=DEFAULT_CONFIG)
    parser.add_argument('--force', action='store_true', help='overwrite manual edits in the acp profile patch')
    args = parser.parse_args()
    install(load(args.config), force=args.force)


if __name__ == '__main__':
    main()
