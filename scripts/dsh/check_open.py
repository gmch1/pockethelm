"""Reproduce listed-but-in-use ACP sessions with two clients in one isolated DSH_HOME.

No session/prompt is sent. The temporary home and its empty session are discarded.
"""
from pathlib import Path
import os
import shutil
import tempfile

from probe import AcpClient


def check(root):
    executable = shutil.which("dsh")
    if not executable:
        raise RuntimeError("dsh is not installed")
    home = root / ".dsh"
    env = {"HOME": str(root), "DSH_HOME": str(home), "PATH": os.environ["PATH"]}
    profile = home / "profiles/acp"
    profile.mkdir(parents=True)
    (profile / "cordis.patch.yml").write_text("""- id: acp
  name: "@deepseek-ai/dsh-acp"
  config:
    provider: deepseek-official
    model: deepseek-v4-flash
    sessionListPageSize: 100
""")
    clients = []

    def start():
        client = AcpClient([executable, "--profile", "acp"], env, root, root / f"client-{len(clients)}.log")
        clients.append(client)
        assert client.request("initialize", {"protocolVersion": 1, "clientCapabilities": {}}).get("result")
        return client

    try:
        first, second = start(), start()
        workspace = root / "[测试] 同一会话"
        workspace.mkdir()
        params = {"cwd": str(workspace), "mcpServers": []}
        session = first.request("session/new", params)["result"]["sessionId"]
        rows = second.request("session/list", {})["result"]["sessions"]
        assert any(row["sessionId"] == session for row in rows)
        resume = dict(params, sessionId=session)
        error = second.request("session/resume", resume)["error"]
        assert error["code"] == -32603
        assert "already owned by an active write handle" in error["data"]["details"]
        assert "result" in first.request("session/close", {"sessionId": session})
        assert "result" in second.request("session/resume", resume)
        assert "result" in second.request("session/close", {"sessionId": session})
        print("PASS: listed while busy, rejected second owner, reopened after release")
    finally:
        for client in clients:
            client.close_stdin()
            client.wait_exit()
            client.stderr_file.close()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="pockethelm-acp-") as path:
        check(Path(path))
