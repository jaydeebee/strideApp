#!/usr/bin/env python3
"""
A stand-in for STRIDE's side of the bridge protocol (protocol/BRIDGE.md).

Listens for the bridge, authenticates it, supplies the FTMS values with the
X22i's limits, and simulates a treadmill that obeys the app at once. Prints
every message both ways, decoded. Type commands to play the person on the
belt, as with the sniffer:

  s <mph>  speed by hand      i <pct>  incline by hand
  p        console PAUSE      x        console or screen STOP
  r        console START      k        safety key pulled
  e        End on the screen  q        quit

PAUSE and STOP both hold the walk until START, and both tell the app
"paused" (02 02): Runna ends its workout on "stopped" (02 01). Only End
says stopped.

Usage:  python3 -I fake_stride.py --secret-file PATH [--port 5741]
"""
import argparse
import hashlib
import hmac
import os
import select
import socket
import struct
import sys
import threading
import time

PROTO = 1
MIN_KPH, MAX_KPH = 0.8, 19.31
MIN_GRADE, MAX_GRADE = -6.0, 40.0
START_KPH = 1.6


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def le16(v):
    return struct.pack("<H", v & 0xFFFF)


def treadmill_data(kph, grade, dist, elapsed):
    flags = (1 << 2) | (1 << 3) | (1 << 10)
    return (le16(flags) + le16(round(kph * 100)) + struct.pack("<I", int(dist))[:3]
            + struct.pack("<h", round(grade * 10)) + le16(0x7FFF) + le16(min(int(elapsed), 0xFFFF)))


class Treadmill:
    def __init__(self, send):
        self.send = send
        self.lock = threading.Lock()
        self.kph = 0.0
        self.target = 0.0
        self.grade = 0.0
        self.running = False
        self.held = False  # stopped by the person: only START resumes
        self.resume_kph = 0.0  # the speed before the stop
        self.session = False
        self.dist = 0.0
        self.elapsed = 0

    def status(self, b, what):
        log(f"   -> Machine Status: {what}  [{b.hex().upper()}]")
        self.send(f"NOTIFY 2ADA {b.hex().upper()}")

    def training(self, on, why):
        if self.session == on:
            return
        self.session = on
        log(f"   training status now {'Manual Mode' if on else 'Idle'} ({why})")
        self.send(f"NOTIFY 2AD3 {'000D' if on else '0001'}")

    def respond(self, op, result=1):
        self.send(f"NOTIFY 2AD9 80{op:02X}{result:02X}")

    def control_point(self, b):
        op = b[0]
        with self.lock:
            if op == 0x00:
                log("<- Request Control")
            elif op == 0x02 and len(b) >= 3:
                v = struct.unpack("<H", b[1:3])[0] / 100
                clamped = min(max(v, MIN_KPH), MAX_KPH)
                log(f"<- Set Target Speed {v:.2f} km/h = {v / 1.609344:.2f} mph"
                    + (f", clamped to {clamped:.2f}" if clamped != v else "")
                    + (", held: target only" if self.held else ""))
                if not self.held:
                    self.target = clamped
                if self.running:
                    self.kph = clamped
                self.status(b"\x05" + le16(round(clamped * 100)), "target speed changed")
            elif op == 0x03 and len(b) >= 3:
                v = struct.unpack("<h", b[1:3])[0] / 10
                clamped = min(max(v, MIN_GRADE), MAX_GRADE)
                log(f"<- Set Target Inclination {v:.1f}%"
                    + (f", clamped to {clamped:.1f}" if clamped != v else ""))
                self.grade = clamped
                self.status(b"\x06" + struct.pack("<h", round(clamped * 10)), "target incline changed")
            elif op == 0x07:
                if self.held:
                    log("<- Start: held, the person must press START")
                else:
                    log("<- Start: belt starts")
                    self.running = True
                    self.kph = self.target or START_KPH
                self.training(True, "the app started")
            elif op == 0x08:
                p = b[1] if len(b) > 1 else 0
                if p == 2:
                    log("<- Pause: held")
                    self.running, self.kph, self.held = False, 0.0, True
                else:
                    log("<- Stop: belt stops, walk ends")
                    self.running, self.kph, self.held = False, 0.0, False
                    self.training(False, "the app stopped")
            else:
                log(f"<- unsupported op {op:02X} [{b.hex().upper()}]")
                self.respond(op, 2)
                return
        self.respond(op)

    def console(self, line):
        c, _, arg = line.partition(" ")
        with self.lock:
            if c == "s" and arg:
                kph = float(arg) * 1.609344
                self.target = kph
                if self.running:
                    self.kph = kph
                log(f"console: speed {float(arg):.1f} mph by hand")
                self.status(b"\x05" + le16(round(kph * 100)), "target speed changed (by hand)")
            elif c == "i" and arg:
                self.grade = float(arg)
                log(f"console: incline {self.grade:.1f}% by hand")
                self.status(b"\x06" + struct.pack("<h", round(self.grade * 10)), "target incline changed (by hand)")
            elif c in ("p", "x", "k"):
                if self.running:
                    self.resume_kph = self.kph
                self.running, self.kph, self.held = False, 0.0, True
                what = {"p": "PAUSE", "x": "STOP", "k": "safety key"}[c]
                log(f"console: {what}, held until START")
                if c == "k":
                    self.status(b"\x03", "safety key")
                else:
                    self.status(b"\x02\x02", "paused by the user")
            elif c == "e":
                self.running, self.kph, self.held = False, 0.0, False
                log("screen: End, walk over")
                self.status(b"\x02\x01", "stopped by the user")
                self.training(False, "walk ended")
            elif c == "r":
                self.running, self.held = True, False
                self.kph = self.resume_kph or self.target or START_KPH
                self.target = self.kph
                log(f"console: START, belt {self.kph / 1.609344:.2f} mph")
                self.status(b"\x04", "started by the user")
            else:
                log("commands: s <mph>, i <pct>, p, x, r, k, e, q")

    def tick(self):
        with self.lock:
            if self.running:
                self.elapsed += 1
                self.dist += self.kph / 3.6
            b = treadmill_data(self.kph, self.grade, self.dist, self.elapsed)
        self.send(f"NOTIFY 2ACD {b.hex().upper()}")


