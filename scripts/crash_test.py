#!/usr/bin/env python3
"""Kills the server with SIGKILL while it is writing, restarts it, and checks that no confirmed write is lost.

Usage: crash_test.py [ROUNDS]   (build first, so that target/classes exists)
"""
import os
import pathlib
import random
import socket
import subprocess
import sys
import tempfile
import threading
import time

CLASSES = pathlib.Path(__file__).resolve().parent.parent / "target" / "classes"
PORT = 7311


def start(log):
    server = subprocess.Popen(["java", "-cp", str(CLASSES), "miniredis.Main", "--port", str(PORT), "--aof", log],
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    server.stdout.readline()
    return server


def read_number(client, replies, key):
    client.sendall(b"GET " + key + b"\r\n")
    if replies.readline() == b"$-1\r\n":
        return 0
    return int(replies.readline())


def main():
    rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 20
    log = os.path.join(tempfile.mkdtemp(), "crash.aof")
    confirmed = 0
    for number in range(rounds):
        server = start(log)
        client = socket.create_connection(("127.0.0.1", PORT))
        replies = client.makefile("rb")
        n, twin = read_number(client, replies, b"n"), read_number(client, replies, b"twin")
        assert n == twin, f"half a transaction was restored: {n} and {twin}"
        assert n >= confirmed, f"lost confirmed writes: {confirmed} were confirmed, {n} are left"
        threading.Timer(random.uniform(0.05, 0.6), server.kill).start()
        try:
            while True:
                client.sendall(b"MULTI\r\nINCR n\r\nINCR twin\r\nEXEC\r\n")
                for _ in range(4):
                    if not replies.readline():
                        raise ConnectionError
                n = int(replies.readline()[1:])
                if not replies.readline():
                    raise ConnectionError
                confirmed = n
        except (ConnectionError, ValueError):
            pass
        server.wait()
    print(f"{rounds} kills, {confirmed} confirmed transactions, none lost and none half done")


if __name__ == "__main__":
    main()
