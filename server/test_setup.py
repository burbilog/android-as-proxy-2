"""Read-only S1-A checks; no root privileges, useradd, chpasswd or sshd needed."""
import importlib.machinery
import contextlib
import io
import json
import importlib.util
from pathlib import Path
import tempfile
import os
import base64
import struct
import types
import unittest
from unittest import mock

path = Path(__file__).with_name('aap2ctl')
loader = importlib.machinery.SourceFileLoader('aap2_setup', str(path))
spec = importlib.util.spec_from_loader(loader.name, loader)
aap = importlib.util.module_from_spec(spec)
loader.exec_module(aap)


class SocksGreetingTests(unittest.TestCase):
    def probe_peer(self, reply, timeout=1.0):
        """Use only a disposable local TCP listener; no sshd or root needed."""
        import socket
        import threading
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen(1)
            listener.settimeout(2)
            port = listener.getsockname()[1]
            observed = []
            errors = []

            def peer():
                try:
                    conn, _ = listener.accept()
                    with conn:
                        conn.settimeout(2)
                        data = bytearray()
                        while len(data) < 3:
                            chunk = conn.recv(3 - len(data))
                            if not chunk:
                                break
                            data.extend(chunk)
                        observed.append(bytes(data))
                        reply(conn)
                except Exception as exc:
                    errors.append(exc)

            worker = threading.Thread(target=peer, daemon=True)
            worker.start()
            result = aap.socks_greeting(port, timeout)
            worker.join(3)
            self.assertFalse(worker.is_alive())
            self.assertEqual(errors, [])
            self.assertEqual(observed, [b'\x05\x01\x00'])
            return result

    def test_success_and_fragmented_response(self):
        def reply(conn):
            conn.sendall(b'\x05')
            conn.sendall(b'\x00')
        result = self.probe_peer(reply)
        self.assertEqual(result['status'], 'greeting_ok')
        self.assertEqual(result['stage'], 'greeting')

    def test_bad_version_and_auth_method(self):
        for response in (b'\x04\x00', b'\x05\xff', b'\x05\x02'):
            with self.subTest(response=response):
                self.assertEqual(self.probe_peer(lambda c: c.sendall(response))['status'],
                                 'greeting_invalid')

    def test_empty_and_partial_eof(self):
        for response in (b'', b'\x05'):
            with self.subTest(response=response):
                self.assertEqual(self.probe_peer(lambda c: c.sendall(response))['status'],
                                 'greeting_eof')

    def test_greeting_timeout_after_partial_response(self):
        def reply(conn):
            conn.sendall(b'\x05')
            # Wait for the client to close; no timing-dependent sleeps.
            self.assertEqual(conn.recv(1), b'')
        result = self.probe_peer(reply, timeout=0.2)
        self.assertEqual(result['status'], 'greeting_timeout')

    def test_tcp_refusal_timeout_and_generic_error(self):
        import socket
        for error, expected in ((ConnectionRefusedError(), 'tcp_refused'),
                                (socket.timeout(), 'tcp_timeout'),
                                (OSError(), 'tcp_error')):
            with self.subTest(expected=expected), mock.patch.object(aap.socket, 'socket') as factory:
                factory.return_value.__enter__.return_value.connect.side_effect = error
                result = aap.socks_greeting(11010)
                self.assertEqual(result['status'], expected)
                self.assertEqual(result['stage'], 'tcp')

    def test_total_deadline_is_not_reset_for_each_received_byte(self):
        with mock.patch.object(aap.time, 'monotonic',
                               side_effect=[0, 0.1, 0.2, 0.3, 0.4, 0.9, 0.95, 1.1, 1.1]), \
             mock.patch.object(aap.socket, 'socket') as factory:
            sock = factory.return_value.__enter__.return_value
            sock.recv.side_effect = [b'\x05', b'\x00']
            result = aap.socks_greeting(11010, 1.0)
            self.assertEqual(result['status'], 'greeting_timeout')
            self.assertEqual(sock.recv.call_count, 2)


class ProbeCommandTests(unittest.TestCase):
    def invoke(self, record, others=(), listener=None, status='greeting_ok'):
        out = io.StringIO()
        args = types.SimpleNamespace(enrollment_id=record['id'], timeout=2.0, json=True)
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', return_value=contextlib.nullcontext()), \
             mock.patch.object(aap, 'read_metadata', return_value=record), \
             mock.patch.object(aap, 'check_real_identity') as identity, \
             mock.patch.object(aap, 'all_records', return_value=iter([record, *others])), \
             mock.patch.object(aap, 'loopback_listeners', return_value=listener), \
             mock.patch.object(aap, 'socks_greeting', return_value={
                 'status': status, 'stage': 'greeting', 'elapsed_ms': 7}) as probe, \
             contextlib.redirect_stdout(out):
            result = aap.probe_enrollment(args)
        identity.assert_called_once_with(record, aap.GROUP_PROXY)
        probe.assert_called_once_with(record['remote_port'], 2.0)
        return result, json.loads(out.getvalue())

    def test_success_with_unknown_passive_state(self):
        record = {'id': '000012', 'state': 'approved', 'remote_port': 11010}
        rc, result = self.invoke(record)
        self.assertEqual(rc, 0)
        self.assertEqual(result['status'], 'greeting_ok')
        self.assertIsNone(result['listener_up'])
        self.assertFalse(result['end_to_end_verified'])
        self.assertTrue(result['ok'])

    def test_live_listener_is_not_a_successful_probe(self):
        record = {'id': '000012', 'state': 'approved', 'remote_port': 11010}
        rc, result = self.invoke(record, listener={11010}, status='greeting_eof')
        self.assertEqual(rc, 1)
        self.assertTrue(result['listener_up'])
        self.assertFalse(result['ok'])

    def test_revoked_history_does_not_reserve_port(self):
        record = {'id': '000012', 'state': 'approved', 'remote_port': 11010}
        other = {'id': '000013', 'state': 'revoked', 'remote_port': 11010}
        self.assertEqual(self.invoke(record, [other])[0], 0)

    def test_unapproved_removed_or_ambiguous_refused_before_network(self):
        for state, removed, duplicate in [('active', False, False),
                                          ('revoked', False, False),
                                          ('approved', True, False),
                                          ('approved', False, True)]:
            record = {'id': '000012', 'state': state, 'remote_port': 11010,
                      'proxy_removed': removed}
            other = {'id': '000013', 'state': 'expired', 'remote_port': 11010}
            with self.subTest(state=state, removed=removed, duplicate=duplicate), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', return_value=contextlib.nullcontext()), \
                 mock.patch.object(aap, 'read_metadata', return_value=record), \
                 mock.patch.object(aap, 'check_real_identity'), \
                 mock.patch.object(aap, 'all_records', return_value=iter([record, other] if duplicate else [record])), \
                 mock.patch.object(aap, 'socks_greeting') as probe:
                with self.assertRaises(aap.SetupError):
                    aap.probe_enrollment(types.SimpleNamespace(
                        enrollment_id=record['id'], timeout=2.0))
                probe.assert_not_called()

    def test_invalid_deadlines_refused(self):
        for value in (float('nan'), float('inf'), -1, 0, 31):
            with mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock') as lock, \
                 self.assertRaises(aap.SetupError):
                aap.probe_enrollment(types.SimpleNamespace(enrollment_id='000012', timeout=value))
            lock.assert_not_called()

    def test_probe_cli_json_both_flag_positions(self):
        for argv in (['aap2ctl', '-j', 'probe', '000012', '--timeout', '2'],
                     ['aap2ctl', 'probe', '000012', '--json', '--timeout', '2']):
            with mock.patch.object(aap.sys, 'argv', argv), \
                 mock.patch.object(aap, 'probe_enrollment', return_value=0) as probe:
                self.assertEqual(aap.main(), 0)
                args = probe.call_args.args[0]
                self.assertTrue(args.json)
                self.assertEqual(args.enrollment_id, '000012')
                self.assertEqual(args.timeout, 2.0)


