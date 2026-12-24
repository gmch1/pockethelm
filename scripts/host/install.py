#!/usr/bin/env python3
"""Build and install the optional PocketHelm user service on the paired development host."""
import argparse
import os
import pwd
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from pairing.config import DEFAULT_CONFIG, load
from pairing.dispatcher import dispatcher
from pairing.server import atomic

ROUTE = "pockethelm-server-v1"
UNIT = "pockethelmd.service"


def unit(binary, codex):
    def quote(value):
        if any(c in value for c in "\n\r\0"):
            raise ValueError("Unexpected line in service configuration")
        return '"' + value.replace('\\', '\\\\').replace('"', '\\"').replace('%', '%%') + '"'
    return f"""[Unit]
Description=PocketHelm Codex service

[Service]
Type=simple
Environment={quote("POCKETHELM_CODEX=" + str(codex))}
Environment={quote("PATH=" + str(codex.parent) + ":/usr/local/bin:/usr/bin:/bin")}
ExecStart={quote(str(binary))} serve
Restart=always
RestartSec=4
UMask=0077

[Install]
WantedBy=default.target
"""


def user_manager():
    # A stale session bus need not prevent access to this user's running manager.
    # The alternate address is always the current account on the local machine.
    user = pwd.getpwuid(os.getuid()).pw_name
    for extra in ([], [f"--machine={user}@.host"]):
        command = ["systemctl", "--user", *extra]
        probe = subprocess.run([*command, "show", "--property=ControlGroup", "--value"],
                               capture_output=True, text=True, timeout=10)
        if probe.returncode == 0 and probe.stdout.strip().endswith(f"/user@{os.getuid()}.service"):
            return command
    raise RuntimeError("无法连接当前账号的用户服务。请检查 systemd 用户会话。")


def install(config, check_only):
    if not check_only:
        manager = user_manager()
    binary = Path.home() / ".local/share/pockethelm/host/pockethelmd"
    codex = Path(config["codexBinary"])
    if not codex.is_file() or not os.access(codex, os.X_OK):
        raise RuntimeError("找不到已配置的 Codex 程序。")
    routes = dict(config.get("engineEndpoints") or {})
    command = [str(binary), "connect"]
    if routes.get(ROUTE, command) != command:
        raise ValueError("此开发机已为该入口配置了其他程序。")
    routes[ROUTE] = command
    web = Path.home() / ".local/share/pockethelm/dsh/web-entry"
    if web.is_file():
        routes.setdefault("pockethelm-dsh-web-v1", [str(web)])
    proxy = dispatcher(codex, routes)
    local = Path.home() / ".config/systemd/user" / UNIT
    if local.exists() and "Description=PocketHelm Codex service\n" not in local.read_text():
        raise RuntimeError("已有其他同名服务，未覆盖。")
    with tempfile.TemporaryDirectory() as stage:
        build = Path(stage) / "pockethelmd"
        subprocess.run(["go", "build", "-trimpath", "-o", build, "./cmd/pockethelmd"],
                       cwd=ROOT / "server", check=True)
        subprocess.run(["bash", "-n"], input=proxy, text=True, check=True)
        check = Path(stage) / UNIT
        check.write_text(unit(build, codex))
        subprocess.run(["systemd-analyze", "--user", "verify", check], check=True)
        if check_only:
            print("服务构建和启动配置检查通过。未安装。")
            return
        binary.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        temp = None
        try:
            with tempfile.NamedTemporaryFile(dir=binary.parent, delete=False) as target:
                temp = Path(target.name)
                with build.open("rb") as source:
                    shutil.copyfileobj(source, target)
                target.flush()
                os.fchmod(target.fileno(), 0o700)
                os.fsync(target.fileno())
            os.replace(temp, binary)
            temp = None
            parent_fd = os.open(binary.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(parent_fd)
            finally:
                os.close(parent_fd)
        finally:
            if temp is not None and temp.exists():
                temp.unlink(missing_ok=True)
    atomic(local, unit(binary, codex))
    for args in (["daemon-reload"], ["enable", UNIT], ["restart", UNIT]):
        subprocess.run([*manager, *args], check=True)
    for _ in range(30):
        if not subprocess.run([binary, "status"], stderr=subprocess.DEVNULL).returncode:
            atomic(binary.parent / "enabled", "v1\n")
            atomic(Path(config["proxyPath"]), proxy, 0o700)
            print("已启用新连接。原有配对和直连入口保持不变。")
            return
        time.sleep(0.5)
    raise RuntimeError("服务尚未就绪，未切换连接入口。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG)
    parser.add_argument("--check", action="store_true", help="Check the build and unit without installing")
    opt = parser.parse_args()
    install(load(opt.config), opt.check)
