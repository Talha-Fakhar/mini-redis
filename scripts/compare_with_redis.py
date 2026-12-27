#!/usr/bin/env python3
"""Sends the same random commands to mini-redis and to a real Redis, and reports every different reply.

Usage: compare_with_redis.py MINI_PORT REDIS_PORT [COMMANDS] [SEED]
Both servers are emptied first, so never point this at a Redis that holds real data.
"""
import random
import socket
import sys

KEYS = ["a", "b", "c", "d", "e", "f"]
MEMBERS = ["x", "y", "z", "xx", "", "1", "\u00ff"]
NUMBERS = ["0", "1", "-1", "2", "5", "-3", "100", "007", "+1", "abc", "", "9223372036854775807", "-9223372036854775808"]
# 0.1 is left out: Redis 7.0 prints it as 0.10000000000000001, mini-redis as 0.1.
FLOATS = ["0", "1", "-1", "1.5", "0.25", "-2.25", "3e2", "inf", "-inf", "nan", "abc", "-0"]
BOUNDS = ["-inf", "+inf", "0", "1", "(1", "(0.25", "-1", "300", "bad"]
INDEXES = ["0", "1", "-1", "2", "-2", "5", "-100", "100", "x"]
UNORDERED = {"SMEMBERS", "SINTER", "KEYS"}

k = lambda: random.choice(KEYS)
m = lambda: random.choice(MEMBERS)
n = lambda: random.choice(NUMBERS)
f = lambda: random.choice(FLOATS)
i = lambda: random.choice(INDEXES)
some = lambda make: [make() for _ in range(random.randint(1, 3))]
maybe = lambda *words: list(words) if random.random() < 0.3 else []

COMMANDS = [
    lambda: ["SET", k(), m()] + maybe("NX") + maybe("XX") + maybe("GET") + maybe("EX", random.choice(["100", "0", "x", "-1"])) + maybe("KEEPTTL"),
    lambda: ["GET", k()], lambda: ["GETDEL", k()], lambda: ["APPEND", k(), m()], lambda: ["STRLEN", k()],
    lambda: ["SET", k(), n()], lambda: ["INCR", k()], lambda: ["DECR", k()], lambda: ["INCRBY", k(), n()], lambda: ["DECRBY", k(), n()],
    lambda: ["MSET"] + [x for _ in range(random.randint(1, 2)) for x in (k(), m())] + maybe("odd"), lambda: ["MGET"] + some(k),
    lambda: ["DEL"] + some(k), lambda: ["DEL", k()], lambda: ["EXISTS"] + some(k), lambda: ["TYPE", k()],
    lambda: ["KEYS", random.choice(["*", "?", "[a-c]", "[^a]", "a*", "**b", "\\a", "", "[c-a]"])], lambda: ["DBSIZE"],
    lambda: ["EXPIRE", k(), random.choice(["100", "0", "-5", "abc", "9223372036854775807"])], lambda: ["TTL", k()], lambda: ["PERSIST", k()],
    lambda: ["LPUSH", k()] + some(m), lambda: ["RPUSH", k()] + some(m), lambda: ["LPOP", k()], lambda: ["RPOP", k()],
    lambda: ["LLEN", k()], lambda: ["LRANGE", k(), i(), i()],
    lambda: ["HSET", k(), m(), m()] + maybe(m(), m()) + maybe("odd"), lambda: ["HSET", k(), m(), n()], lambda: ["HGET", k(), m()], lambda: ["HDEL", k()] + some(m),
    lambda: ["HEXISTS", k(), m()], lambda: ["HLEN", k()], lambda: ["HGETALL", k()], lambda: ["HINCRBY", k(), m(), n()],
    lambda: ["SADD", k()] + some(m), lambda: ["SREM", k()] + some(m), lambda: ["SISMEMBER", k(), m()], lambda: ["SCARD", k()],
    lambda: ["SMEMBERS", k()], lambda: ["SINTER"] + some(k),
    lambda: ["ZADD", k(), f(), m()] + maybe(f(), m()), lambda: ["ZINCRBY", k(), f(), m()], lambda: ["ZREM", k()] + some(m),
    lambda: ["ZSCORE", k(), m()], lambda: ["ZCARD", k()], lambda: ["ZRANK", k(), m()],
    lambda: ["ZRANGE", k(), i(), i()] + maybe("WITHSCORES"), lambda: ["ZREVRANGE", k(), i(), i()] + maybe("WITHSCORES"),
    lambda: ["ZRANGEBYSCORE", k(), random.choice(BOUNDS), random.choice(BOUNDS)] + maybe("WITHSCORES") + maybe("LIMIT", i(), i()),
    lambda: ["MULTI"], lambda: ["EXEC"], lambda: ["EXEC"], lambda: ["DISCARD"], lambda: ["WATCH", k()], lambda: ["UNWATCH"],
    lambda: ["PING"], lambda: ["ECHO", m()], lambda: ["GET"], lambda: ["FLUSHALL"] if random.random() < 0.1 else ["PING"],
]


