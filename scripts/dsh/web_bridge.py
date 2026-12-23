"""Bidirectional stdio-to-TCP bridge for pockethelm-dsh-web-v1.

Exits promptly when the upstream HTTP/WebSocket server closes its end, avoiding
the ncat CLOSE-WAIT deadlock where idle HTTP/1.1 keep-alive closures never
propagate EOF back to the Android proxy.
"""
import os
import socket
import sys
import threading


def main():
    if len(sys.argv) != 3:
        sys.exit(2)
    host = sys.argv[1]
    port = int(sys.argv[2])
    sock = socket.create_connection((host, port), timeout=8)
    sock.settimeout(None)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def stdin_to_sock():
        try:
            while True:
                chunk = os.read(0, 32768)
                if not chunk:
                    break
                sock.sendall(chunk)
        except OSError:
            pass
        finally:
            try:
                sock.shutdown(socket.SHUT_WR)
            except OSError:
                pass

    threading.Thread(target=stdin_to_sock, daemon=True).start()
    try:
        while True:
            chunk = sock.recv(32768)
            if not chunk:
                break
            view = memoryview(chunk)
            while view:
                written = os.write(1, view)
                view = view[written:]
    except OSError:
        pass
    finally:
        try:
            sock.close()
        except OSError:
            pass
        os._exit(0)


if __name__ == '__main__':
    main()
