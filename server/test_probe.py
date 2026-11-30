"""Unit tests for the non-mutating SOCKS5 data-plane probe."""
import contextlib
import importlib.machinery
import importlib.util
import io
import json
import socket
import struct
import threading
import types
import unittest
from pathlib import Path
from unittest import mock

path = Path(__file__).with_name('aap2ctl')
loader = importlib.machinery.SourceFileLoader('aap2_probe', str(path))
spec = importlib.util.spec_from_loader(loader.name, loader)
aap = importlib.util.module_from_spec(spec)
loader.exec_module(aap)


def recv_exact(sock, length):
    data = bytearray()
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            raise EOFError('unexpected EOF in test peer')
        data.extend(chunk)
    return bytes(data)


class SocksConnectProbeTests(unittest.TestCase):
    def run_peer(self, host, target_port, mode, action, reply_code=0):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            listener.settimeout(2)
            port = listener.getsockname()[1]
            observed = {}
            errors = []

            def peer():
                try:
                    conn, _ = listener.accept()
                    with conn:
                        conn.settimeout(2)
                        observed['greeting'] = recv_exact(conn, 3)
                        conn.sendall(b'\x05')
                        conn.sendall(b'\x00')
                        head = recv_exact(conn, 4)
                        atyp = head[3]
                        if atyp == 1:
                            tail = recv_exact(conn, 6)
                        elif atyp == 4:
                            tail = recv_exact(conn, 18)
                        elif atyp == 3:
                            size = recv_exact(conn, 1)[0]
                            tail = bytes((size,)) + recv_exact(conn, size + 2)
                        else:
                            tail = b''
                        observed['request'] = head + tail
                        conn.sendall(b'\x05' + bytes((reply_code,)) +
                                     b'\x00\x01\x7f\x00\x00\x01\x00\x01')
                        if reply_code == 0:
                            action(conn, observed)
                except Exception as exc:
                    errors.append(exc)

            worker = threading.Thread(target=peer, daemon=True)
            worker.start()
            result = aap.socks_connect_probe(port, host, target_port, mode, 1.5)
            worker.join(3)
            self.assertFalse(worker.is_alive(), 'test SOCKS peer did not finish')
            self.assertEqual(errors, [])
            self.assertEqual(observed.get('greeting'), b'\x05\x01\x00')
            return result, observed

    @staticmethod
    def echo(conn, observed):
        payload = recv_exact(conn, len(b'AAP2-PROBE\x00') + 16)
        observed['payload'] = payload
        conn.sendall(payload[:4])
        conn.sendall(payload[4:])

    def test_echo_probe_verifies_exact_payload_and_target_address_encoding(self):
        cases = (
            ('192.0.2.9', b'\x01\xc0\x00\x02\x09'),
            ('2001:db8::1', b'\x04' + bytes.fromhex('20010db8000000000000000000000001')),
            ('relay.example', b'\x03\x0drelay.example'),
        )
        for host, encoded in cases:
            with self.subTest(host=host):
                result, observed = self.run_peer(host, 2222, 'echo', self.echo)
                self.assertEqual(result['status'], 'payload_ok')
                self.assertEqual(result['stage'], 'payload')
                self.assertEqual(observed['request'],
                                 b'\x05\x01\x00' + encoded + struct.pack('!H', 2222))
                self.assertEqual(len(observed['payload']), len(b'AAP2-PROBE\x00') + 16)
                self.assertTrue(observed['payload'].startswith(b'AAP2-PROBE\x00'))

    def test_domain_name_is_sent_to_android_for_socks5h_resolution(self):
        result, observed = self.run_peer('proxy-target.example', 443, 'echo', self.echo)
        self.assertEqual(result['status'], 'payload_ok')
        self.assertTrue(observed['request'].startswith(
            b'\x05\x01\x00\x03\x14proxy-target.example'))

    def test_ssh_banner_probe_accepts_only_ssh_2_banner(self):
        def banner(conn, observed):
            conn.sendall(b'SSH-2.0-OpenSSH_9.2')
            conn.sendall(b'\r\n')
        result, _ = self.run_peer('192.0.2.10', 22, 'ssh-banner', banner)
        self.assertEqual(result['status'], 'banner_ok')
        self.assertEqual(result['stage'], 'banner')

    def test_ssh_banner_probe_rejects_non_ssh_response(self):
        def banner(conn, observed):
            conn.sendall(b'HTTP/1.1 200 OK\r\n')
        result, _ = self.run_peer('192.0.2.10', 22, 'ssh-banner', banner)
        self.assertEqual(result['status'], 'banner_invalid')

    def test_connect_failure_is_reported_separately(self):
        result, observed = self.run_peer(
            'relay.example', 2222, 'echo', self.echo, reply_code=5)
        self.assertEqual(result['status'], 'connect_rejected')
        self.assertEqual(result['stage'], 'connect')
        self.assertEqual(result['connect_reply_code'], 5)
        self.assertNotIn('payload', observed)

    def test_malformed_connect_reply_is_rejected(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            port = listener.getsockname()[1]

            def peer():
                conn, _ = listener.accept()
                with conn:
                    recv_exact(conn, 3)
                    conn.sendall(b'\x05\x00')
                    head = recv_exact(conn, 4)
                    if head[3] == 3:
                        size = recv_exact(conn, 1)[0]
                        recv_exact(conn, size + 2)
                    elif head[3] == 1:
                        recv_exact(conn, 6)
                    elif head[3] == 4:
                        recv_exact(conn, 18)
                    conn.sendall(b'\x04\x00\x00\x01\x7f\x00\x00\x01\x00\x01')

            worker = threading.Thread(target=peer, daemon=True)
            worker.start()
            result = aap.socks_connect_probe(
                port, 'relay.example', 2222, 'echo', 1.0)
            worker.join(2)
            self.assertFalse(worker.is_alive())
            self.assertEqual(result['status'], 'connect_invalid')
            self.assertEqual(result['stage'], 'connect')

    def test_payload_mismatch_is_not_end_to_end_success(self):
        def mismatch(conn, observed):
            payload = recv_exact(conn, len(b'AAP2-PROBE\x00') + 16)
            conn.sendall(payload[:-1] + bytes((payload[-1] ^ 0xff,)))

        result, _ = self.run_peer(
            'relay.example', 2222, 'echo', mismatch)
        self.assertEqual(result['status'], 'payload_mismatch')
        self.assertEqual(result['stage'], 'payload')

    def test_partial_connect_reply_eof_is_not_success(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            port = listener.getsockname()[1]
            def peer():
                conn, _ = listener.accept()
                with conn:
                    recv_exact(conn, 3)
                    conn.sendall(b'\x05\x00')
                    head = recv_exact(conn, 4)
                    if head[3] == 3:
                        size = recv_exact(conn, 1)[0]
                        recv_exact(conn, size + 2)
                    elif head[3] == 1:
                        recv_exact(conn, 6)
                    elif head[3] == 4:
                        recv_exact(conn, 18)
                    conn.sendall(b'\x05\x00')
            worker = threading.Thread(target=peer, daemon=True)
            worker.start()
            result = aap.socks_connect_probe(port, 'relay.example', 22, 'echo', 1.0)
            worker.join(2)
            self.assertFalse(worker.is_alive())
            self.assertEqual(result['status'], 'connect_eof')

    def test_invalid_target_is_rejected_before_opening_socket(self):
        for host, port, mode in (
            ('', 22, 'echo'), ('bad host', 22, 'echo'), ('relay.example..', 22, 'echo'),
            ('relay.example', 0, 'echo'), ('relay.example', 22, 'invalid'),
            ('fe80::1%eth0', 22, 'echo'),
        ):
            with self.subTest(host=host, port=port, mode=mode), \
                 mock.patch.object(aap.socket, 'socket',
                                   side_effect=AssertionError('must not open socket')):
                with self.assertRaises(ValueError):
                    aap.socks_connect_probe(11010, host, port, mode, 1.0)

    def test_one_total_deadline_covers_greeting_connect_and_payload(self):
        class FakeSocket:
            def __init__(self):
                self.responses = [
                    b'\x05\x00',
                    b'\x05\x00\x00\x01',
                    b'\x7f\x00\x00\x01\x00\x01',
                    b'AAP2-PROBE\x00' + b'x' * 16,
                ]
                self.sent = []
            def __enter__(self):
                return self
            def __exit__(self, *unused):
                return False
            def settimeout(self, value):
                self.timeout = value
            def connect(self, address):
                self.address = address
            def sendall(self, data):
                self.sent.append(data)
            def recv(self, size):
                data = self.responses.pop(0)
                return data[:size]

        fake = FakeSocket()
        tick = [0.0]
        def monotonic():
            value = tick[0]
            tick[0] += 0.05
            return value
        with mock.patch.object(aap.socket, 'socket', return_value=fake), \
             mock.patch.object(aap.time, 'monotonic', side_effect=monotonic), \
             mock.patch.object(aap.secrets, 'token_bytes', return_value=b'x' * 16):
            result = aap.socks_connect_probe(11010, 'relay.example', 22, 'echo', 0.8)
        self.assertEqual(result['status'], 'payload_timeout')
        self.assertEqual(result['stage'], 'payload')


class ProbeCommandDataPlaneTests(unittest.TestCase):
    def invoke(self, args, observation):
        record = {'id': '000012', 'state': 'approved', 'remote_port': 11010}
        out = io.StringIO()
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', return_value=contextlib.nullcontext()), \
             mock.patch.object(aap, 'read_metadata', return_value=record), \
             mock.patch.object(aap, 'check_real_identity'), \
             mock.patch.object(aap, 'all_records', return_value=iter([record])), \
             mock.patch.object(aap, 'loopback_listeners', return_value={11010}), \
             mock.patch.object(aap, 'socks_connect_probe', return_value=observation) as probe, \
             contextlib.redirect_stdout(out):
            rc = aap.probe_enrollment(args)
        return rc, json.loads(out.getvalue()), probe

    def test_payload_success_is_the_only_connect_mode_success(self):
        args = types.SimpleNamespace(enrollment_id='000012', timeout=2.0, json=True,
                                     target_host='relay.example', target_port=2222, mode='echo')
        rc, result, probe = self.invoke(args, {
            'status': 'payload_ok', 'stage': 'payload', 'elapsed_ms': 9})
        self.assertEqual(rc, 0)
        self.assertTrue(result['ok'])
        self.assertTrue(result['end_to_end_verified'])
        self.assertEqual(result['target_mode'], 'echo')
        self.assertEqual(result['target_port'], 2222)
        probe.assert_called_once_with(11010, 'relay.example', 2222, 'echo', 2.0)

    def test_connect_failure_does_not_claim_end_to_end_verification(self):
        args = types.SimpleNamespace(enrollment_id='000012', timeout=2.0, json=True,
                                     target_host='relay.example', target_port=2222, mode='echo')
        rc, result, _ = self.invoke(args, {
            'status': 'connect_rejected', 'stage': 'connect', 'elapsed_ms': 9,
            'connect_reply_code': 5})
        self.assertEqual(rc, 1)
        self.assertFalse(result['ok'])
        self.assertFalse(result['end_to_end_verified'])

    def test_target_host_and_port_must_be_supplied_together(self):
        args = types.SimpleNamespace(enrollment_id='000012', timeout=2.0,
                                     target_host='relay.example', target_port=None, json=True)
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock') as lock:
            with self.assertRaises(aap.SetupError):
                aap.probe_enrollment(args)
            lock.assert_not_called()

    def test_mode_requires_an_explicit_target(self):
        args = types.SimpleNamespace(enrollment_id='000012', timeout=2.0,
                                     target_host=None, target_port=None, mode='ssh-banner')
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock') as lock:
            with self.assertRaises(aap.SetupError):
                aap.probe_enrollment(args)
            lock.assert_not_called()

    def test_cli_parses_end_to_end_probe_options(self):
        argv = ['aap2ctl', 'probe', '000012', '--target-host', 'relay.example',
                '--target-port', '2222', '--mode', 'ssh-banner', '--timeout', '3', '--json']
        with mock.patch.object(aap.sys, 'argv', argv), \
             mock.patch.object(aap, 'probe_enrollment', return_value=0) as probe:
            self.assertEqual(aap.main(), 0)
        args = probe.call_args.args[0]
        self.assertEqual(args.enrollment_id, '000012')
        self.assertEqual(args.target_host, 'relay.example')
        self.assertEqual(args.target_port, 2222)
        self.assertEqual(args.mode, 'ssh-banner')
        self.assertEqual(args.timeout, 3.0)
        self.assertTrue(args.json)


if __name__ == '__main__':
    unittest.main()
