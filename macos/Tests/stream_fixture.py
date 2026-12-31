"""Serve a paced, local FLV fixture to the muted renderer tests. No public listener."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import pathlib
import struct
import subprocess
import threading
import time


def packets(file):
    with file.open("rb") as stream:
        header = stream.read(9)
        assert header[:3] == b"FLV"
        yield 0.0, header + stream.read(struct.unpack(">I", header[5:])[0] - 9 + 4)
        while True:
            tag = stream.read(11)
            if not tag:
                break
            assert len(tag) == 11
            n = int.from_bytes(tag[1:4], "big")
            assert n < 8 * 1024 * 1024
            ms = int.from_bytes(tag[4:7], "big") + (tag[7] << 24)
            data = stream.read(n + 4)
            assert len(data) == n + 4
            yield ms / 1000, tag + data


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("file", type=pathlib.Path)
    parser.add_argument("--burst", type=float, default=0.06)
    parser.add_argument("--preload", type=float, default=0.3)
    parser.add_argument("--seconds", type=int, default=10)
    parser.add_argument("--flags", nargs="*", default=[])
    parser.add_argument("--optimized", action="store_true")
    args = parser.parse_args()
    if args.burst <= 0 or args.preload < 0:
        parser.error("invalid delay")
    if subprocess.check_output(["osascript", "-e", "output muted of (get volume settings)"]).strip() != b"true":
        parser.error("mute the host before running renderer tests")
    binary = pathlib.Path("macos/.build/Measure" if args.optimized else "macos/.build/Tests")
    if not binary.is_file():
        parser.error("run ./scripts/local-ci.sh test --macos first")
    if not args.file.is_file():
        parser.error("missing synthetic fixture")

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Type", "video/x-flv")
            self.send_header("Connection", "close")
            self.end_headers()
            start = time.monotonic()
            data = bytearray()
            last = 0
            try:
                for seconds, tag in packets(args.file):
                    data.extend(tag)
                    if seconds < args.preload + last + args.burst:
                        continue
                    self.wfile.write(data)
                    data.clear()
                    last = seconds - args.preload
                    time.sleep(max(0, start + last - time.monotonic()))
                self.wfile.write(data)
            except (ConnectionResetError, BrokenPipeError):
                pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        addr = f"http://127.0.0.1:{server.server_port}/fixture.flv"
        try:
            subprocess.run([binary, "play", addr, str(args.seconds), *args.flags], check=True, timeout=args.seconds + 30)
        finally:
            server.shutdown()
            worker.join()


if __name__ == "__main__":
    main()
