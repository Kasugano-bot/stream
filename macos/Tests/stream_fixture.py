"""Serve a paced, local FLV fixture to the muted renderer tests. No public listener."""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import pathlib
import struct
import subprocess
import threading
import time


@contextmanager
def input_stream(file, loop):
    if not loop:
        with file.open("rb") as stream:
            yield stream
        return
    # Remux the generated sample at the source. Avoid storing a multi-gigabyte
    # repeat file or keeping the entire movie in RAM.
    with subprocess.Popen(["ffmpeg", "-nostdin", "-loglevel", "error", "-stream_loop", "-1",
                           "-i", str(file), "-map", "0:v:0", "-map", "0:a:0", "-c", "copy",
                           "-f", "flv", "pipe:1"], stdout=subprocess.PIPE) as process:
        try:
            yield process.stdout
        finally:
            process.terminate()
            process.stdout.close()
            try:
                process.wait(timeout=4)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def packets(file, loop=False):
    with input_stream(file, loop) as stream:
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
    parser.add_argument("--loop", action="store_true", help="remux repeated input with local FFmpeg")
    parser.add_argument("--burst", type=float, default=0.06)
    parser.add_argument("--preload", type=float, default=0.3)
    parser.add_argument("--seconds", type=int, default=10)
    parser.add_argument("--backup-delay", type=float, default=0.0, help="wait before sending the first backup byte")
    parser.add_argument("--interrupt", type=float, help="close the primary stream after N seconds")
    parser.add_argument("--flags", nargs="*", default=[])
    parser.add_argument("--optimized", action="store_true")
    args = parser.parse_args()
    if not 1 <= args.seconds <= 7200:
        parser.error("duration must be 1 to 7200 seconds")
    if args.burst <= 0 or args.preload < 0:
        parser.error("invalid delay")
    if subprocess.check_output(["osascript", "-e", "output muted of (get volume settings)"]).strip() != b"true":
        parser.error("mute the host before running renderer tests")
    if not 0 <= args.backup_delay <= 6:
        parser.error("invalid backup delay")
    if args.interrupt is not None and (args.flags or not (5 <= args.interrupt <= args.seconds - 6)):
        parser.error("an interruption needs at least 5 seconds before EOF, 6 seconds for recovery, and no flags")
    binary = pathlib.Path("macos/.build/Measure" if args.optimized else "macos/.build/Tests")
    if not binary.is_file():
        parser.error("run ./scripts/local-ci.sh test --macos first")
    if not args.file.is_file():
        parser.error("missing synthetic fixture")

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/backup.flv":
                time.sleep(args.backup_delay)
            self.send_response(200)
            self.send_header("Content-Type", "video/x-flv")
            self.send_header("Connection", "close")
            self.end_headers()
            start = time.monotonic()
            data = bytearray()
            last = 0
            try:
                for seconds, tag in packets(args.file, args.loop):
                    data.extend(tag)
                    if seconds < args.preload + last + args.burst:
                        continue
                    self.wfile.write(data)
                    data.clear()
                    last = seconds - args.preload
                    if args.interrupt is not None and self.path == "/fixture.flv" and last >= args.interrupt:
                        return
                    time.sleep(max(0, start + last - time.monotonic()))
                self.wfile.write(data)
            except (ConnectionResetError, BrokenPipeError):
                pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        addr = f"http://127.0.0.1:{server.server_port}/fixture.flv"
        try:
            action = "reconnect" if args.interrupt is not None else "play"
            subprocess.run([binary, action, addr, str(args.seconds), *args.flags], check=True, timeout=args.seconds * 1.2 + 30)
        finally:
            server.shutdown()
            worker.join()


if __name__ == "__main__":
    main()