class RestartCommandTests(unittest.TestCase):
    def fixture(self, stack, confirm=False):
        record = {'id': '000012', 'state': 'approved', 'remote_port': 11010,
                  'users': {aap.GROUP_PROXY: {'uid': 1234},
                            aap.GROUP_ENROLL: {'uid': 1236}}}
        user = types.SimpleNamespace(pw_uid=1234, pw_name='aap2p000012')
        def patch(name, **kwargs):
            return stack.enter_context(mock.patch.object(aap, name, **kwargs))
        patch('require_root')
        patch('state_lock', return_value=contextlib.nullcontext())
        patch('read_metadata', return_value=record)
        patch('check_real_identity', return_value=user)
        patch('all_records', return_value=[record])
        stack.enter_context(mock.patch.object(aap.pwd, 'getpwuid', return_value=user))
        stack.enter_context(mock.patch.object(aap.pwd, 'getpwall', return_value=[user]))
        patch('trusted_session_executables', return_value={(1, 2)})
        inode = patch('listener_inode', return_value=345)
        owner = patch('find_session_owner', return_value=(456, 789))
        identity = patch('session_owner', return_value=789)
        exited = patch('pidfd_exited', return_value=False)
        opened = stack.enter_context(mock.patch.object(aap.os, 'pidfd_open', return_value=55, create=True))
        sent = stack.enter_context(mock.patch.object(aap.signal, 'pidfd_send_signal', create=True))
        closed = stack.enter_context(mock.patch.object(aap.os, 'close'))
        numeric = stack.enter_context(mock.patch.object(aap.os, 'kill',
                                      side_effect=AssertionError('numeric kill forbidden')))
        out = stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
        args = types.SimpleNamespace(enrollment_id=record['id'], confirm=confirm, json=True)
        return types.SimpleNamespace(args=args, record=record, inode=inode,
                                     owner=owner, identity=identity, exited=exited,
                                     opened=opened, sent=sent, closed=closed, numeric=numeric, out=out)

    def test_default_inspection_never_sends_signal(self):
        with contextlib.ExitStack() as stack:
            f = self.fixture(stack)
            self.assertEqual(aap.restart_enrollment(f.args), 0)
            self.assertEqual(json.loads(f.out.getvalue())['status'], 'inspection_only')
            f.sent.assert_not_called()
            f.numeric.assert_not_called()
            f.closed.assert_called_once_with(55)

    def test_confirm_signals_only_pidfd_and_does_not_claim_recovery(self):
        with contextlib.ExitStack() as stack:
            f = self.fixture(stack, confirm=True)
            f.exited.side_effect = [False, False, True]
            self.assertEqual(aap.restart_enrollment(f.args), 0)
            f.opened.assert_called_once_with(456, 0)
            f.sent.assert_called_once_with(55, aap.signal.SIGTERM)
            f.numeric.assert_not_called()
            f.closed.assert_called_once_with(55)
            data = json.loads(f.out.getvalue())
            self.assertTrue(data['old_process_exited'])
            self.assertFalse(data['recovery_verified'])

    def test_pid_reuse_exit_or_listener_change_refuses_before_signal(self):
        for change in ('start', 'exit', 'inode', 'owner', 'last_identity'):
            with self.subTest(change=change), contextlib.ExitStack() as stack:
                f = self.fixture(stack, confirm=True)
                if change == 'start':
                    f.identity.return_value = 790
                elif change == 'exit':
                    f.exited.return_value = True
                elif change == 'inode':
                    f.inode.side_effect = [345, 346]
                elif change == 'owner':
                    f.owner.side_effect = [(456, 789), (457, 790)]
                else:
                    f.identity.side_effect = [789, None]
                with self.assertRaises(aap.SetupError):
                    aap.restart_enrollment(f.args)
                f.sent.assert_not_called()
                f.numeric.assert_not_called()
                f.closed.assert_called_once_with(55)

    def test_ambiguous_metadata_and_unapproved_device_refused(self):
        for reason in ('state', 'removed', 'duplicate_uid', 'duplicate_port'):
            with self.subTest(reason=reason), contextlib.ExitStack() as stack:
                f = self.fixture(stack, confirm=True)
                if reason == 'state':
                    f.record['state'] = 'active'
                elif reason == 'removed':
                    f.record['proxy_removed'] = True
                else:
                    other = {'id': '000013', 'state': 'approved',
                             'remote_port': 11011 if reason == 'duplicate_uid' else 11010,
                             'users': {aap.GROUP_PROXY: {'uid': 1234 if reason == 'duplicate_uid' else 1235}}}
                    stack.enter_context(mock.patch.object(aap, 'all_records',
                                                         return_value=[f.record, other]))
                with self.assertRaises(aap.SetupError):
                    aap.restart_enrollment(f.args)
                f.opened.assert_not_called()
                f.sent.assert_not_called()

    def test_duplicate_nss_or_temporary_uid_refused(self):
        for overlap in ('nss', 'temporary'):
            with self.subTest(overlap=overlap), contextlib.ExitStack() as stack:
                f = self.fixture(stack, confirm=True)
                if overlap == 'nss':
                    stack.enter_context(mock.patch.object(aap.pwd, 'getpwall',
                        return_value=[types.SimpleNamespace(pw_uid=1234, pw_name='aap2p000012'),
                                      types.SimpleNamespace(pw_uid=1234, pw_name='ordinary')]))
                else:
                    f.record['users'][aap.GROUP_ENROLL]['uid'] = 1234
                with self.assertRaises(aap.SetupError):
                    aap.restart_enrollment(f.args)
                f.sent.assert_not_called()
                f.opened.assert_not_called()

    def test_pidfd_open_failure_has_no_numeric_fallback(self):
        with contextlib.ExitStack() as stack:
            f = self.fixture(stack, confirm=True)
            f.opened.side_effect = OSError('not supported')
            with self.assertRaises(OSError):
                aap.restart_enrollment(f.args)
            f.sent.assert_not_called()
            f.numeric.assert_not_called()
            f.closed.assert_not_called()

    def test_kernel_listener_selection_is_exact_and_uid_checked(self):
        header = 'header\n'
        def row(addr, port, state, uid, inode):
            return '0: {}:{:04X} 00000000:0000 {} 0:0 0:0 0 {} 0 {}\n'.format(
                addr, port, state, uid, inode)
        valid = row('0100007F', 11010, '0A', 1234, 345)
        with mock.patch('builtins.open', return_value=io.StringIO(
                header + valid + row('0100007F', 11011, '0A', 1235, 346))):
            self.assertEqual(aap.listener_inode(11010, 1234), 345)
        for table in (header, header + valid + valid,
                      header + row('0100007F', 11010, '0A', 0, 345),
                      header + row('00000000', 11010, '0A', 1234, 345),
                      header + row('0100007F', 11010, '01', 1234, 345)):
            with mock.patch('builtins.open', return_value=io.StringIO(table)), self.assertRaises(aap.SetupError):
                aap.listener_inode(11010, 1234)

    def test_session_owner_requires_all_uids_executable_and_socket(self):
        path = Path('/proc/456')
        with mock.patch.object(aap, 'process_uids', return_value=(1234,) * 4) as uids, \
             mock.patch.object(Path, 'stat', return_value=types.SimpleNamespace(st_dev=1, st_ino=2)) as exe, \
             mock.patch.object(aap, 'process_has_socket', return_value=True) as owns, \
             mock.patch.object(aap, 'process_start', return_value=789):
            self.assertEqual(aap.session_owner(path, 1234, 345, {(1, 2)}), 789)
            owns.return_value = False
            self.assertIsNone(aap.session_owner(path, 1234, 345, {(1, 2)}))
            owns.return_value = True
            exe.return_value.st_ino = 3
            self.assertIsNone(aap.session_owner(path, 1234, 345, {(1, 2)}))
            exe.return_value.st_ino = 2
            uids.return_value = (1234, 0, 1234, 1234)
            self.assertIsNone(aap.session_owner(path, 1234, 345, {(1, 2)}))