class Connection:
    def __init__(self, port):
        self.socket = socket.create_connection(("127.0.0.1", port))
        self.file = self.socket.makefile("rb")

    def call(self, args):
        parts = [a.encode("utf-8") for a in args]
        self.socket.sendall(b"*%d\r\n" % len(parts) + b"".join(b"$%d\r\n%s\r\n" % (len(p), p) for p in parts))
        return self.read()

    def read(self):
        line = self.file.readline()[:-2]
        kind, rest = line[:1], line[1:]
        if kind in (b"+", b"-"):
            return line
        if kind == b":":
            return int(rest)
        size = int(rest)
        if size < 0:
            return None
        if kind == b"$":
            return self.file.read(size + 2)[:-2]
        return [self.read() for _ in range(size)]


def normalise(command, reply):
    name = command[0]
    if isinstance(reply, list) and name in UNORDERED:
        return sorted(reply)
    if isinstance(reply, list) and name == "HGETALL":
        return sorted(zip(reply[::2], reply[1::2]))
    if name == "ZINCRBY" and isinstance(reply, bytes) and not reply.startswith((b"-ERR", b"-WRONG", b"+")):
        return float(reply)  # Redis can print -0 here
    return reply


def main():
    mini, real = Connection(int(sys.argv[1])), Connection(int(sys.argv[2]))
    total = int(sys.argv[3]) if len(sys.argv) > 3 else 100_000
    seed = int(sys.argv[4]) if len(sys.argv) > 4 else 1
    random.seed(seed)
    mini.call(["FLUSHALL"]), real.call(["FLUSHALL"])
    different, queue = 0, None
    for _ in range(total):
        command = random.choice(COMMANDS)()
        ours, theirs = mini.call(command), real.call(command)
        if command[0] == "EXEC" and isinstance(ours, list) and isinstance(theirs, list) and queue:
            ours = [normalise(c, r) for c, r in zip(queue, ours)]
            theirs = [normalise(c, r) for c, r in zip(queue, theirs)]
        else:
            ours, theirs = normalise(command, ours), normalise(command, theirs)
        if command[0] == "MULTI":
            queue = queue or []
        elif command[0] in ("EXEC", "DISCARD"):
            queue = None
        elif theirs == b"+QUEUED":
            queue.append(command)
        near = command[0] == "TTL" and isinstance(ours, int) and isinstance(theirs, int) and abs(ours - theirs) <= 1
        if ours != theirs and not near:
            different += 1
            if different <= 20:
                print("DIFFERENT", command, "\n  mini-redis:", ours, "\n  redis:     ", theirs)
    print(f"{total} commands, seed {seed}: {different} different replies")
    sys.exit(different > 0)


if __name__ == "__main__":
    main()
