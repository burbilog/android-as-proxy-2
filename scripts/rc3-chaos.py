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
        peer_port = self.client_address[1]
        event("target_accepted", peer_port=peer_port)
        while True:
            op = None
            mode_name = None
            stage = "request_first_byte"
            try:
                first = sock.recv(1)
                if not first:
                    event("target_eof", op=op, mode=mode_name, stage=stage,
                          peer_port=peer_port)
                    return
                stage = "request_header"
                mode, op, size = HEADER.unpack(first + exact(sock, HEADER.size - 1))
                mode_name = mode.decode("ascii", errors="replace")
                stage = "request_validation"
                if size > MAX_PAYLOAD or mode not in (b"E", b"U", b"D", b"H", b"F"):
                    raise ValueError("invalid synthetic request")
                expected = payload(op, size)
                if mode == b"F":
                    # Target closes its sending direction first. It must
                    # still receive useful bytes AFTER the client's EOF.
                    stage = "target_first_fin"
                    sock.sendall(b"READY")
                    sock.shutdown(socket.SHUT_WR)
                    stage = "target_first_receive"
                    data = exact(sock, size)
                    if data != expected:
                        raise ValueError("target-first payload mismatch")
                    event("target_verified", op=op, mode="target_first", peer_port=peer_port,
                          bytes_received=size, wall_ns=time.time_ns())
                    return
                if mode == b"D":
                    stage = "download_send"
                    sock.sendall(expected)
                    continue
                if mode == b"U":
                    half = size // 2
                    stage = "upload_prefix_receive"
                    if exact(sock, half) != expected[:half]:
                        raise ValueError("partial upload integrity mismatch")
                    stage = "upload_ack_send"
                    sock.sendall(b"ACK")
                    event("target_upload_started", op=op, bytes=half)
                    stage = "upload_remainder_receive"
                    exact(sock, size - half)
                    raise ValueError("upload reset fixture unexpectedly completed")
                stage = "echo_receive"
                data = exact(sock, size)
                if data != expected:
                    raise ValueError("upload payload mismatch")
                if mode == b"H":
                    # Request EOF must propagate to the destination without
                    # preventing it from returning a later response.
                    stage = "client_first_eof"
                    if sock.recv(1) != b"":
                        raise ValueError("expected request EOF")
                    stage = "client_first_send"
                    sock.sendall(expected)
                    sock.shutdown(socket.SHUT_WR)
                    event("target_verified", op=op, mode="client_first", peer_port=peer_port,
                          bytes_sent=size, wall_ns=time.time_ns())
                    return
                stage = "echo_send"
                sock.sendall(expected)
            except (OSError, EOFError, ValueError) as exc:
                event("target_closed", op=op, mode=mode_name, stage=stage,
                      peer_port=peer_port, error_type=type(exc).__name__)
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


def greet(sock, on_stage=None):
    if on_stage:
        on_stage("socks_greeting_send")
    sock.sendall(b"\x05\x01\x00")
    if on_stage:
        on_stage("socks_greeting_reply")
    if exact(sock, 2) != b"\x05\x00":
        raise ValueError("invalid SOCKS greeting")


def connect_target(sock, args, on_stage=None):
    address = ipaddress.IPv4Address(args.target)
    if on_stage:
        on_stage("socks_connect_send")
    sock.sendall(b"\x05\x01\x00\x01" + address.packed + struct.pack("!H", args.target_port))
    if on_stage:
        on_stage("socks_connect_reply")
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


def echo(sock, op, size, on_stage=None):
    data = payload(op, size)
    if on_stage:
        on_stage("echo_send")
    sock.sendall(HEADER.pack(b"E", op, size) + data)
    if on_stage:
        on_stage("echo_receive")
    if exact(sock, size) != data:
        raise ValueError("echo integrity mismatch")