class AtomicFileTests(unittest.TestCase):
    def test_atomic_file_persists_content_and_syncs_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary, 'metadata.json')
            calls = []
            real_fsync = os.fsync

            def counting_fsync(fd):
                calls.append(fd)
                return real_fsync(fd)

            with mock.patch.object(aap.os, 'fsync', side_effect=counting_fsync):
                aap.atomic_json(target, {'state': 'active'})
                self.assertEqual(json.loads(target.read_text()), {'state': 'active'})
                self.assertEqual(len(calls), 2, 'file and containing directory must be fsynced')
                aap.atomic_json(target, {'state': 'approved'})
                self.assertEqual(json.loads(target.read_text()), {'state': 'approved'})
                self.assertEqual(len(calls), 4)


class CheckTests(unittest.TestCase):
    def test_policy_matches_expected_exactly(self):
        for role in (aap.GROUP_ENROLL, aap.GROUP_PROXY):
            checks = aap.Checks()
            aap.check_policy(checks, dict(aap.POLICY[role]), role)
            self.assertEqual(checks.failed, 0)

    def test_policy_fails_on_alternative_authorized_keys_source(self):
        actual = dict(aap.POLICY[aap.GROUP_PROXY])
        actual['authorizedkeysfile'] = '.ssh/authorized_keys'
        actual['allowtcpforwarding'] = 'yes'
        checks = aap.Checks()
        aap.check_policy(checks, actual, aap.GROUP_PROXY)
        self.assertEqual(checks.failed, 2)

    def test_doctor_non_root_is_read_only_and_fails(self):
        with mock.patch.object(aap.os, 'geteuid', return_value=1000), \
             mock.patch.object(aap.subprocess, 'run', side_effect=AssertionError('unexpected command')):
            self.assertEqual(aap.doctor(types.SimpleNamespace(enroll_user=None, proxy_user=None)), 1)

    def test_uid_floor_is_not_enough_by_itself(self):
        role = aap.GROUP_PROXY
        user = types.SimpleNamespace(pw_uid=1000, pw_gid=111, pw_shell='/usr/sbin/nologin')
        with mock.patch.object(aap.pwd, 'getpwnam', return_value=user), \
             mock.patch.object(aap.grp, 'getgrnam', return_value=types.SimpleNamespace(gr_gid=111)):
            checks = aap.Checks()
            self.assertIsNone(aap.managed_account(checks, 'testuser', role))
            self.assertGreater(checks.failed, 0)

    def test_uid_1001_but_wrong_group_rejected(self):
        role = aap.GROUP_PROXY
        user = types.SimpleNamespace(pw_uid=1001, pw_gid=111, pw_shell='/usr/sbin/nologin')
        with mock.patch.object(aap.pwd, 'getpwnam', return_value=user), \
             mock.patch.object(aap.grp, 'getgrnam', return_value=types.SimpleNamespace(gr_gid=200)), \
             mock.patch.object(aap.os, 'getgrouplist', return_value=[111]):
            checks = aap.Checks()
            self.assertIsNone(aap.managed_account(checks, 'testuser', role))
            self.assertGreater(checks.failed, 0)

    def test_roles_must_not_overlap(self):
        user = types.SimpleNamespace(pw_uid=1001, pw_gid=111, pw_shell='/usr/sbin/nologin')
        def groups(role):
            return types.SimpleNamespace(gr_gid=200 if role == aap.GROUP_PROXY else 201)
        with mock.patch.object(aap.pwd, 'getpwnam', return_value=user), \
             mock.patch.object(aap.grp, 'getgrnam', side_effect=groups), \
             mock.patch.object(aap.os, 'getgrouplist', return_value=[111, 200, 201]):
            checks = aap.Checks()
            self.assertIsNone(aap.managed_account(checks, 'testuser', aap.GROUP_PROXY))
            self.assertGreater(checks.failed, 0)

    def test_ssh_context_comma_injection_rejected_before_execution(self):
        with mock.patch.object(aap, 'command_output', side_effect=AssertionError('must not exec')):
            checks = aap.Checks()
            self.assertIsNone(aap.read_effective_config(checks, '/usr/sbin/sshd',
                'aap2dev', '127.0.0.1', 'localhost,addr=127.0.0.1', '127.0.0.1', 22))
            self.assertEqual(checks.failed, 1)

    def test_ssh_context_valid_parsing(self):
        output = 'authenticationmethods publickey\nauthorizedkeysfile /etc/ssh/aap2-authorized-keys/%u\n'
        with mock.patch.object(aap, 'command_output', return_value=output):
            checks = aap.Checks()
            actual = aap.read_effective_config(checks, '/usr/sbin/sshd',
                'aap2dev', '192.0.2.13', 'example.net', '127.0.0.1', 22)
            self.assertEqual(actual['authenticationmethods'], 'publickey')
            self.assertEqual(checks.failed, 0)

    def test_directory_symlink_refused(self):
        with tempfile.TemporaryDirectory() as d:
            folder = Path(d, 'real')
            folder.mkdir()
            link = Path(d, 'alias')
            link.symlink_to(folder, target_is_directory=True)
            checks = aap.Checks()
            self.assertFalse(aap.check_dir(checks, link, 0o755))
            self.assertEqual(checks.failed, 1)

    def test_hardlinked_upload_refused(self):
        with tempfile.TemporaryDirectory() as d:
            original = Path(d, 'original')
            original.write_text('x')
            linked = Path(d, 'linked')
            os.link(str(original), str(linked))
            checks = aap.Checks()
            st = linked.stat()
            self.assertFalse(aap.check_file(checks, linked, st.st_uid, st.st_gid, 0o600))
            self.assertEqual(checks.failed, 1)

    def test_username_injection_rejected(self):
        checks = aap.Checks()
        with mock.patch.object(aap.pwd, 'getpwnam', side_effect=AssertionError('must not reach NSS')):
            self.assertIsNone(aap.managed_account(checks, '--root', aap.GROUP_PROXY))
            self.assertEqual(checks.failed, 1)


