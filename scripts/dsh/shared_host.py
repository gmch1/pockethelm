"""ACP stdio adapter for dsh 0.3 / dsh-baton-host 0.6 on Linux.

Only a failed resume of a session locked by this local Web Host is bridged.
The SSH client never chooses a socket, Host method, run, or model.
"""
import asyncio
import json
import os
from pathlib import Path
import socket
import struct
import sys
import uuid

LIMIT = 32 * 1024 * 1024


def holds_lock(pid, home, sid):
    """Match the socket peer's open file and exclusive lock, not just a stale path."""
    proc = Path('/proc') / str(pid)
    for fd in (proc / 'fd').iterdir():
        try:
            path = fd.readlink()
            if (path.name == 'session.lock' and path.parent.name == sid
                    and path.is_relative_to(home / 'sessions')):
                info = (proc / 'fdinfo' / fd.name).read_text()
                if any(line.startswith('lock:') and 'WRITE' in line for line in info.splitlines()):
                    return True
        except FileNotFoundError:
            continue
    return False


class Host:
    def __init__(self, path, home):
        self.path, self.home = path, home
        self.pid = None

    async def call(self, method, **params):
        async with asyncio.timeout(40):
            reader, writer = await asyncio.open_unix_connection(self.path, limit=LIMIT)
            try:
                peer = writer.get_extra_info('socket').getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
                pid, uid, _ = struct.unpack('3i', peer)
                if uid != os.getuid() or pid <= 0 or self.pid not in (None, pid):
                    raise ValueError('Host changed')
                self.pid = pid
                writer.write(json.dumps(dict(id=1, method=method, params=params), ensure_ascii=False).encode() + b'\n')
                await writer.drain()
                reply = json.loads(await reader.readline())
                if reply['id'] != 1 or 'error' in reply:
                    raise ValueError('Host unavailable')
                return reply['result']
            finally:
                writer.close()
                await writer.wait_closed()

    async def open(self, sid, cwd):
        info = await self.call('ping')
        if info['name'] != 'dsh-baton-host' or not holds_lock(self.pid, self.home, sid):
            raise ValueError('Different owner')
        history = await self.call('read_session', session_id=sid, last=25)
        if history['session_id'] != sid or history['cwd'] != cwd or history.get('archived'):
            raise ValueError('Session mismatch')
        return history


def snapshot(history):
    rows = []
    remaining = 16000
    for row in reversed(history['messages']):
        text = row.get('text')
        if not text or row['role'] not in ('user', 'assistant'):
            continue
        if len(text) > remaining:
            text = '…' + text[-remaining:]
        rows.append(dict(role=row['role'], text=text))
        remaining -= len(text)
        if remaining <= 0:
            break
    rows.reverse()
    # Released phones render the plain text. New clients replace their cached window.
    title = '已连接网页版会话 · 发送将排队，审批和停止请在网页版操作。'
    lines = [('你：' if r['role'] == 'user' else 'DeepSeek：') + r['text'] for r in rows]
    return '\n\n'.join([title, *lines]), rows


def emit(**frame):
    print(json.dumps({'jsonrpc': '2.0', **frame}, ensure_ascii=False), flush=True)


def update(sid, text, **fields):
    chunk = dict(sessionUpdate='agent_message_chunk', messageId=str(uuid.uuid4()),
                 content=dict(type='text', text=text), **fields)
    emit(method='session/update', params=dict(sessionId=sid, update=chunk))


def failure(key):
    emit(id=key, error=dict(code=-32603, message='网页版请求未确认，请先核对原会话，避免重复发送'))


