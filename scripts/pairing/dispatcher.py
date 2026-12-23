"""Build the forced-command proxy shared by pairing and engine installers."""
import re
import shlex
from pathlib import Path

from .server import atomic


def dispatcher(codex, extra_routes=None):
    # Trusted installer registry. Route values are argv, never shell supplied by a phone.
    if extra_routes is not None and not isinstance(extra_routes, dict):
        raise ValueError('Endpoint registry must be a mapping')
    routes = {}
    for name, argv in (extra_routes or {}).items():
        if not isinstance(name, str) or not re.fullmatch(r'pockethelm-[a-z0-9-]+-v[0-9]+', name) or name in ('pockethelm-codex-v1', 'pockethelm-zcode-v1'):
            raise ValueError('Invalid or duplicate engine endpoint')
        if not isinstance(argv, (list, tuple)) or not argv or not str(argv[0]).startswith('/') or any(not isinstance(v, str) or any(c in v for c in '\x00\n\r') for v in argv):
            raise ValueError('Endpoint requires a fixed absolute executable and argv')
        routes[name] = list(argv)
    lines = ['#!/bin/bash', 'set -euo pipefail', 'case "${SSH_ORIGINAL_COMMAND:-}" in']
    for name, argv in routes.items():
        lines.append('  ' + shlex.quote(name) + ') exec ' + ' '.join(shlex.quote(v) for v in argv) + ' ;;')
    # Old paired phones used the generated bash wrapper. It is recognized only as a
    # legacy route selector and is NEVER evaluated. All execution uses the fixed binary.
    lines += ['  pockethelm-codex-v1|""|"bash -lc "*) ;;',
        '  *) printf "%s\\n" "Unsupported PocketHelm engine endpoint" >&2; exit 64 ;;', 'esac',
        shlex.quote(str(codex)) + ' app-server daemon start >/dev/null',
        'exec ' + shlex.quote(str(codex)) + ' app-server proxy']
    return '\n'.join(lines) + '\n'


def install(config):
    routes = dict(config.get('engineEndpoints') or {})
    # Re-deploying pairing or dsh must not drop an installed host route.
    host = Path.home() / '.local/share/pockethelm/host/pockethelmd'
    if host.is_file() and (host.parent / 'enabled').is_file():
        routes.setdefault('pockethelm-server-v1', [str(host), 'connect'])
    web = Path.home() / ".local/share/pockethelm/dsh/web-entry"
    if web.is_file():
        routes.setdefault("pockethelm-dsh-web-v1", [str(web)])
    proxy = dispatcher(config['codexBinary'], routes)
    atomic(Path(config['proxyPath']), proxy, 0o700)