def operation(args, op, mode, size, pause):
    event("operation_start", op=op, mode=mode, size=size, pause_ms=int(pause * 1000))
    stage = "proxy_connect"

    def mark_stage(value):
        nonlocal stage
        stage = value

    try:
        with open_proxy(args) as sock:
            if mode == "incomplete":
                mark_stage("incomplete_handshake_send")
                sock.sendall(b"\x05")
                mark_stage("incomplete_handshake_wait")
                time.sleep(pause)
            elif mode == "invalid":
                mark_stage("invalid_method_send")
                sock.sendall(b"\x05\x01\x02")
                mark_stage("invalid_method_reply")
                if exact(sock, 2) != b"\x05\xff":
                    raise ValueError("invalid method unexpectedly accepted")
            else:
                greet(sock, mark_stage)
                if mode == "greeting":
                    mark_stage("greeting_hold")
                    time.sleep(pause)
                elif mode == "greeting_rst":
                    mark_stage("greeting_abort")
                    abort(sock)
                else:
                    connect_target(sock, args, mark_stage)
                    if mode == "upload_rst":
                        mark_stage("upload_rst_send")
                        sock.sendall(HEADER.pack(b"U", op, size) + payload(op, size // 2))
                        mark_stage("upload_rst_ack")
                        if exact(sock, 3) != b"ACK":
                            raise ValueError("partial upload not acknowledged")
                        mark_stage("upload_rst_abort")
                        abort(sock)
                    elif mode == "download_rst":
                        mark_stage("download_rst_send")
                        sock.sendall(HEADER.pack(b"D", op, size))
                        mark_stage("download_rst_receive")
                        exact(sock, 1)
                        mark_stage("download_rst_abort")
                        abort(sock)
                    else:
                        echo(sock, op, size, mark_stage)
                        if mode == "idle":
                            mark_stage("idle_hold")
                            time.sleep(pause)
                            echo(sock, op, size, mark_stage)
        event("operation_end", op=op, mode=mode, ok=True, stage="complete")
        return True
    except (OSError, EOFError, ValueError) as exc:
        event("operation_end", op=op, mode=mode, ok=False, stage=stage,
              error_type=type(exc).__name__, reason=str(exc))
        return False




def capacity(args, relay, label):
    held = []
    ok = False
    try:
        for index in range(64):
            sock = open_proxy(args)
            held.append(sock)
            greet(sock)
            if relay:
                connect_target(sock, args)
                echo(sock, 0x80000000 + index, 128)
        # All 64 sockets remain held, including the established relays.
        # Check the 65th request is not admitted, without treating a
        # timed-out reply as proof of a healthy saturation implementation.
        with open_proxy(args) as extra:
            try:
                greet(extra)
            except (EOFError, ConnectionResetError, BrokenPipeError):
                pass
            else:
                raise ValueError("65th greeting admitted")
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


def half_close_cases(rounds):
    """Keep the original first pair, reserve unique IDs for later pairs."""
    for index in range(rounds):
        yield "client_first", 0xFFFFFFFE - 2 * index
        yield "target_first", 0xFFFFFFFF - 2 * index


def half_close(args):
    """Every pair is required. Further observations never erase a failure."""
    results = []
    for mode, op in half_close_cases(args.half_close_rounds):
        stage = "proxy_connect"
        client_port = None

        def mark_stage(value):
            nonlocal stage
            stage = value

        try:
            data = payload(op, 4096)
            with open_proxy(args) as sock:
                client_port = sock.getsockname()[1]
                event("half_close_start", mode=mode, op=op, client_port=client_port,
                      wall_ns=time.time_ns())
                greet(sock, mark_stage)
                connect_target(sock, args, mark_stage)
                if mode == "client_first":
                    stage = "request_send"
                    sock.sendall(HEADER.pack(b"H", op, len(data)) + data)
                    stage = "request_fin"
                    sock.shutdown(socket.SHUT_WR)
                    stage = "response_receive"
                    if exact(sock, len(data)) != data:
                        raise ValueError("client-first response mismatch")
                    stage = "response_fin"
                    if sock.recv(1) != b"":
                        raise ValueError("client-first EOF missing")
                else:
                    stage = "request_header_send"
                    sock.sendall(HEADER.pack(b"F", op, len(data)))
                    stage = "ready_receive"
                    if exact(sock, 5) != b"READY":
                        raise ValueError("target-first READY mismatch")
                    stage = "target_fin"
                    if sock.recv(1) != b"":
                        raise ValueError("target-first EOF missing")
                    stage = "payload_send_after_fin"
                    sock.sendall(data)
                    stage = "payload_fin"
                    sock.shutdown(socket.SHUT_WR)
            event("half_close_client", mode=mode, op=op, ok=True,
                  client_port=client_port, wall_ns=time.time_ns())
            results.append(True)
        except (OSError, EOFError, ValueError) as exc:
            event("half_close_client", mode=mode, op=op, ok=False, reason=str(exc),
                  stage=stage, error_type=type(exc).__name__, client_port=client_port,
                  wall_ns=time.time_ns())
            results.append(False)
    event("half_close_summary", client_ok=all(results),
          cases=len(results), failures=results.count(False), target_evidence_required=True)
    return 0 if all(results) else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    serve = sub.add_parser("serve", help="serve synthetic lab payloads")
    serve.add_argument("--bind", default="127.0.0.1")
    serve.add_argument("--target-port", type=int, default=18888)
    for name in ("run", "half-close"):
        command = sub.add_parser(name)
        command.add_argument("--port", type=int, required=True, help="local SSH reverse SOCKS port")
        command.add_argument("--target", required=True, help="controlled private IPv4 test target")
        command.add_argument("--target-port", type=int, default=18888)
        command.add_argument("--timeout", type=float, default=5)
        command.add_argument("--settle", type=float, default=3)
        command.add_argument("--seed", type=int, default=20261129)
        command.add_argument("--rounds", type=int, default=10)
        command.add_argument("--concurrency", type=int, default=16)
        if name == "half-close":
            command.add_argument("--half-close-rounds", type=int, default=1,
                                 help="strict client-first/target-first pairs")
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
    if args.action == "half-close" and not 1 <= args.half_close_rounds <= 100:
        parser.error("half-close rounds must be 1..100")
    return workload(args) if args.action == "run" else half_close(args)


if __name__ == "__main__":
    sys.exit(main())
