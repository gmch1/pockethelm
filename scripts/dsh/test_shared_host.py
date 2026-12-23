"""Exercise the deployed stdio protocol with an isolated Host and no model."""
import asyncio
import fcntl
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest

from shared_host import snapshot


class SharedHostTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        lock = root / 'sessions/project/test/session.lock'
        lock.parent.mkdir(parents=True)
        self.lock = lock.open('w')
        self.addCleanup(self.lock.close)
        fcntl.flock(self.lock, fcntl.LOCK_EX)
        self.calls = []
        self.finish = asyncio.Event()
        self.drop = False
        path = root / 'host.sock'
        self.server = await asyncio.start_unix_server(self.host, path)
        fake = root / 'fake-acp'
        fake.write_text('''#!/usr/bin/env python3
import sys,json
for line in sys.stdin:
    req=json.loads(line)
    if 'id' not in req: continue
    reply={'id':req['id'], 'jsonrpc':'2.0'}
    if req['method']=='session/resume':
        reply['error']={'code':-32603,'data':{'details':'already owned by an active write handle'}}
    else:
        reply['result']={'via':'acp'}
    print(json.dumps(reply),flush=True)
''')
        fake.chmod(0o700)
        self.proc = await asyncio.create_subprocess_exec(sys.executable, Path(__file__).with_name('shared_host.py'),
            fake, path, env=dict(os.environ, DSH_HOME=str(root)), stdin=-1, stdout=-1)

    async def asyncTearDown(self):
        self.finish.set()
        self.proc.stdin.close()
        self.server.close()
        await self.server.wait_closed()
        self.assertEqual(await asyncio.wait_for(self.proc.wait(), 8), 0)

    async def host(self, reader, writer):
        try:
            req = json.loads(await reader.readline())
            method = req['method']
            self.calls.append((method, req['params']))
            if method == 'wait':
                await self.finish.wait()
                if self.drop:
                    return
            result = {
                'ping': dict(name='dsh-baton-host'),
                'read_session': dict(session_id='test', cwd='/project', messages=[dict(role='user', text='历史')]),
                'send': dict(session_id='test', run_id='r', state='queued'),
                'wait': dict(session_id='test', run_id='r', state='completed', final_text='完成'),
            }[method]
            writer.write(json.dumps(dict(id=1, result=result)).encode() + b'\n')
            await writer.drain()
        finally:
            writer.close()

    def send(self, key, method, **params):
        req = dict(method=method, params=params, jsonrpc='2.0')
        if key is not None:
            req['id'] = key
        self.proc.stdin.write(json.dumps(req).encode() + b'\n')

    async def read(self):
        return json.loads(await asyncio.wait_for(self.proc.stdout.readline(), 4))

    async def start_turn(self):
        self.send(1, 'session/resume', sessionId='test', cwd='/project')
        history = (await self.read())['params']['update']
        self.assertIn('历史', history['content']['text'])
        self.assertEqual(history['pockethelmHistory'][0]['role'], 'user')
        self.assertEqual((await self.read())['result']['configOptions'][0]['id'], 'pockethelm_web')
        self.send('2', 'session/prompt', sessionId='test', prompt=[dict(type='text', text='一次')])
        self.assertEqual((await self.read())['params']['update']['sessionUpdate'], 'agent_thought_chunk')

    async def test_shared_turn_and_independent_acp(self):
        await self.start_turn()
        self.send(None, '$/cancel_request', requestId='2')
        self.assertIn('网页版', (await self.read())['params']['update']['content']['text'])
        self.send(3, 'session/new', cwd='/other')
        self.assertEqual((await self.read())['result']['via'], 'acp')
        self.finish.set()
        self.assertEqual((await self.read())['params']['update']['content']['text'], '完成')
        self.assertEqual((await self.read())['result']['stopReason'], 'end_turn')
        self.send(4, 'session/close', sessionId='test')
        self.assertEqual((await self.read())['result'], {})
        self.assertEqual([m for m, _ in self.calls], ['ping', 'read_session', 'send', 'wait'])
        self.assertEqual(self.calls[2][1], dict(session_id='test', message='一次', mode='followup', sender='pockethelm'))

    async def test_lost_result_never_retries(self):
        self.drop = True
        await self.start_turn()
        self.finish.set()
        self.assertEqual((await self.read())['error']['code'], -32603)
        self.assertEqual(sum(m == 'send' for m, _ in self.calls), 1)

    async def test_wrong_folder_or_foreign_lock_retains_error(self):
        self.send(1, 'session/resume', sessionId='test', cwd='/other')
        self.assertIn('details', (await self.read())['error']['data'])
        fcntl.flock(self.lock, fcntl.LOCK_UN)
        self.send(2, 'session/resume', sessionId='test', cwd='/project')
        self.assertIn('details', (await self.read())['error']['data'])
        self.assertEqual([m for m, _ in self.calls], ['ping', 'read_session', 'ping'])

    def test_snapshot_excludes_tool_data_and_bounds_text(self):
        text, rows = snapshot(dict(messages=[dict(role='assistant', text='x'*20000, tools=['private']),
                                             dict(role='user', text='last')]))
        self.assertNotIn('private', text)
        self.assertLess(len(text), 16200)
        self.assertEqual(rows[-1]['text'], 'last')
