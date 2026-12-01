from __future__ import annotations

import argparse
import socket
import ssl
import struct
import threading
from pathlib import Path


def _cnxn_packet() -> bytes:
    payload = b"host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,fixed_push_symlink_timestamp,abb_exec,remount_shell,track_app,sendrecv_v2,sendrecv_v2_brotli,sendrecv_v2_lz4,sendrecv_v2_zstd,sendrecv_v2_dry_run_send\x00"
    magic = 0x4E584E43  # CNXN
    return struct.pack("<IIIIII", magic, 0x01000001, 1048576, len(payload), sum(payload) & 0xFFFFFFFF, magic ^ 0xFFFFFFFF) + payload


def _make_ssl_ctx(cert_path: Path, key_path: Path) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
    return ctx


def _pump(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            data = src.recv(32768)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for fn in (lambda: dst.shutdown(socket.SHUT_WR), src.close, dst.close):
            try:
                fn()
            except OSError:
                pass


def main() -> None:
    ap = argparse.ArgumentParser(description="Local plaintext-to-mTLS ADB bridge for forwarded Wireless Debugging.")
    ap.add_argument("--listen", type=int, default=15565)
    ap.add_argument("--upstream", default="127.0.0.1:15561")
    ap.add_argument("--cert", required=True)
    ap.add_argument("--key", default=str(Path.home() / ".android" / "adbkey"))
    ap.add_argument("--test-cnxn", action="store_true")
    args = ap.parse_args()

    up_host, up_port_s = args.upstream.rsplit(":", 1)
    up_port = int(up_port_s)
    ctx = _make_ssl_ctx(Path(args.cert), Path(args.key))

    if args.test_cnxn:
        raw = socket.create_connection((up_host, up_port), timeout=4)
        tls = ctx.wrap_socket(raw)
        tls.settimeout(4)
        tls.sendall(_cnxn_packet())
        hdr = tls.recv(24)
        cmd, a0, a1, length, _, _ = struct.unpack("<IIIIII", hdr)
        banner = tls.recv(length) if length > 0 else b""
        print(f"CNXN_OK cmd={hdr[:4]!r} banner={banner.decode('utf-8', 'replace')}")
        tls.close()
        return

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", args.listen))
    srv.listen(16)
    print(f"MTLS_BRIDGE_READY 127.0.0.1:{args.listen} -> {up_host}:{up_port}", flush=True)

    while True:
        client, _ = srv.accept()
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

        def handle(c: socket.socket) -> None:
            try:
                raw = socket.create_connection((up_host, up_port), timeout=5)
                raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                tls = ctx.wrap_socket(raw)
                t1 = threading.Thread(target=_pump, args=(c, tls), daemon=True)
                t2 = threading.Thread(target=_pump, args=(tls, c), daemon=True)
                t1.start()
                t2.start()
            except Exception:
                try:
                    c.close()
                except OSError:
                    pass

        threading.Thread(target=handle, args=(client,), daemon=True).start()


if __name__ == "__main__":
    main()