class Bridge:
    def __init__(self, child, path, home):
        self.child, self.path, self.home = child, path, home
        self.pending = {}
        self.shared = {}
        self.running = {}
        self.tasks = set()

    def start(self, coro):
        task = asyncio.create_task(coro)
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        return task

    async def attach(self, key, sid, cwd, original):
        host = Host(self.path, self.home)
        try:
            text, rows = snapshot(await host.open(sid, cwd))
        except Exception:
            emit(**original)
        else:
            self.shared[sid] = host
            update(sid, text, pockethelmHistory=rows)
            emit(id=key, result=dict(configOptions=[dict(id='pockethelm_web', currentValue='shared', options=[])]))
        finally:
            self.pending.pop(key, None)

    async def prompt(self, key, sid, prompt):
        try:
            if len(prompt) != 1 or prompt[0]['type'] != 'text' or not prompt[0]['text'].strip():
                raise ValueError('Text required')
            host = self.shared[sid]
            if not holds_lock(host.pid, host.home, sid):
                raise ValueError('Owner changed')
            run = await host.call('send', session_id=sid, message=prompt[0]['text'],
                                  mode='followup', sender='pockethelm')
            run_id = run['run_id']
            last = None
            while run['session_id'] == sid and run['run_id'] == run_id:
                state = run['state']
                if state == 'completed' and not run.get('error'):
                    if run.get('final_text'):
                        update(sid, run['final_text'][-120000:])
                    emit(id=key, result=dict(stopReason='end_turn'))
                    return
                if state == 'cancelled':
                    emit(id=key, result=dict(stopReason='cancelled'))
                    return
                if state not in ('queued', 'running', 'waiting'):
                    break
                if state != last and state in ('queued', 'waiting'):
                    label = '已在网页版排队' if state == 'queued' else '请在网页版处理待确认事项'
                    emit(method='session/update', params=dict(sessionId=sid, update=dict(
                        sessionUpdate='agent_thought_chunk', messageId=str(uuid.uuid4()),
                        content=dict(type='text', text=label))))
                last = state
                run = await host.call('wait', run_id=run_id, timeout_s=10)
            failure(key)
        except Exception:
            failure(key)
        finally:
            self.running.pop(sid, None)

    async def from_phone(self, reader):
        while line := await reader.readline():
            req = json.loads(line)
            method, key = req.get('method'), req.get('id')
            params = req.get('params') or {}
            sid = params.get('sessionId')
            if method == '$/cancel_request':
                for session, wire in self.running.items():
                    if str(wire) == str(params.get('requestId')):
                        # Host cancel stops unrelated work too. Continue following this run.
                        update(session, '共享会话仍在执行，请在网页版确认并停止。')
                        break
                else:
                    self.child.stdin.write(line)
            elif sid in self.shared and method:
                if method == 'session/prompt' and sid not in self.running and key is not None:
                    self.running[sid] = key
                    self.start(self.prompt(key, sid, params.get('prompt')))
                elif method == 'session/close' and sid not in self.running:
                    del self.shared[sid]
                    emit(id=key, result={})
                elif key is not None:
                    failure(key)
            else:
                if method == 'session/resume' and key is not None:
                    self.pending[key] = (sid, params.get('cwd'))
                self.child.stdin.write(line)
            await self.child.stdin.drain()

    async def from_acp(self):
        while line := await self.child.stdout.readline():
            frame = json.loads(line)
            key = frame.get('id')
            if 'method' not in frame and key in self.pending:
                sid, cwd = self.pending[key]
                error = frame.get('error') or {}
                details = (error.get('data') or {}).get('details', '') if isinstance(error.get('data'), dict) else ''
                if (error.get('code') == -32603 and 'already owned by an active write handle' in str(details)
                        and isinstance(sid, str) and isinstance(cwd, str) and cwd.startswith('/')):
                    self.start(self.attach(key, sid, cwd, frame))
                    continue
                del self.pending[key]
            sys.stdout.buffer.write(line)
            sys.stdout.buffer.flush()


async def main():
    reader = asyncio.StreamReader(limit=LIMIT)
    await asyncio.get_running_loop().connect_read_pipe(lambda: asyncio.StreamReaderProtocol(reader), sys.stdin.buffer)
    child = await asyncio.create_subprocess_exec(sys.argv[1], '--profile', 'acp', stdin=-1, stdout=-1, limit=LIMIT)
    bridge = Bridge(child, Path(sys.argv[2]), Path(os.environ['DSH_HOME']))
    try:
        done, _ = await asyncio.wait([bridge.start(bridge.from_phone(reader)), bridge.start(bridge.from_acp())],
                                     return_when=asyncio.FIRST_COMPLETED)
        for task in done:
            task.result()
    finally:
        for task in list(bridge.tasks):
            task.cancel()
        child.stdin.close()
        try:
            await asyncio.wait_for(child.wait(), 5)
        except TimeoutError:
            child.kill()
            await child.wait()


if __name__ == '__main__':
    asyncio.run(main())
