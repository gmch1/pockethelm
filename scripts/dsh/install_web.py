"""Register a single administrator-selected local DSH Web endpoint."""
import argparse
import ipaddress
from pathlib import Path
import shlex
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from pairing.config import DEFAULT_CONFIG, load
from pairing.dispatcher import install
from pairing.server import atomic


def install_web(config, address, port, *, home=None):
    base = (home if home is not None else Path.home()) / '.local/share/pockethelm/dsh'
    bridge = base / 'web_bridge.py'
    entry = base / 'web-entry'
    atomic(bridge, Path(__file__).with_name('web_bridge.py').read_text(), 0o600)
    command = shlex.join([sys.executable, str(bridge), str(address), str(port)])
    atomic(entry, '#!/bin/sh\nexec ' + command + '\n', 0o700)
    install(config)
    return entry


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('address', type=ipaddress.IPv4Address)
    parser.add_argument('port', type=int, choices=None)
    parser.add_argument('--config', type=Path, default=DEFAULT_CONFIG)
    args = parser.parse_args()
    local = subprocess.check_output(['hostname', '-I'], text=True).split()
    if str(args.address) not in local and not args.address.is_loopback:
        parser.error('Expected a local address')
    if not 1 <= args.port <= 65535:
        parser.error('Supply a valid port')
    install_web(load(args.config), args.address, args.port)


if __name__ == '__main__':
    main()
