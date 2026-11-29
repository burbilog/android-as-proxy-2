"""Exercise the synthetic target directly, independent of SSH or Android."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import socket
import threading
import unittest

spec = importlib.util.spec_from_file_location("chaos", Path(__file__).with_name("rc3-chaos.py"))
chaos = importlib.util.module_from_spec(spec)
spec.loader.exec_module(chaos)


class TargetTests(unittest.TestCase):
    def setUp(self):
        self.output = io.StringIO()
        self.redirect = contextlib.redirect_stdout(self.output)
        self.redirect.__enter__()
        self.target = chaos.LabTarget(("127.0.0.1", 0))
        self.thread = threading.Thread(target=self.target.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.target.shutdown()
        self.target.server_close()
        self.thread.join(5)
        self.redirect.__exit__(None, None, None)

    def socket(self):
        return socket.create_connection(self.target.server_address, timeout=3)

    def test_echo_integrity_and_multiple_requests(self):
        with self.socket() as sock:
            chaos.echo(sock, 1, 4096)
            chaos.echo(sock, 2, 65536)

    def test_active_upload_acknowledges_exact_prefix(self):
        with self.socket() as sock:
            sock.sendall(chaos.HEADER.pack(b"U", 3, 4096) + chaos.payload(3, 2048))
            self.assertEqual(chaos.exact(sock, 3), b"ACK")

    def test_client_first_fin_keeps_response_direction(self):
        with self.socket() as sock:
            data = chaos.payload(4, 4096)
            sock.sendall(chaos.HEADER.pack(b"H", 4, len(data)) + data)
            sock.shutdown(socket.SHUT_WR)
            self.assertEqual(chaos.exact(sock, len(data)), data)
            self.assertEqual(sock.recv(1), b"")

    def test_target_first_fin_keeps_receive_direction(self):
        with self.socket() as sock:
            data = chaos.payload(5, 4096)
            sock.sendall(chaos.HEADER.pack(b"F", 5, len(data)))
            self.assertEqual(chaos.exact(sock, 5), b"READY")
            self.assertEqual(sock.recv(1), b"")
            sock.sendall(data)
            sock.shutdown(socket.SHUT_WR)
        # A client send is not evidence of remote reception. Wait for the
        # target's structured completion event, not a fixed sleep.
        import time
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            with chaos.LOG_LOCK:
                rows = [json.loads(line) for line in self.output.getvalue().splitlines()]
            if any(row.get("event") == "target_verified" and row.get("op") == 5 for row in rows):
                return
            time.sleep(0.01)
        self.fail("target did not verify bytes after FIN")

    def test_exact_rejects_truncated_message(self):
        a, b = socket.socketpair()
        with a, b:
            a.sendall(b"x")
            a.shutdown(socket.SHUT_WR)
            with self.assertRaises(EOFError):
                chaos.exact(b, 2)


if __name__ == "__main__":
    unittest.main()
