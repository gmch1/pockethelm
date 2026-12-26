"""Build the forced-command proxy for Codex and its optional queue service."""
import shlex
from pathlib import Path

from .server import atomic


def dispatcher(codex, host=None):
    lines = ['#!/bin/bash', 'set -euo pipefail', 'case "${SSH_ORIGINAL_COMMAND:-}" in']
    if host is not None:
        if not isinstance(host, Path) or not host.is_absolute() or any(c in str(host) for c in '\0\n\r'):
            raise ValueError('Expected an absolute PocketHelm host path')
        lines.append('  pockethelm-server-v1) exec ' + shlex.quote(str(host)) + ' connect ;;')
    # Old paired phones used the generated bash wrapper. It is recognized only as a
    # legacy route selector and is NEVER evaluated. All execution uses the fixed binary.
    lines += ['  pockethelm-codex-v1|""|"bash -lc "*) ;;',
        '  *) printf "%s\\n" "Unsupported PocketHelm engine endpoint" >&2; exit 64 ;;', 'esac',
        shlex.quote(str(codex)) + ' app-server daemon start >/dev/null',
        'exec ' + shlex.quote(str(codex)) + ' app-server proxy']
    return '\n'.join(lines) + '\n'


def install(config):
    host = Path.home() / '.local/share/pockethelm/host/pockethelmd'
    enabled = host.is_file() and (host.parent / 'enabled').is_file()
    proxy = dispatcher(config['codexBinary'], host if enabled else None)
    atomic(Path(config['proxyPath']), proxy, 0o700)
