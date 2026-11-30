#!/usr/bin/env python3
"""Controlled LAN SOCKS5 workload. Python standard library, no production resets.

Run the target on a trusted lab host, and the client on the SSH relay.
The target understands only this synthetic protocol; no arbitrary proxying.
"""
import argparse
import concurrent.futures
import hashlib
import ipaddress
import json
import random
import select
import socket
import socketserver
import struct
import sys
import threading
import time

MAX_PAYLOAD = 512 * 1024
HEADER = struct.Struct("!cII")
START = time.monotonic()
LOG_LOCK = threading.Lock()


def event(kind, **fields):
    with LOG_LOCK:
        print(json.dumps(dict(event=kind, elapsed_ms=int((time.monotonic() - START) * 1000),
                              **fields), sort_keys=True), flush=True)


def exact(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise EOFError("short read: {}/{}".format(len(data), size))
        data.extend(chunk)
    return bytes(data)


def payload(op, size):
    pattern = hashlib.sha256(str(op).encode("ascii")).digest()
    return (pattern * ((size + len(pattern) - 1) // len(pattern)))[:size]


class Target(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        sock.settimeout(20)
        while True:
            op = None
            try:
                first = sock.recv(1)
                if not first:
                    return
                mode, op, size = HEADER.unpack(first + exact(sock, HEADER.size - 1))
                if size > MAX_PAYLOAD or mode not in (b"E", b"U", b"D", b"H", b"F"):
                    raise ValueError("invalid synthetic request")
                expected = payload(op, size)
                if mode == b"F":
                    # Target closes its sending direction first. It must
                    # still receive useful bytes AFTER the client's EOF.
                    sock.sendall(b"READY")
                    sock.shutdown(socket.SHUT_WR)
                    data = exact(sock, size)
                    if data != expected:
                        raise ValueError("target-first payload mismatch")
                    event("target_verified", op=op, mode="target_first")
                    return
                if mode == b"D":
                    sock.sendall(expected)
                    continue
                if mode == b"U":
                    half = size // 2
                    if exact(sock, half) != expected[:half]:
                        raise ValueError("partial upload integrity mismatch")
                    sock.sendall(b"ACK")
                    event("target_upload_started", op=op, bytes=half)
                    exact(sock, size - half)
                    raise ValueError("upload reset fixture unexpectedly completed")
                data = exact(sock, size)
                if data != expected:
                    raise ValueError("upload payload mismatch")
                if mode == b"H":
                    # Request EOF must propagate to the destination without
                    # preventing it from returning a later response.
                    if sock.recv(1) != b"":
                        raise ValueError("expected request EOF")
                    sock.sendall(expected)
                    sock.shutdown(socket.SHUT_WR)
                    event("target_verified", op=op, mode="client_first")
                    return
                sock.sendall(expected)
            except (OSError, EOFError, ValueError) as exc:
                event("target_closed", op=op, reason=type(exc).__name__)
                return


class LabTarget(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 128

    def __init__(self, address):
        self.slots = threading.BoundedSemaphore(96)
        super().__init__(address, Target)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            event("target_limit")
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


def greet(sock):
    sock.sendall(b"\x05\x01\x00")
    if exact(sock, 2) != b"\x05\x00":
        raise ValueError("invalid SOCKS greeting")


def connect_target(sock, args):
    address = ipaddress.IPv4Address(args.target)
    sock.sendall(b"\x05\x01\x00\x01" + address.packed + struct.pack("!H", args.target_port))
    version, reply, reserved, atyp = exact(sock, 4)
    if version != 5 or reply != 0 or reserved != 0:
        raise ValueError("SOCKS CONNECT rejected: {}".format(reply))
    if atyp == 1:
        exact(sock, 4)
    elif atyp == 4:
        exact(sock, 16)
    elif atyp == 3:
        exact(sock, exact(sock, 1)[0])
    else:
        raise ValueError("invalid SOCKS bound address")
    exact(sock, 2)


def open_proxy(args):
    sock = socket.create_connection(("127.0.0.1", args.port), timeout=args.timeout)
    sock.settimeout(args.timeout)
    return sock


def abort(sock):
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
    sock.close()


def echo(sock, op, size):
    data = payload(op, size)
    sock.sendall(HEADER.pack(b"E", op, size) + data)
    if exact(sock, size) != data:
        raise ValueError("echo integrity mismatch")


def operation(args, op, mode, size, pause):
    event("operation_start", op=op, mode=mode, size=size, pause_ms=int(pause * 1000))
    try:
        with open_proxy(args) as sock:
            if mode == "incomplete":
                sock.sendall(b"\x05")
                time.sleep(pause)
            elif mode == "invalid":
                sock.sendall(b"\x05\x01\x02")
                if exact(sock, 2) != b"\x05\xff":
                    raise ValueError("invalid method unexpectedly accepted")
            else:
                greet(sock)
                if mode == "greeting":
                    time.sleep(pause)
                elif mode == "greeting_rst":
                    abort(sock)
                else:
                    connect_target(sock, args)
                    if mode == "upload_rst":
                        sock.sendall(HEADER.pack(b"U", op, size) + payload(op, size // 2))
                        if exact(sock, 3) != b"ACK":
                            raise ValueError("partial upload not acknowledged")
                        abort(sock)
                    elif mode == "download_rst":
                        sock.sendall(HEADER.pack(b"D", op, size))
                        exact(sock, 1)
                        abort(sock)
                    else:
                        echo(sock, op, size)
                        if mode == "idle":
                            time.sleep(pause)
                            echo(sock, op, size)
        event("operation_end", op=op, mode=mode, ok=True)
        return True
    except (OSError, EOFError, ValueError) as exc:
        event("operation_end", op=op, mode=mode, ok=False, reason=str(exc))
        return False


def assert_held_quiet(held):
    """An EOF/reset or unsolicited byte means a held slot is no longer proven."""
    readable, _, exceptional = select.select(held, [], held, 0)
    if readable or exceptional:
        raise ValueError("held socket became readable/exceptional before release")


def capacity(args, relay, label):
    held = []
    ok = False
    started = time.monotonic()

    def establish(index):
        sock = open_proxy(args)
        try:
            greet(sock)
            if relay:
                connect_target(sock, args)
                echo(sock, 0x80000000 + index, 128)
            return sock
        except BaseException:
            sock.close()
            raise

    try:
        # Keep setup bounded and concurrent. A slow sequential setup can
        # outlive the target's 20-second idle timeout (or the SOCKS handshake
        # deadline), invalidating the assumption that all 64 are still held.
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
            futures = [pool.submit(establish, index) for index in range(64)]
            errors = []
            for future in futures:
                try:
                    held.append(future.result())
                except (OSError, EOFError, ValueError) as exc:
                    errors.append(exc)
            if errors:
                raise errors[0]
            event("capacity_setup", label=label, relay=relay, held=len(held),
                  setup_ms=int((time.monotonic() - started) * 1000))
            assert_held_quiet(held)
            # All 64 must remain held across the excess admission check.
            # Timeout is NOT evidence of successful rejection.
            with open_proxy(args) as extra:
                try:
                    greet(extra)
                except (EOFError, ConnectionResetError, BrokenPipeError):
                    pass
                else:
                    raise ValueError("65th greeting admitted")
            if relay:
                # Re-prove payload on every original socket after the
                # rejection, rather than count sockets that were once open.
                probes = [pool.submit(echo, sock, 0x81000000 + index, 128)
                          for index, sock in enumerate(held)]
                for probe in probes:
                    probe.result()
            assert_held_quiet(held)
        ok = True
    except (OSError, EOFError, ValueError) as exc:
        event("capacity_error", label=label, relay=relay, opened=len(held), reason=str(exc))
    finally:
        for sock in held:
            sock.close()
    event("capacity", label=label, relay=relay, held=len(held), ok=ok)
    return ok


def capacities(args, label):
    greeting = capacity(args, False, label)
    time.sleep(args.settle)
    relay = capacity(args, True, label)
    time.sleep(args.settle)
    return greeting and relay


def workload(args):
    rng = random.Random(args.seed)
    event("configuration", seed=args.seed, rounds=args.rounds, concurrency=args.concurrency,
          timeout=args.timeout, settle=args.settle, target=args.target, target_port=args.target_port,
          proxy_port=args.port)
    if not capacities(args, "baseline"):
        event("summary", ok=False, reason="baseline_capacity")
        return 1
    failures = 0
    # Generate all choices in the calling thread, not in scheduling order.
    # Limit submitted futures to one wave; no unbounded task queue.
    modes = ("echo", "echo", "idle", "incomplete", "invalid", "greeting",
             "greeting_rst", "upload_rst", "download_rst")
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        for wave in range(args.rounds):
            jobs = []
            for index in range(args.concurrency):
                op = wave * args.concurrency + index
                mode = rng.choice(modes)
                size = rng.choice((256, 4096, 65536, MAX_PAYLOAD))
                pause = rng.choice((0.01, 0.05, 0.15))
                jobs.append(pool.submit(operation, args, op, mode, size, pause))
            failures += sum(not job.result() for job in jobs)
            if failures:
                event("workload_stopped", wave=wave, failures=failures)
                break
    time.sleep(args.settle)
    recovered = capacities(args, "after_workload")
    ok = failures == 0 and recovered
    event("summary", ok=ok, failures=failures, recovered_capacity=recovered)
    return 0 if ok else 1


def wait_for_socket_closure(pending, timeout):
    deadline = time.monotonic() + timeout
    while pending:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("old sockets did not close within shared deadline")
        ready, _, _ = select.select(list(pending), [], [], remaining)
        for sock in ready:
            try:
                if sock.recv(1) != b"":
                    raise ValueError("unexpected data on held socket")
            except (ConnectionResetError, BrokenPipeError):
                pass
            pending.remove(sock)


def hold_until_disconnect(args):
    """Hold real admitted sockets; an external lab operator ends the SSH session.

    Never invokes an admin command. A common deadline covers observation
    of all old sockets. TCP EOF/reset is expected; silence is failure.
    """
    held = []
    pending = set()
    ok = False
    try:
        for index in range(args.concurrency):
            sock = open_proxy(args)
            held.append(sock)
            greet(sock)
            if index % 2:
                connect_target(sock, args)
                echo(sock, 0x90000000 + index, 4096)
        pending = set(held)
        event("held_ready", greetings=(len(held) + 1) // 2, relays=len(held) // 2)
        wait_for_socket_closure(pending, args.timeout)
        ok = True
    except (OSError, EOFError, ValueError) as exc:
        event("hold_error", reason=str(exc), pending=len(pending))
    finally:
        for sock in held:
            sock.close()
    event("hold_summary", ok=ok, held=len(held), pending=len(pending))
    return 0 if ok else 1


def half_close(args):
    """Strict separate R14 observation; target-first needs target evidence."""
    results = []
    for mode, op in (("client_first", 0xFFFFFFFE), ("target_first", 0xFFFFFFFF)):
        try:
            data = payload(op, 4096)
            with open_proxy(args) as sock:
                greet(sock)
                connect_target(sock, args)
                if mode == "client_first":
                    sock.sendall(HEADER.pack(b"H", op, len(data)) + data)
                    sock.shutdown(socket.SHUT_WR)
                    if exact(sock, len(data)) != data or sock.recv(1) != b"":
                        raise ValueError("client-first response mismatch")
                else:
                    sock.sendall(HEADER.pack(b"F", op, len(data)))
                    if exact(sock, 5) != b"READY" or sock.recv(1) != b"":
                        raise ValueError("target-first EOF missing")
                    sock.sendall(data)
                    sock.shutdown(socket.SHUT_WR)
            event("half_close_client", mode=mode, op=op, ok=True)
            results.append(True)
        except (OSError, EOFError, ValueError) as exc:
            event("half_close_client", mode=mode, op=op, ok=False, reason=str(exc))
            results.append(False)
    event("half_close_summary", client_ok=all(results),
          target_evidence_required=True)
    return 0 if all(results) else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    serve = sub.add_parser("serve", help="serve synthetic lab payloads")
    serve.add_argument("--bind", default="127.0.0.1")
    serve.add_argument("--target-port", type=int, default=18888)
    for name in ("run", "half-close", "capacity", "hold"):
        command = sub.add_parser(name)
        command.add_argument("--port", type=int, required=True, help="local SSH reverse SOCKS port")
        command.add_argument("--target", required=True, help="controlled private IPv4 test target")
        command.add_argument("--target-port", type=int, default=18888)
        command.add_argument("--timeout", type=float, default=5)
        command.add_argument("--settle", type=float, default=3)
        command.add_argument("--seed", type=int, default=20261129)
        command.add_argument("--rounds", type=int, default=10)
        command.add_argument("--concurrency", type=int, default=16)
    args = parser.parse_args()
    if not 1 <= args.target_port <= 65535:
        parser.error("invalid target port")
    address = ipaddress.IPv4Address(args.bind if args.action == "serve" else args.target)
    if not (address.is_loopback or address.is_private) or address.is_unspecified or address.is_multicast:
        parser.error("explicit private/loopback lab address required")
    if args.action == "serve":
        with LabTarget((str(address), args.target_port)) as target:
            event("target_ready", port=args.target_port)
            target.serve_forever()
        return 0
    if not (1 <= args.port <= 65535 and 0.1 <= args.timeout <= 30
            and 0 <= args.settle <= 300 and 1 <= args.rounds <= 100000
            and 1 <= args.concurrency <= 64):
        parser.error("invalid workload bounds")
    if args.action == "capacity":
        return 0 if capacities(args, "explicit") else 1
    if args.action == "hold":
        return hold_until_disconnect(args)
    return workload(args) if args.action == "run" else half_close(args)


if __name__ == "__main__":
    sys.exit(main())
