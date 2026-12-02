"""Exercise the synthetic target directly, independent of SSH or Android."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import socket
import threading
from types import SimpleNamespace
import unittest
from unittest import mock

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

    def test_target_reports_clean_eof_and_peer_acceptance(self):
        with self.socket():
            pass
        import time
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            with chaos.LOG_LOCK:
                rows = [json.loads(line) for line in self.output.getvalue().splitlines()]
            accepted = [row for row in rows if row.get("event") == "target_accepted"]
            eof = [row for row in rows if row.get("event") == "target_eof"]
            if accepted and eof:
                self.assertEqual(eof[-1]["stage"], "request_first_byte")
                self.assertEqual(eof[-1]["peer_port"], accepted[-1]["peer_port"])
                return
            time.sleep(0.01)
        self.fail("target did not record accepted connection and clean EOF")

    def test_operation_reports_stage_of_peer_reset(self):
        class ResetAfterConnect:
            def __init__(self):
                self.replies = [
                    b"\x05\x00",
                    b"\x05\x00\x00\x01",
                    b"\x7f\x00\x00\x01",
                    b"\x00\x00",
                ]

            def __enter__(self):
                return self

            def __exit__(self, exc_type, exc, traceback):
                return False

            def sendall(self, data):
                pass

            def recv(self, size):
                if self.replies:
                    return self.replies.pop(0)
                raise ConnectionResetError(104, "Connection reset by peer")

        original = chaos.open_proxy
        chaos.open_proxy = lambda args: ResetAfterConnect()
        try:
            result = chaos.operation(
                SimpleNamespace(target="127.0.0.1", target_port=1, timeout=1, port=1),
                15, "echo", 65536, 0.05,
            )
        finally:
            chaos.open_proxy = original
        self.assertFalse(result)
        with chaos.LOG_LOCK:
            rows = [json.loads(line) for line in self.output.getvalue().splitlines()]
        failure = [row for row in rows if row.get("event") == "operation_end"
                   and row.get("op") == 15][-1]
        self.assertEqual(failure["stage"], "echo_receive")
        self.assertEqual(failure["error_type"], "ConnectionResetError")

    def test_repeated_half_close_uses_unique_ids_and_checks_both_directions(self):
        args = SimpleNamespace(half_close_rounds=3)
        with mock.patch.object(chaos, "open_proxy", lambda _: self.socket()), \
                mock.patch.object(chaos, "greet"), mock.patch.object(chaos, "connect_target"):
            self.assertEqual(chaos.half_close(args), 0)
        with chaos.LOG_LOCK:
            rows = [json.loads(line) for line in self.output.getvalue().splitlines()]
        cases = [row for row in rows if row["event"] == "half_close_client"]
        self.assertEqual(len(cases), 6)
        self.assertEqual(len({row["op"] for row in cases}), 6)
        self.assertEqual({(row["mode"], row["op"]) for row in cases},
                         set(chaos.half_close_cases(3)))
        self.assertTrue(all(row["ok"] and row["client_port"] for row in cases))

    def test_half_close_failure_is_not_erased_by_later_cases(self):
        args = SimpleNamespace(half_close_rounds=2)
        calls = 0

        def connect(_):
            nonlocal calls
            calls += 1
            if calls == 1:
                raise ConnectionResetError("injected first-case failure")
            return self.socket()

        with mock.patch.object(chaos, "open_proxy", connect), \
                mock.patch.object(chaos, "greet"), mock.patch.object(chaos, "connect_target"):
            self.assertEqual(chaos.half_close(args), 1)
        with chaos.LOG_LOCK:
            rows = [json.loads(line) for line in self.output.getvalue().splitlines()]
        cases = [row for row in rows if row["event"] == "half_close_client"]
        self.assertEqual(len(cases), 4)
        self.assertEqual(cases[0]["stage"], "proxy_connect")
        self.assertFalse(cases[0]["ok"])
        self.assertTrue(all(row["ok"] for row in cases[1:]))

    def test_exact_rejects_truncated_message(self):
        a, b = socket.socketpair()
        with a, b:
            a.sendall(b"x")
            a.shutdown(socket.SHUT_WR)
            with self.assertRaises(EOFError):
                chaos.exact(b, 2)


if __name__ == "__main__":
    unittest.main()
