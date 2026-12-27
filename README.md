# mini-redis

A Redis-compatible server written from scratch in Java, with a small full-text search engine inside. It works with the normal `redis-cli` and has no runtime dependencies.

```
$ redis-cli
127.0.0.1:6379> SET visits 41
OK
127.0.0.1:6379> INCR visits
(integer) 42
127.0.0.1:6379> SEARCH.ADD jobs 1 "Java backend developer in Toulouse"
(integer) 1
127.0.0.1:6379> SEARCH.ADD jobs 2 "React developer"
(integer) 1
127.0.0.1:6379> SEARCH.QUERY jobs "java developer"
1) "1"
2) "0.7704"
3) "2"
4) "0.2111"
```

## Run it

You need Java 17 or newer and Maven.

```
mvn package
java -jar target/mini-redis.jar
```

Without Maven:

```
javac -d target/classes src/main/java/miniredis/*.java
java -cp target/classes miniredis.Main
```

| Option | Default | Meaning |
|---|---|---|
| `--port` | 6379 | Port to listen on |
| `--host` | 127.0.0.1 | Address to listen on. There is no password, so keep it local |
| `--aof` | appendonly.aof | File that stores the data, or `off` |
| `--fsync` | everysec | `always`, `everysec` or `no` |

## Commands

| Group | Commands |
|---|---|
| Strings | `SET` (with `NX XX GET EX PX EXAT PXAT KEEPTTL`), `GET`, `GETDEL`, `MSET`, `MGET`, `APPEND`, `STRLEN`, `INCR`, `DECR`, `INCRBY`, `DECRBY` |
| Lists | `LPUSH`, `RPUSH`, `LPOP`, `RPOP`, `LLEN`, `LRANGE` |
| Hashes | `HSET`, `HGET`, `HDEL`, `HEXISTS`, `HLEN`, `HGETALL`, `HINCRBY` |
| Sets | `SADD`, `SREM`, `SISMEMBER`, `SCARD`, `SMEMBERS`, `SINTER` |
| Sorted sets | `ZADD`, `ZINCRBY`, `ZREM`, `ZSCORE`, `ZCARD`, `ZRANK`, `ZRANGE`, `ZREVRANGE`, `ZRANGEBYSCORE` |
| Keys | `DEL`, `EXISTS`, `TYPE`, `KEYS`, `EXPIRE`, `PEXPIRE`, `EXPIREAT`, `PEXPIREAT`, `TTL`, `PTTL`, `PERSIST`, `DBSIZE`, `FLUSHALL` |
| Transactions | `MULTI`, `EXEC`, `DISCARD`, `WATCH`, `UNWATCH` |
| Messages | `SUBSCRIBE`, `UNSUBSCRIBE`, `PUBLISH` |
| Search (not in Redis) | `SEARCH.ADD index id text`, `SEARCH.QUERY index words [LIMIT n]`, `SEARCH.DEL index id`, `SEARCH.LEN index` |

## How it works

```
sockets -> Selector -> RespParser -> CommandTable -> Database -> AppendOnlyFile -> replies
           '------------------ one thread, one loop ------------------'
```

- **One thread, no locks.** A Java NIO selector reports which sockets are ready. Commands run one after another, so each one is atomic.
- **The log is written before the replies go out.** Commands that arrive together share one disk write.
- **Expiry times are logged as absolute times**, and each expired key is logged as a `DEL`. Replaying the log later gives the same data.
- **Transactions are logged as one unit.** After a crash, a transaction is replayed completely or not at all.
- **Sorted sets use a skip list** that counts how many items each link jumps over, so finding a rank takes O(log n) steps.
- **Slow clients can't fill the memory.** The server stops reading from a client until it has taken its replies.
- **Search uses an inverted index and BM25 ranking.** A query only looks at documents that share a word with it.

## Tests

- `mvn test` runs 26 tests. One of them cuts the log file at every possible byte and checks what comes back.
- `scripts/compare_with_redis.py` sends the same random commands to this server and to a real Redis. In 500,000 commands against Redis 7.0.15, every reply matched. Scores such as `0.1` are left out, because that Redis version prints them as `0.10000000000000001`.
- `scripts/crash_test.py` kills the server with `kill -9` while it is writing. In 25 kills, no confirmed transaction was lost. This tests a crash of the program, not a power cut.

## Speed

`redis-benchmark` with 50 clients and 300,000 requests, on a shared 2-core Linux machine. Both servers had their log on with `everysec`. Values are thousands of requests per second over two runs (three for `ZADD`).

| Command | mini-redis | Redis 7.0.15 |
|---|---|---|
| SET | 119–121 | 111–119 |
| GET | 116–123 | 101–110 |
| INCR | 115–116 | 87–133 |
| LPUSH | 101–118 | 116 |
| ZADD | 64–72 | 88–92 |

For the simple commands the benchmark client is probably the limit, so read these as "similar", not "faster". `ZADD` is clearly slower than in Redis.

## Limits

- No replication, cluster, passwords, Lua scripts or eviction when memory is full.
- `BGREWRITEAOF` blocks other clients while it runs. Redis does it in a child process.
- Search has no stemming: "developer" does not find "developers". Words that appear in many documents are slower to search.
- Tested on Linux only.

## References

- [Redis protocol specification](https://redis.io/docs/latest/develop/reference/protocol-spec/)
- [Redis persistence](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)
- [CodeCrafters: build your own Redis](https://codecrafters.io/challenges/redis), the idea for the project

Built with the help of Claude, an AI assistant.
