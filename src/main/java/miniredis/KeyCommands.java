package miniredis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/** Commands that work on any key, whatever its type. */
final class KeyCommands {
    private KeyCommands() {}

    static void register(CommandTable table) {
        table.add("DEL", -2, KeyCommands::del);
        table.add("EXISTS", -2, KeyCommands::exists);
        table.add("TYPE", 2, c -> c.out.simple(typeName(c.db.get(c.args[1]))));
        table.add("KEYS", 2, KeyCommands::keys);
        table.add("DBSIZE", 1, c -> c.out.integer(c.db.size()));
        table.add("FLUSHALL", 1, KeyCommands::flush);
        table.add("FLUSHDB", 1, KeyCommands::flush);
        table.add("EXPIRE", 3, c -> expire(c, 1000, true));
        table.add("PEXPIRE", 3, c -> expire(c, 1, true));
        table.add("EXPIREAT", 3, c -> expire(c, 1000, false));
        table.add("PEXPIREAT", 3, c -> expire(c, 1, false));
        table.add("TTL", 2, c -> ttl(c, 1000));
        table.add("PTTL", 2, c -> ttl(c, 1));
        table.add("PERSIST", 2, KeyCommands::persist);
    }

    private static void del(Call c) {
        int removed = 0;
        for (int i = 1; i < c.args.length; i++) {
            if (c.db.remove(c.args[i])) {
                c.changedAs(c.args[i], "DEL", c.args[i]);
                removed++;
            }
        }
        c.out.integer(removed);
    }

    private static void exists(Call c) {
        int found = 0;
        for (int i = 1; i < c.args.length; i++) {
            if (c.db.get(c.args[i]) != null) {
                found++;
            }
        }
        c.out.integer(found);
    }

    private static void keys(Call c) {
        List<String> found = new ArrayList<>();
        for (String key : c.db.keys()) {
            if (!c.db.isExpired(key) && Glob.matches(c.args[1], key)) {
                found.add(key);
            }
        }
        c.out.bulks(found);
    }

    private static void flush(Call c) {
        for (String key : c.db.keys()) {
            c.server.touch(key);
        }
        c.db.clear();
        c.server.propagate("FLUSHALL");
        c.out.ok();
    }

    private static void expire(Call c, long unit, boolean relative) {
        String key = c.args[1];
        long time = deadline(c.db, c.longArg(2), unit, relative, c.args[0]);
        if (c.db.get(key) == null) {
            c.out.integer(0);
            return;
        }
        if (time <= c.db.now() && !c.db.isLoading()) {
            c.db.remove(key);
            c.changedAs(key, "DEL", key);
        } else {
            c.db.setExpiry(key, time);
            c.changedAs(key, "PEXPIREAT", key, Long.toString(time));
        }
        c.out.integer(1);
    }

    /** Converts a client's expiry argument to an absolute time in milliseconds. */
    static long deadline(Database db, long amount, long unit, boolean relative, String command) {
        try {
            long millis = Math.multiplyExact(amount, unit);
            return relative ? Math.addExact(millis, db.now()) : millis;
        } catch (ArithmeticException e) {
            throw invalidExpire(command);
        }
    }

    static CommandException invalidExpire(String command) {
        return new CommandException("ERR invalid expire time in '" + command.toLowerCase(java.util.Locale.ROOT) + "' command");
    }

    private static void ttl(Call c, long unit) {
        if (c.db.get(c.args[1]) == null) {
            c.out.integer(-2);
            return;
        }
        Long time = c.db.expiryOf(c.args[1]);
        c.out.integer(time == null ? -1 : (time - c.db.now() + unit / 2) / unit);
    }

    private static void persist(Call c) {
        boolean removed = c.db.get(c.args[1]) != null && c.db.clearExpiry(c.args[1]);
        if (removed) {
            c.changed(c.args[1]);
        }
        c.out.bool(removed);
    }

    private static String typeName(Object value) {
        if (value == null) {
            return "none";
        } else if (value instanceof String) {
            return "string";
        } else if (value instanceof ArrayDeque) {
            return "list";
        } else if (value instanceof LinkedHashMap) {
            return "hash";
        } else if (value instanceof LinkedHashSet) {
            return "set";
        } else if (value instanceof SortedSet) {
            return "zset";
        }
        return "searchindex";
    }
}