class LifecycleTests(unittest.TestCase):
    def test_enroll_cli_accepts_missing_client_addr_without_guessing_phone_ip(self):
        argv = ['aap2ctl', 'enroll', 'Cruise2',
                '--server', 'ssh.example.net:22225', '--server-addr', '192.0.2.10']
        seen = []
        def fake_enroll(args):
            seen.append(args)
            return 0
        with mock.patch.object(aap.sys, 'argv', argv), \
             mock.patch.object(aap, 'enroll', side_effect=fake_enroll):
            self.assertEqual(aap.main(), 0)
        self.assertEqual(len(seen), 1)
        self.assertEqual(seen[0].client_addr, '198.51.100.1')
        self.assertEqual(seen[0].server_addr, '192.0.2.10')

    def test_enroll_simple_cli_defaults_to_loopback_probe(self):
        argv = ['aap2ctl', 'enroll', 'SpareAndroid',
                '--server', 'ssh.example.net:22225']
        with mock.patch.object(aap.sys, 'argv', argv), \
             mock.patch.object(aap, 'enroll', return_value=0) as handler:
            self.assertEqual(aap.main(), 0)
        args = handler.call_args.args[0]
        self.assertEqual(args.server_addr, '127.0.0.1')
        self.assertEqual(args.server_port, '22')
        self.assertEqual(args.client_addr, '198.51.100.1')
        self.assertEqual(args.client_host, 'unknown')

    def test_enroll_help_is_short_with_explicit_advanced_help(self):
        def help_text(option):
            argv = ['aap2ctl', 'enroll', option]
            with mock.patch.object(aap.sys, 'argv', argv), \
                 contextlib.redirect_stdout(io.StringIO()) as out:
                with self.assertRaises(SystemExit) as exc:
                    aap.main()
            self.assertEqual(exc.exception.code, 0)
            return out.getvalue()

        short = help_text('--help')
        extended = help_text('--help-all')
        self.assertIn('--server SERVER', short)
        self.assertNotIn('--manual-code', short)
        self.assertIn('--help-all', short)
        # The old two-field PIN mode is intentionally unavailable.
        argv = ['aap2ctl', 'enroll', 'Phone', '--server', 'example.net', '--manual-code']
        with mock.patch.object(aap.sys, 'argv', argv), \
             contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as exc:
                aap.main()
        self.assertEqual(exc.exception.code, 2)
        self.assertNotIn('--client-addr', short)
        self.assertNotIn('--server-addr', short)
        self.assertIn('--client-addr', extended)
        self.assertIn('--client-host', extended)
        self.assertIn('--server-addr', extended)
        self.assertIn('--server-port', extended)

    def test_activation_mod97_typo_detection_and_leading_zeros(self):
        code = aap.activation_code('000012', '0000000012').replace('-', '')
        self.assertEqual(len(code), 18)
        self.assertTrue(code.startswith('0000120000000012'))
        self.assertEqual(int(code) % 97, 1)
        # Any one changed decimal digit must fail before SSH authentication.
        for i in range(18):
            replacement = '0' if code[i] != '0' else '1'
            candidate = code[:i] + replacement + code[i + 1:]
            self.assertNotEqual(int(candidate) % 97, 1)
        # Any adjacent different digits exchanged must also fail.
        for i in range(17):
            if code[i] != code[i + 1]:
                candidate = code[:i] + code[i + 1] + code[i] + code[i + 2:]
                self.assertNotEqual(int(candidate) % 97, 1)

    def test_pin_always_ten_digits_including_leading_zeros(self):
        with mock.patch.object(aap.secrets, 'randbelow', return_value=12):
            self.assertEqual(aap.generate_pin(), '0000000012')
        with mock.patch.object(aap.secrets, 'randbelow', return_value=9999999999):
            self.assertEqual(aap.generate_pin(), '9999999999')

    def test_doctor_preflight_refuses_missing_cleanup_timer(self):
        with mock.patch.object(aap, 'timer_active', return_value=False), \
             mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'verified_dir'), \
             mock.patch.object(aap.grp, 'getgrnam',
                               return_value=types.SimpleNamespace(gr_gid=111)):
            with self.assertRaisesRegex(aap.SetupError, 'cleanup.timer'):
                aap.require_preflight()

    def test_mismatched_home_refuses_account_mutation(self):
        role = aap.GROUP_ENROLL
        account = {'name': 'aap2e123456abcdef', 'uid': 1001, 'gid': 222,
                   'home': '/', 'verified': True}
        record = {'users': {role: account}}
        user = types.SimpleNamespace(pw_uid=1001, pw_gid=222,
                                     pw_dir='/home/someone', pw_shell='/usr/sbin/nologin',
                                     pw_name=account['name'])
        with mock.patch.object(aap.pwd, 'getpwnam', return_value=user), \
             mock.patch.object(aap.grp, 'getgrnam',
                               return_value=types.SimpleNamespace(gr_gid=222)):
            with self.assertRaisesRegex(aap.SetupError, 'NSS identity changed'):
                aap.check_real_identity(record, role)

    def test_unverified_uid_never_allows_modification(self):
        role = aap.GROUP_ENROLL
        record = {'users': {role: {'name': 'aap2e123456abcdef',
                  'uid': 1001, 'gid': 222, 'home': '/', 'verified': False}}}
        with mock.patch.object(aap.pwd, 'getpwnam',
                               side_effect=AssertionError('NSS MUST NOT be consulted')):
            with self.assertRaisesRegex(aap.SetupError, 'MANUAL repair'):
                aap.check_real_identity(record, role)

    def make_enroll_fixture(self, directory, *, crash=None):
        """Mock only external root-system mutations; use real JSON writes."""
        state = Path(directory, 'state')
        state.mkdir()
        created = {}
        events = []
        enrollment_id = '000012'

        def getpwnam(name):
            if name not in created:
                raise KeyError(name)
            return created[name]

        def getgroup(role):
            return types.SimpleNamespace(gr_gid=222 if role == aap.GROUP_ENROLL else 223)

        def mutation(argv, input_text=None):
            if argv[0].endswith('/useradd'):
                with (state / enrollment_id / 'metadata.json').open() as source:
                    current = json.load(source)
                events.append(('useradd', argv[-1], current['state'],
                               current['users'][aap.GROUP_ENROLL]['verified'],
                               current['users'][aap.GROUP_PROXY]['verified']))
                if crash == argv[-1]:
                    raise aap.SetupError('simulated crash after reservation, before useradd')
                role = argv[argv.index('-g') + 1]
                uid = int(argv[argv.index('-u') + 1])
                gid = getgroup(role).gr_gid
                created[argv[-1]] = types.SimpleNamespace(
                    pw_uid=uid, pw_gid=gid, pw_dir=argv[argv.index('-d') + 1],
                    pw_shell='/usr/sbin/nologin', pw_name=argv[-1])
            elif argv[0].endswith('/chpasswd'):
                with (state / enrollment_id / 'metadata.json').open() as source:
                    current = json.load(source)
                events.append(('chpasswd', current['state'],
                               current['users'][aap.GROUP_ENROLL]['verified'],
                               current['users'][aap.GROUP_PROXY]['verified'],
                               input_text.endswith(':0000000012\n')))
                if crash == 'chpasswd':
                    raise aap.SetupError('simulated crash during activation')
            else:
                self.fail('unexpected system mutation: {}'.format(argv))

        def directory_create(path, mode):
            path.mkdir(mode=mode)

        args = types.SimpleNamespace(device_name='TC21', server='example.net:22222',
             client_addr='192.0.2.17', server_addr='192.0.2.20',
             server_port='22', client_host='test-client.invalid')
        stack = contextlib.ExitStack()
        stack.enter_context(mock.patch.object(aap, 'STATE', state))
        stack.enter_context(mock.patch.object(aap, 'require_preflight', return_value='/usr/sbin/sshd'))
        stack.enter_context(mock.patch.object(aap, 'require_root'))
        stack.enter_context(mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext))
        stack.enter_context(mock.patch.object(aap, 'all_records', return_value=iter(())))
        stack.enter_context(mock.patch.object(aap.pwd, 'getpwnam', side_effect=getpwnam))
        stack.enter_context(mock.patch.object(aap.grp, 'getgrnam', side_effect=getgroup))
        stack.enter_context(mock.patch.object(aap.os, 'getgrouplist',
                                              side_effect=lambda name, gid: [gid]))
        stack.enter_context(mock.patch.object(aap.secrets, 'randbelow', return_value=12))
        stack.enter_context(mock.patch.object(aap, 'unused_uid', side_effect=[1001, 1002]))
        stack.enter_context(mock.patch.object(aap, 'unused_port', return_value=11010))
        stack.enter_context(mock.patch.object(aap, 'new_root_dir', side_effect=directory_create))
        stack.enter_context(mock.patch.object(aap, 'make_chroot'))
        stack.enter_context(mock.patch.object(aap, 'new_file'))
        stack.enter_context(mock.patch.object(aap, 'verify_enrollment_policy'))
        stack.enter_context(mock.patch.object(aap, 'check_real_identity'))
        stack.enter_context(mock.patch.object(aap, 'timer_active', return_value=True))
        stack.enter_context(mock.patch.object(aap, 'call_mutation', side_effect=mutation))
        stack.enter_context(mock.patch.object(Path, 'glob', return_value=[]))
        return stack, state / enrollment_id / 'metadata.json', args, events

    def test_enrollment_reservation_precedes_account_creation_pin_last(self):
        with tempfile.TemporaryDirectory() as d:
            stack, meta_path, args, events = self.make_enroll_fixture(d)
            with stack, contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.enroll(args), 0)
            self.assertEqual(events[0][0], 'useradd')
            self.assertEqual(events[0][2], 'creating')
            self.assertEqual(events[0][3:], (False, False))
            self.assertEqual(events[1][0], 'useradd')
            self.assertEqual(events[1][3:], (True, False))
            self.assertEqual(events[2], ('chpasswd', 'active', True, True, True))
            state = json.loads(meta_path.read_text())
            self.assertEqual(state['state'], 'active')
            self.assertNotIn('0000000012', meta_path.read_text())
            self.assertIn('Phone activation code (type digits only): ' +
                              aap.activation_code('000012', '0000000012'), out.getvalue())
            text = out.getvalue()
            self.assertLess(text.index('PHONE -'), text.index('VERIFY SERVER -'))
            self.assertLess(text.index('VERIFY SERVER -'), text.index('ADMIN -'))
            self.assertEqual(text.count(aap.activation_code('000012', '0000000012')), 1)
            self.assertIn('Next: aap2ctl approve 000012', text)

    def test_default_enroll_uses_six_decimal_digits_and_single_code(self):
        with tempfile.TemporaryDirectory() as d:
            stack, meta_path, args, events = self.make_enroll_fixture(d)
            with stack, contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.enroll(args), 0)
            state = json.loads(meta_path.read_text())
            self.assertEqual(state['id'], '000012')
            self.assertGreaterEqual(state['expires_at'] - state['created_at'], 1200)
            self.assertIn('20 minutes', out.getvalue())
            self.assertEqual(state['users'][aap.GROUP_ENROLL]['name'], 'aap2e000012')
            self.assertEqual(state['users'][aap.GROUP_PROXY]['name'], 'aap2p000012')
            code = aap.activation_code('000012', '0000000012')
            self.assertIn('Phone activation code (type digits only): ' + code, out.getvalue())
            self.assertNotIn('One-time PIN (type all 10 digits):', out.getvalue())
            text = out.getvalue()
            self.assertLess(text.index('PHONE -'), text.index('VERIFY SERVER -'))
            self.assertLess(text.index('VERIFY SERVER -'), text.index('ADMIN -'))
            self.assertEqual(text.count(code), 1)  # Do not echo bearer code twice.
            self.assertIn('Server: example.net:22222', text)
            self.assertIn('Setup username: aap2e000012', text)
            self.assertIn('Enrollment ID: 000012', text)
            self.assertIn('Next: aap2ctl approve 000012', text)
            self.assertEqual(int(code.replace('-', '')) % 97, 1)
            self.assertEqual(len(code.replace('-', '')), 18)
            self.assertNotIn('0000000012', meta_path.read_text())
            self.assertEqual(events[2][0], 'chpasswd')
            self.assertTrue(aap.ID_RE.fullmatch('000012'))
            self.assertTrue(aap.ID_RE.fullmatch('123456abcdef'))
            self.assertFalse(aap.ID_RE.fullmatch('12345'))
            self.assertFalse(aap.ID_RE.fullmatch('ab12cd'))

    def test_json_enroll_always_emits_activation_code_once(self):
        with tempfile.TemporaryDirectory() as d:
            stack, meta_path, args, events = self.make_enroll_fixture(d)
            args.json = True
            with stack, contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.enroll(args), 0)
            data = json.loads(out.getvalue())
            invite = data['invitation']
            self.assertEqual(data['schema'], 1)
            self.assertEqual(data['command'], 'enroll')
            self.assertEqual(invite['enrollment_id'], '000012')
            self.assertEqual(invite['remote_port'], 11010)
            self.assertEqual(invite['server'], 'example.net:22222')
            self.assertEqual(invite['activation_code'],
                             aap.activation_code('000012', '0000000012'))
            self.assertNotIn('one_time_pin', invite)
            self.assertNotIn('0000000012', meta_path.read_text())
            self.assertEqual(out.getvalue().count(invite['activation_code']), 1)
            self.assertEqual(out.getvalue().count('\n'), 1)

    def test_crash_before_useradd_never_activates_pin(self):
        with tempfile.TemporaryDirectory() as d:
            stack, meta_path, args, events = self.make_enroll_fixture(
                d, crash='aap2e000012')
            with stack, self.assertRaises(aap.SetupError):
                aap.enroll(args)
            state = json.loads(meta_path.read_text())
            self.assertEqual(state['state'], 'creating')
            self.assertFalse(state['users'][aap.GROUP_ENROLL]['verified'])
            self.assertEqual(len(events), 1)
            self.assertNotIn('chpasswd', str(events))

    def test_crash_during_chpasswd_keeps_expiring_active_metadata(self):
        with tempfile.TemporaryDirectory() as d:
            stack, meta_path, args, events = self.make_enroll_fixture(d, crash='chpasswd')
            with stack, self.assertRaises(aap.SetupError):
                aap.enroll(args)
            state = json.loads(meta_path.read_text())
            self.assertEqual(state['state'], 'active')
            self.assertGreater(state['expires_at'], state['created_at'])
            self.assertNotIn('0000000012', meta_path.read_text())

    def test_cleanup_skips_broken_record_but_processes_other_expired_records(self):
        with tempfile.TemporaryDirectory() as d:
            state = Path(d, 'state')
            state.mkdir()
            bad = state / '111111111111'
            good = state / '222222222222'
            bad.mkdir()
            good.mkdir()
            user = 'aap2e222222222222'
            record = {'id': good.name, 'state': 'active', 'expires_at': 1,
                      'users': {aap.GROUP_ENROLL: {'name': user, 'uid': 1001,
                      'gid': 111, 'home': '/', 'verified': True}}}
            calls = []

            def read(enrollment_id):
                if enrollment_id == bad.name:
                    raise aap.SetupError('corrupt metadata')
                return record

            def call(argv, input_text=None):
                calls.append(tuple(argv))

            with mock.patch.object(aap, 'STATE', state), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'verified_dir'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'read_metadata', side_effect=read), \
                 mock.patch.object(aap, 'check_real_identity'), \
                 mock.patch.object(aap, 'call_mutation', side_effect=call), \
                 mock.patch.object(aap.subprocess, 'run',
                                   return_value=types.SimpleNamespace(returncode=1)), \
                 mock.patch.object(aap, 'remove_chroot'), \
                 mock.patch.object(aap, 'atomic_json'), \
                 contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(aap.cleanup(None), 1)
            self.assertEqual(calls[0], ('/usr/sbin/usermod', '-L', user))
            self.assertEqual(calls[1], ('/usr/sbin/userdel', user))
            self.assertFalse(any('aap2p' in str(cmd) for cmd in calls))
            self.assertEqual(record['state'], 'expired')



