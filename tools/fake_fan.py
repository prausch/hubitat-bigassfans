#!/usr/bin/env python3
"""A pretend fan with a light, for testing the driver without one.

Speaks enough of the i6 protocol for queries, commits and pushes. Replies go out in
small pieces, and one field contains both bytes that SLIP has to escape.

    python3 tools/fake_fan.py            # then point a Hubitat device at this machine's IP
Standard input: "light 40", "light auto", "fan 3", "drop" (close all connections).
"""
import socket
import sys
import threading
import time

FAN, LIGHT, ALL = 1, 2, 0
state = {43: 0, 44: 0, 45: 0, 46: 0, 58: 0, 64: 0, 65: 0, 68: 0, 69: 0, 86: 2150}
FIELDS = {FAN: (43, 44, 45, 46, 58, 64, 65), LIGHT: (68, 69)}
clients, lock = [], threading.Lock()


def varint(n):
    out = bytearray()
    while n > 127:
        out.append(n & 127 | 128)
        n >>= 7
    return bytes(out + bytes([n]))


def num(field, value):
    return varint(field << 3) + varint(value)


def msg(field, body):
    return varint(field << 3 | 2) + varint(len(body)) + body


def decode(data):
    def read(i):
        n = shift = 0
        while True:
            b = data[i]
            i, n, shift = i + 1, n | (b & 127) << shift, shift + 7
            if b < 128:
                return n, i

    i = 0
    while i < len(data):
        key, i = read(i)
        value, i = read(i)
        if key & 7 == 2:
            value, i = data[i : i + value], i + value
        yield key >> 3, value


def frame(props):
    body = msg(2, msg(4, msg(2, props)))
    return b"\xc0" + body.replace(b"\xdb", b"\xdb\xdd").replace(b"\xc0", b"\xdb\xdc") + b"\xc0"


def send(conn, data, size=7):
    with lock:
        for i in range(0, len(data), size):
            conn.sendall(data[i : i + size])
            time.sleep(0.004)


def reply(conn, category):
    if category == ALL:
        send(conn, frame(msg(1, b"Test") + msg(2, b"Fake Haiku") + msg(7, b"3.3.7")))
        send(conn, frame(msg(17, num(1, 1) + num(4, 1)) + num(86, state[86])))
        # a field the driver ignores, full of bytes to escape
        send(conn, frame(msg(9, b"\xc0\xdb\xc0\xdc\xdb")))
    for cat in (FAN, LIGHT) if category == ALL else (category,):
        send(conn, frame(b"".join(num(f, state[f]) for f in FIELDS.get(cat, ()))))


def apply(changes, order=()):
    if 46 in changes and 43 in changes and list(order).index(46) < list(order).index(43):
        changes.pop(46)  # like the real firmware: speed before mode is ignored
    state.update(changes)
    if state[43] != 1:
        state[46] = 0
    state[45], state[64] = state[46] * 14, state[46] * 20
    light = {k for k in changes if k in (68, 69)}
    if 68 in changes and changes[68] == 0:
        state[69] = 0
    elif changes.get(68) == 1 and 69 not in changes and state[69] == 0:
        state[69] = 60
    print(time.strftime("%T"), "state", state, flush=True)
    for conn in clients[:]:  # a push names the mode only
        try:
            send(conn, frame(num(68, state[68]) if light else num(43, state[43])))
        except OSError:
            pass


def serve(conn):
    clients.append(conn)
    data = b""
    try:
        while chunk := conn.recv(4096):
            *frames, data = (data + chunk).split(b"\xc0")
            for raw in filter(None, frames):
                raw = raw.replace(b"\xdb\xdc", b"\xc0").replace(b"\xdb\xdd", b"\xdb")
                for kind, body in decode(dict(decode(raw))[2]):
                    if kind == 3:
                        reply(conn, dict(decode(body)).get(1, 0))
                    elif kind == 2:
                        pairs = list(decode(dict(decode(body))[3]))
                        print(time.strftime("%T"), "commit", pairs, flush=True)
                        apply(dict(pairs), [k for k, _ in pairs])
    except OSError:
        pass
    clients.remove(conn)
    conn.close()


def console():
    for line in sys.stdin:
        cmd, _, arg = line.strip().partition(" ")
        if cmd == "drop":
            for conn in clients[:]:
                conn.shutdown(socket.SHUT_RDWR)
        elif cmd == "light":
            apply({68: 2, 69: 35} if arg == "auto" else {68: int(arg) > 0 and 1 or 0, 69: int(arg)})
        elif cmd == "fan":
            apply({43: int(arg) > 0 and 1 or 0, 46: int(arg)}, (43, 46))


if __name__ == "__main__":
    server = socket.create_server(("", 31415))
    threading.Thread(target=console, daemon=True).start()
    print("listening on 31415", flush=True)
    while True:
        threading.Thread(target=serve, args=(server.accept()[0],), daemon=True).start()
