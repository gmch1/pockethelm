"""Integration smoke test with an isolated Codex process and a loopback model stub."""
import contextlib
import http.server
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
started = threading.Event()
release = threading.Event()


class LocalModel(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        self.rfile.read(int(self.headers.get('Content-Length', 0)))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        self.wfile.write(b'event: response.created\ndata: {"type":"response.created","response":{"id":"test","status":"in_progress"}}\n\n')
        self.wfile.flush()
        started.set()
        release.wait(35)
        try:
            self.wfile.write(b'event: response.completed\ndata: {"type":"response.completed","response":{"id":"test","status":"completed","output":[]}}\n\n')
        except BrokenPipeError:
            pass


def wait_until(check, timeout=15):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if check():
            return
        time.sleep(0.15)
    raise TimeoutError("Timed out: " + check.__name__)


@contextlib.contextmanager
def process(argv, root, env):
    p = subprocess.Popen(argv, cwd=root, env=env, stdin=subprocess.DEVNULL,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        yield p
    finally:
        p.terminate()
        try:
            p.wait(5)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()


@contextlib.contextmanager
def phone(binary, root, env):
    p = subprocess.Popen([binary, 'connect'], cwd=root, env=env, stdin=-1, stdout=-1, text=True)
    replies = queue.Queue()

    def read():
        for line in p.stdout:
            msg = json.loads(line)
            if 'method' not in msg:
                replies.put(msg)
        replies.put(None)

    threading.Thread(target=read, daemon=True).start()
    seq = 0

    def call(method, **params):
        nonlocal seq
        seq += 1
        print(json.dumps(dict(id=seq, method=method, params=params)), file=p.stdin, flush=True)
        result = replies.get(timeout=10)
        if result is None or result.get("id") != seq or "error" in result:
            raise RuntimeError(method, result and result.get("error"))
        return result["result"]
    try:
        assert call("initialize")["pockethelm"] == 1
        yield call
    finally:
        p.stdin.close()
        p.wait(timeout=6)


def check(root, port):
    binary = root / 'pockethelmd'
    subprocess.run(['go', 'build', '-o', binary, './cmd/pockethelmd'], check=True, cwd=ROOT / 'server')
    sock = root / 'codex.sock'
    host = root / 'state'
    (root / 'config.toml').write_text(f'''model = "local-test"
model_provider = "fixture"
[model_providers.fixture]
name = "fixture"
base_url = "http://127.0.0.1:{port}/v1"
wire_api = "responses"
requires_openai_auth = false
''')
    proxy = root / 'local-codex'
    proxy.write_text('''#!/bin/sh
case "$*" in
  "app-server daemon start") exit 0 ;;
  "app-server proxy") exec codex app-server proxy --sock "$HOME/codex.sock" ;;
  *) exit 1 ;;
esac
''')
    proxy.chmod(0o700)
    env = dict(PATH=os.environ['PATH'], HOME=str(root), CODEX_HOME=str(root),
               POCKETHELM_STATE=str(host), POCKETHELM_CODEX=str(proxy))
    with process(['codex', 'app-server', '--listen', 'unix://' + str(sock)], root, env):
        wait_until(sock.is_socket)
        with process([binary, 'serve'], root, env):
            wait_until((host / 'host.sock').is_socket)
            with phone(binary, root, env) as call:
                meta = call('thread/start', modelProvider='fixture', model='local-test',
                            cwd=str(root), ephemeral=False, historyMode='paginated')
                assert meta.get('modelProvider') == 'fixture'
                thread = meta['thread']['id']
                call('thread/name/set', threadId=thread, name='[测试] 离线发送')

                def payload(key):
                    return dict(threadId=thread, clientUserMessageId=key, input=[dict(type='text', text=key)])
                # A fresh session must drain the same queue as a running conversation.
                first = call('thread/queue/add', **payload('first'))['queuedSubmission']
                assert first['clientUserMessageId'] == 'first'
                assert started.wait(10)
                run = call('thread/turns/list', threadId=thread, limit=1,
                           sortDirection='desc', itemsView='notLoaded')['data'][0]['id']
                call("thread/queue/add", **payload('after'))
                item = call("thread/queue/add", **payload('now'))['queuedSubmission']
                call("queue.promote", threadId=thread, queuedSubmissionId=item['id'],
                     hostRevision=item['hostRevision'], expectedTurnId=run)
                rows = call('thread/queue/list', threadId=thread)['data']
                assert [r['clientUserMessageId'] for r in rows] == ['after']
            # Let the native task complete while no phone is attached.
            release.set()
            time.sleep(5)
            with phone(binary, root, env) as call:
                def settled():
                    data = call('thread/items/list', threadId=thread, limit=30, sortDirection='desc')['data']
                    ids = [r['item'].get('clientId') for r in data if r['item']['type'] == 'userMessage']
                    state = call('thread/read', threadId=thread, includeTurns=False)['thread']['status']['type']
                    return state == 'idle' and sorted(ids) == ['after', 'first', 'now']
                wait_until(settled)
                assert call('thread/queue/list', threadId=thread)['data'] == []
                call('thread/archive', threadId=thread)
                print("PASS: original, promoted and offline messages each appeared once. Session archived.")


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as temp, http.server.ThreadingHTTPServer(('127.0.0.1', 0), LocalModel) as model:
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            check(Path(temp), model.server_port)
        finally:
            release.set()
            model.shutdown()