class ApprovalTests(unittest.TestCase):
    @staticmethod
    def example_key(comment='aap2'):
        def field(data):
            return struct.pack('>I', len(data)) + data
        blob = field(b'ecdsa-sha2-nistp256') + field(b'nistp256') + \
            field(b'\x04' + b'\x00' * 64)
        value = 'ecdsa-sha2-nistp256 ' + base64.b64encode(blob).decode('ascii')
        return (value + (' ' + comment if comment else '') + '\n').encode('ascii')

    def test_strict_p256_canonical_and_authorized_options(self):
        key = self.example_key()
        canonical = aap.canonical_public_key(key)
        self.assertEqual(canonical.encode('ascii'), self.example_key(''))
        record = {'remote_port': 11010}
        authorized = aap.authorized_line(record, canonical)
        self.assertEqual(authorized.count('\n'), 1)
        self.assertTrue(authorized.startswith(
            'restrict,port-forwarding,permitlisten="127.0.0.1:11010" '))

    def test_reject_ssh_authorized_keys_option_injection(self):
        key = self.example_key()
        for bad in (b'command="true" ' + key, b'no-pty ' + key,
                    key + key, key.replace(b' ', b'  ', 1),
                    key.replace(b'\n', b'\r\n'),
                    b'ssh-rsa AAAA\n', b'',
                    key + b'\x00', key[:-1],
                    key.replace(b'aap2', b'aap2;rm'),
                    b' ' * 1025):
            with self.subTest(bad=bad[:50]):
                with self.assertRaises(aap.SetupError):
                    aap.canonical_public_key(bad)

    def test_reject_wrong_curve_blob(self):
        def field(data):
            return struct.pack('>I', len(data)) + data
        blob = field(b'ecdsa-sha2-nistp256') + field(b'other') + \
            field(b'\x04' + b'\x00' * 64)
        line = b'ecdsa-sha2-nistp256 ' + base64.b64encode(blob) + b'\n'
        with self.assertRaisesRegex(aap.SetupError, 'structure'):
            aap.canonical_public_key(line)

    def test_metadata_blocks_unknown_state(self):
        with tempfile.TemporaryDirectory() as d:
            ident = '123456abcdef'
            root = Path(d) / ident
            root.mkdir()
            (root / 'metadata.json').write_text(json.dumps({
                'id': ident, 'state': 'unknown', 'expires_at': 9999,
                'users': {}}))
            with mock.patch.object(aap, 'STATE', Path(d)), \
                 mock.patch.object(aap, 'verified_dir'), \
                 mock.patch.object(aap, 'verified_file'):
                with self.assertRaises(aap.SetupError):
                    aap.read_metadata(ident)

    def test_expired_approved_status_kept_on_temp_cleanup(self):
        record = {
            'id': '123456abcdef', 'state': 'approved', 'temp_removed': False,
            'users': {aap.GROUP_ENROLL: {'name': 'aap2e123456abcdef'}}
        }
        with mock.patch.object(aap, 'check_real_identity'), \
             mock.patch.object(aap, 'call_mutation'), \
             mock.patch.object(aap, 'remove_account'), \
             mock.patch.object(aap, 'remove_chroot'), \
             mock.patch.object(aap, 'atomic_json'):
            aap.remove_temporary(record)
        self.assertTrue(record['temp_removed'])
        self.assertEqual(record['state'], 'approved')

    def test_loopback_listeners_passive_kernel_table_only(self):
        rows = [
            ' sl local_address rem_address st',
            '0: 0100007F:2B02 00000000:0000 0A',
            '1: 0100007F:2B03 00000000:0000 01',
            '2: 00000000:2B04 00000000:0000 0A',
            '3: 0100007F:2B05 00000000:0000 0A',
        ]
        with mock.patch('builtins.open', return_value=io.StringIO('\n'.join(rows))), \
             mock.patch.object(aap.socket, 'socket',
                               side_effect=AssertionError('no TCP probes')), \
             mock.patch.object(aap.subprocess, 'run',
                               side_effect=AssertionError('no external commands')):
            self.assertEqual(aap.loopback_listeners(), {11010, 11013})
        with mock.patch('builtins.open', side_effect=OSError('procfs unavailable')):
            self.assertIsNone(aap.loopback_listeners())

    def test_list_approved_down_and_unknown(self):
        record = {'id': '000012', 'state': 'approved',
                  'device_name': 'Phone', 'remote_port': 11010}
        for listeners, label, expected in ((set(), '(DOWN)', False),
                                           (None, '(UNKNOWN)', None)):
            with self.subTest(label=label), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'all_records', return_value=iter((record,))), \
                 mock.patch.object(aap, 'loopback_listeners', return_value=listeners), \
                 contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.list_enrollments(None), 0)
            self.assertIn('127.0.0.1:11010 ' + label, out.getvalue())
            with mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'all_records', return_value=iter((record,))), \
                 mock.patch.object(aap, 'loopback_listeners', return_value=listeners), \
                 contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.list_enrollments(types.SimpleNamespace(json=True)), 0)
            self.assertEqual(json.loads(out.getvalue())['devices'][0]['listener_up'],
                             expected)

    def test_list_shows_reserved_port_and_only_active_pin_expiry(self):
        records = [
            {'id': '000012', 'state': 'approved', 'device_name': 'Cruise2',
             'remote_port': 11010, 'expires_at': 1},
            {'id': '000013', 'state': 'active', 'device_name': 'New device',
             'remote_port': 11011, 'expires_at': 1794664800},
        ]
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
             mock.patch.object(aap, 'all_records', return_value=iter(records)), \
             mock.patch.object(aap, 'loopback_listeners', return_value={11010}), \
             contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(aap.list_enrollments(None), 0)
        text = output.getvalue()
        self.assertIn('AAP2 devices (2):', text)
        self.assertIn('Cruise2 [000012]  APPROVED  reserved SOCKS5 127.0.0.1:11010 (UP)',
                      text)
        self.assertIn('New device [000013]  ACTIVE  reserved SOCKS5 127.0.0.1:11011',
                      text)
        self.assertEqual(text.count('Temporary PIN expires:'), 1)
        self.assertIn('(UP)/(DOWN) = current loopback TCP listener',
                      text)
        self.assertNotIn('1970', text)  # Approved device key does NOT expire with PIN.

    def test_list_empty_explains_next_step(self):
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
             mock.patch.object(aap, 'all_records', return_value=iter(())), \
             contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(aap.list_enrollments(None), 0)
        self.assertIn('AAP2 devices: none', output.getvalue())
        self.assertIn('aap2ctl enroll --help', output.getvalue())

    def test_json_list_and_both_flag_positions(self):
        records = [
            {'id': '000012', 'state': 'approved', 'device_name': 'Cruise2',
             'remote_port': 11010, 'expires_at': 1},
            {'id': '000013', 'state': 'active', 'device_name': 'Pending',
             'remote_port': 11011, 'expires_at': 1794664800},
        ]
        for argv in (['aap2ctl', '-j', 'list'],
                     ['aap2ctl', 'list', '--json']):
            with self.subTest(argv=argv), \
                 mock.patch.object(aap.sys, 'argv', argv), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'all_records', side_effect=lambda: iter(records)), \
                 mock.patch.object(aap, 'loopback_listeners', return_value={11010}), \
                 contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.main(), 0)
            data = json.loads(out.getvalue())
            self.assertEqual(data['schema'], 1)
            self.assertEqual(data['command'], 'list')
            self.assertTrue(data['ok'])
            self.assertEqual(len(data['devices']), 2)
            self.assertEqual(data['devices'][0]['remote_port'], 11010)
            self.assertTrue(data['devices'][0]['listener_up'])
            self.assertNotIn('temporary_pin_expires_at', data['devices'][0])
            self.assertNotIn('online', data['devices'][0])
            self.assertEqual(data['devices'][1]['temporary_pin_expires_at'],
                             1794664800)
            self.assertNotIn('listener_up', data['devices'][1])
            self.assertEqual(out.getvalue().count('\n'), 1)

    def test_list_omits_revoked_by_default_and_all_shows_history(self):
        records = [
            {'id': '111111', 'state': 'revoked', 'device_name': 'Old',
             'remote_port': 11010, 'expires_at': 1},
            {'id': '222222', 'state': 'approved', 'device_name': 'Current',
             'remote_port': 11010, 'expires_at': 1},
        ]
        cases = [
            (['aap2ctl', 'list'], False, False),
            (['aap2ctl', 'list', '--all'], False, True),
            (['aap2ctl', '-j', 'list'], True, False),
            (['aap2ctl', 'list', '--json', '--all'], True, True),
        ]
        for argv, machine, full in cases:
            with self.subTest(argv=argv), \
                 mock.patch.object(aap.sys, 'argv', argv), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'all_records', side_effect=lambda: iter(records)), \
                 mock.patch.object(aap, 'loopback_listeners', return_value={11010}), \
                 contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(aap.main(), 0)
            text = out.getvalue()
            if machine:
                devices = json.loads(text)['devices']
                self.assertEqual([x['id'] for x in devices],
                                 ['111111', '222222'] if full else ['222222'])
                self.assertTrue(devices[-1]['listener_up'])
                if full:
                    self.assertNotIn('listener_up', devices[0])
            else:
                self.assertIn('Current [222222]  APPROVED  reserved SOCKS5 127.0.0.1:11010 (UP)', text)
                self.assertEqual('Old [111111]' in text, full)
                if full:
                    self.assertIn('Old [111111]  REVOKED  former SOCKS5 127.0.0.1:11010\n', text)

    def test_list_only_revoked_becomes_empty_until_all(self):
        records = [{'id': '111111', 'state': 'revoked', 'device_name': 'Old',
                    'remote_port': 11010, 'expires_at': 1}]
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
             mock.patch.object(aap, 'all_records', return_value=iter(records)), \
             contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(aap.list_enrollments(types.SimpleNamespace(all=False)), 0)
        self.assertIn('AAP2 devices: none', out.getvalue())

    def test_json_doctor_reports_failures_as_data(self):
        args = types.SimpleNamespace(json=True)
        with mock.patch.object(aap.os, 'geteuid', return_value=1000), \
             contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(aap.doctor(args), 1)
        result = json.loads(out.getvalue())
        self.assertEqual(result['command'], 'doctor')
        self.assertFalse(result['ok'])
        self.assertEqual(result['failures'], 1)
        self.assertEqual(result['checks'][0]['level'], 'fail')

    def test_json_print_config_template(self):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(aap.print_config(types.SimpleNamespace(json=True)), 0)
        data = json.loads(out.getvalue())
        self.assertTrue(data['ok'])
        self.assertTrue(data['manual_only'])
        self.assertIn('Match Group aap2-proxy', data['template'])

    def test_json_cleanup_empty_state(self):
        with tempfile.TemporaryDirectory() as d, \
             mock.patch.object(aap, 'STATE', Path(d)), \
             mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'verified_dir'), \
             mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
             contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(aap.cleanup(types.SimpleNamespace(json=True)), 0)
        self.assertEqual(json.loads(out.getvalue())['expired_ids'], [])

    def test_json_approve_and_revoke_preserve_confirmation(self):
        record = {
            'id': '000012', 'state': 'active', 'device_name': 'Cruise2',
            'expires_at': 9999999999, 'temp_removed': False, 'remote_port': 11010,
            'users': {
                aap.GROUP_ENROLL: {'name': 'aap2e000012'},
                aap.GROUP_PROXY: {'name': 'aap2p000012'},
            }
        }
        for action, rejected in ((aap.approve, 'N'), (aap.revoke, 'NOT REVOKE')):
            with self.subTest(action=action.__name__), \
                 mock.patch.object(aap, 'require_root'), \
                 mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
                 mock.patch.object(aap, 'read_metadata', return_value=record), \
                 mock.patch.object(aap, 'timer_active', return_value=True), \
                 mock.patch.object(aap, 'check_real_identity'), \
                 mock.patch.object(aap, 'snapshot_key',
                                   return_value=('ecdsa-sha2-nistp256 ABC\n', '256 SHA256:abc (ECDSA)')), \
                 mock.patch('builtins.input', return_value=rejected), \
                 mock.patch.object(aap, 'atomic_json',
                                   side_effect=AssertionError('must not mutate')), \
                 contextlib.redirect_stdout(io.StringIO()) as out, \
                 contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(action(types.SimpleNamespace(
                    enrollment_id='000012', json=True)), 1)
            data = json.loads(out.getvalue())
            self.assertFalse(data['ok'])
            self.assertEqual(data['status'], 'cancelled')
            self.assertEqual(data['command'], action.__name__)

    def test_json_parse_error_returns_single_object(self):
        with mock.patch.object(aap.sys, 'argv', ['aap2ctl', '-j', 'list', '--bad']), \
             contextlib.redirect_stdout(io.StringIO()) as out, \
             contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as exc:
                aap.main()
        self.assertEqual(exc.exception.code, 2)
        result = json.loads(out.getvalue())
        self.assertFalse(result['ok'])
        self.assertEqual(result['command'], 'cli')

    def test_revoke_requires_confirmation_before_key_change(self):
        record = {'id': '123456abcdef', 'state': 'approved', 'device_name': 'TC21',
                  'users': {aap.GROUP_PROXY: {'name': 'aap2p123456abcdef'}},
                  'remote_port': 11010}
        with mock.patch.object(aap, 'require_root'), \
             mock.patch.object(aap, 'state_lock', side_effect=contextlib.nullcontext), \
             mock.patch.object(aap, 'read_metadata', return_value=record), \
             mock.patch('builtins.input', return_value='N'), \
             mock.patch.object(aap, 'atomic_json',
                               side_effect=AssertionError('must not mutate')):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(aap.revoke(types.SimpleNamespace(
                    enrollment_id=record['id'])), 1)



if __name__ == '__main__':
    unittest.main()
