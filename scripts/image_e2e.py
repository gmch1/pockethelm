#!/usr/bin/env python3
"""Image-attachment end-to-end smoke over the REAL dev-machine services.

Codex: writes a synthetic two-color PNG via fs/writeFile, sends it as a localImage
input through a real model turn, and verifies the reply names both colors.
The synthetic image carries no personal data. The test thread is archived.
"""
import base64
import json
import struct
import sys
import time
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

TOP, BOTTOM = '红色', '蓝色'


def png_two_colors(width=320, height=160, top=(255, 0, 0), bottom=(0, 0, 255)):
    """Minimal RGB PNG: solid top half / bottom half, no ancillary chunks."""
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data) & 0xFFFFFFFF)
    raw = b''.join(b'\x00' + bytes(color) * width
                   for color in ([top] * (height // 2) + [bottom] * (height // 2)))
    return (b'\x89PNG\r\n\x1a\n'
            + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0))
            + chunk(b'IDAT', zlib.compress(raw, 9))
            + chunk(b'IEND', b''))


PROMPT = ('[测试] 这张图片的上半部分和下半部分分别是什么颜色？请只用中文回答两个颜色词，'
          '格式：上=XX，下=XX。不要使用工具，不要读取文件。')


def reply_mentions_colors(text):
    return ('红' in text or 'red' in text.lower()) and ('蓝' in text or 'blue' in text.lower())


def wait_until(read, terminal, timeout=60):
    deadline = time.monotonic() + timeout
    while True:
        value = read()
        if terminal(value):
            return value
        if time.monotonic() >= deadline:
            raise TimeoutError('test cleanup did not reach a terminal state')
        time.sleep(0.5)


def cleanup_codex(client, thread, path):
    # Stop verification is a hard gate. After it succeeds, archive and file cleanup
    # are independent: one failure must not prevent the other safe cleanup operation.
    errors = []
    if thread:
        def turns():
            return client.call('thread/turns/list', {'threadId': thread, 'limit': 1,
                'sortDirection': 'desc', 'itemsView': 'notLoaded'}).get('data') or []
        current = turns()
        if current and current[0]['status'] not in ('completed', 'failed', 'interrupted'):
            client.call('turn/interrupt', {'threadId': thread, 'turnId': current[0]['id']})
        wait_until(turns, lambda rows: not rows or rows[0]['status'] in ('completed', 'failed', 'interrupted'))
        try:
            client.call('thread/archive', {'threadId': thread})
            print('CLEANUP: Codex terminal confirmed; archived (not deleted)', flush=True)
        except Exception as error:
            errors.append(('archive', error))
    if path:
        try:
            client.call('fs/remove', {'path': path})
            print('CLEANUP: exact Codex image removed', flush=True)
        except Exception as error:
            errors.append(('fs/remove', error))
    if errors:
        stages = ', '.join(f'{stage}: {type(error).__name__}' for stage, error in errors)
        raise RuntimeError(f'Codex cleanup incomplete ({stages})') from errors[0][1]


def codex_image_smoke(model):
    from probe import Client
    client = Client(); thread = None; path = None
    try:
        import uuid
        path = f'/tmp/pockethelm-img-e2e-{uuid.uuid4().hex}.png'
        client.call('fs/writeFile', {'path': path, 'dataBase64': base64.b64encode(png_two_colors()).decode()})
        thread = client.call('thread/start', {'cwd': '/tmp', 'model': model,
            'approvalPolicy': 'never', 'sandbox': 'danger-full-access'})['thread']['id']
        client.call('thread/name/set', {'threadId': thread, 'name': '[测试] PocketHelm image attachment'})
        client.call('turn/start', {'threadId': thread, 'model': model,
            'input': [{'type': 'text', 'text': PROMPT}, {'type': 'localImage', 'path': path, 'detail': 'auto'}],
            'approvalPolicy': 'never', 'sandboxPolicy': {'type': 'dangerFullAccess'}})
        rows = wait_until(lambda: client.call('thread/turns/list', {'threadId': thread, 'limit': 1,
            'sortDirection': 'desc', 'itemsView': 'notLoaded'}).get('data') or [],
            lambda rows: bool(rows) and rows[0]['status'] in ('completed', 'failed', 'interrupted'), 180)
        assert rows[0]['status'] == 'completed'
        items = client.call('thread/items/list', {'threadId': thread, 'limit': 20, 'sortDirection': 'desc'})['data']
        replies = [v['item'].get('text', '') for v in items if v['item'].get('type') == 'agentMessage']
        assert any(reply_mentions_colors(reply) for reply in replies), 'model did not identify the image'
        print('PASS: Codex model identified image', flush=True)
    finally:
        try:
            cleanup_codex(client, thread, path)
        finally:
            client.close()


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description='Explicit-cost image smoke; no default paid model selection')
    parser.add_argument('engine', choices=['codex'])
    parser.add_argument('--model', required=True)
    parser.add_argument('--cost-evidence', type=Path, required=True,
        help='Private JSON with model, verifiedAt, source, vision=true, cheapestSuitable=true')
    args = parser.parse_args()
    evidence = json.loads(args.cost_evidence.read_text())
    assert evidence['model'] == args.model and evidence['vision'] is True and evidence['cheapestSuitable'] is True
    assert evidence['verifiedAt'] and evidence['source'], 'verify price/capability before running'
    codex_image_smoke(args.model)