def serve(conn, secret, commands):
    lock = threading.Lock()
    alive = {"rx": time.time(), "tx": time.time(), "up": False}

    def send(line):
        with lock:
            conn.sendall((line + "\n").encode())
            alive["tx"] = time.time()
        if not line.startswith(("NOTIFY 2ACD", "HB")):
            log(f"   => {line}")

    tm = Treadmill(send)
    nonce = os.urandom(16)
    send(f"STRIDE {PROTO} {nonce.hex().upper()}")
    buf = b""
    while True:
        r, _, _ = select.select([conn], [], [], 0.2)
        now = time.time()
        if r:
            data = conn.recv(4096)
            if not data:
                log("bridge closed the connection")
                return
            alive["rx"] = now
            buf += data
            while b"\n" in buf:
                raw, buf = buf.split(b"\n", 1)
                line = raw.decode(errors="replace").strip()
                if not line:
                    continue
                f = line.split()
                if f[0] == "HB":
                    continue
                log(f"<= {line}")
                if f[0] == "HELLO":
                    want = hmac.new(secret, nonce, hashlib.sha256).hexdigest().upper()
                    if len(f) < 4 or not hmac.compare_digest(want, f[3].upper()):
                        send("DENY auth")
                        return
                    if f[1] != str(PROTO):
                        send("DENY version")
                        return
                    send("OK")
                    alive["up"] = True
                    log(f"bridge firmware {f[2]} authenticated")
                    send("VALUE 2ACC " + (struct.pack("<II", (1 << 2) | (1 << 3) | (1 << 12), 0b11)).hex().upper())
                    send("VALUE 2AD4 " + (le16(round(MIN_KPH * 100)) + le16(round(MAX_KPH * 100)) + le16(10)).hex().upper())
                    send("VALUE 2AD5 " + (struct.pack("<hh", round(MIN_GRADE * 10), round(MAX_GRADE * 10)) + le16(5)).hex().upper())
                    send("VALUE 2AD3 0001")
                elif not alive["up"]:
                    continue
                elif f[0] == "CP" and len(f) > 1:
                    tm.control_point(bytes.fromhex(f[1]))
                elif f[0] == "BLE" and len(f) > 1 and f[1] == "DISCONNECTED":
                    with tm.lock:
                        tm.running, tm.kph = False, 0.0
                    tm.training(False, "app link dropped")
                    log("   app lost: belt stopped (rule 5)")
        while commands:
            line = commands.pop(0)
            if line == "q":
                return "quit"
            tm.console(line)
        if now - alive["rx"] > 3:
            log("nothing heard from the bridge for 3 s: link dead, belt stopped")
            return
        if alive["up"] and now - alive["tx"] >= 1:
            tm.tick()
        elif not alive["up"] and now - alive["tx"] >= 1:
            send("HB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=5741)
    ap.add_argument("--secret-file", required=True)
    a = ap.parse_args()
    secret = open(a.secret_file, "rb").read().strip()
    commands = []

    def read_stdin():
        for line in sys.stdin:
            line = line.strip()
            if line:
                commands.append(line)
    threading.Thread(target=read_stdin, daemon=True).start()

    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", a.port))
    srv.listen(1)
    log(f"fake STRIDE listening on port {a.port}")
    while True:
        conn, addr = srv.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        log(f"bridge connected from {addr[0]}")
        try:
            if serve(conn, secret, commands) == "quit":
                return
        except (ConnectionError, OSError) as e:
            log(f"connection error: {e}")
        finally:
            conn.close()


if __name__ == "__main__":
    main()
