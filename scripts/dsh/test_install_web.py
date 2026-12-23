from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

from install_web import install_web


BRIDGE = Path(__file__).with_name('web_bridge.py')


class WebBridgeTests(unittest.TestCase):
    def test_upstream_close_exits_promptly_even_when_stdin_stays_open(self):
        srv = socket.socket()
        srv.bind(('127.0.0.1', 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        def serve():
            conn, _ = srv.accept()
            with conn:
                conn.recv(1024)
                conn.sendall(b'HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok')

        threading.Thread(target=serve, daemon=True).start()
        proc = subprocess.Popen(
            [sys.executable, str(BRIDGE), '127.0.0.1', str(port)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        try:
            proc.stdin.write(b'GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n')
            proc.stdin.flush()
            # Keep stdin open (simulating browser keep-alive / SSH exec channel waiting for stdout EOF).
            out = proc.stdout.read()
            self.assertTrue(out.endswith(b'\r\n\r\nok'))
            self.assertEqual(proc.wait(timeout=3), 0)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
            proc.stdin.close()
            proc.stdout.close()
            proc.stderr.close()
            srv.close()

    def test_client_half_close_still_flushes_upstream_response(self):
        srv = socket.socket()
        srv.bind(('127.0.0.1', 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        def serve():
            conn, _ = srv.accept()
            with conn:
                data = b''
                while chunk := conn.recv(1024):
                    data += chunk
                time.sleep(0.05)
                conn.sendall(b'reply:' + data)

        threading.Thread(target=serve, daemon=True).start()
        try:
            result = subprocess.run(
                [sys.executable, str(BRIDGE), '127.0.0.1', str(port)],
                input=b'ping-payload', capture_output=True, timeout=5, check=True,
            )
            self.assertEqual(result.stdout, b'reply:ping-payload')
        finally:
            srv.close()

    def test_install_web_writes_bridge_entry_and_registers_dispatcher_route(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            home = root / 'home'
            home.mkdir()
            proxy = root / 'dispatcher'
            config = {'codexBinary': '/bin/true', 'proxyPath': str(proxy)}
            with patch('pairing.dispatcher.Path.home', return_value=home):
                entry = install_web(config, '127.0.0.1', 3080, home=home)
            self.assertTrue((home / '.local/share/pockethelm/dsh/web_bridge.py').is_file())
            self.assertIn('web_bridge.py', entry.read_text())
            self.assertIn('pockethelm-dsh-web-v1', proxy.read_text())


if __name__ == '__main__':
    unittest.main()
