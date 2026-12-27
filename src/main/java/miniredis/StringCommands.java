package miniredis;

import java.util.Locale;

final class StringCommands {
    private StringCommands() {}

    static void register(CommandTable table) {
        table.add("SET", -3, StringCommands::set);
        table.add("GET", 2, c -> c.out.bulk(c.db.get(c.args[1], String.class)));
        table.add("GETDEL", 2, StringCommands::getDel);
        table.add("MSET", -3, StringCommands::mset);
        table.add("MGET", -2, StringCommands::mget);
        table.add("APPEND", 3, StringCommands::append);
        table.add("STRLEN", 2, StringCommands::strlen);
        table.add("INCR", 2, c -> add(c, 1));
        table.add("DECR", 2, c -> add(c, -1));
        table.add("INCRBY", 3, c -> add(c, c.longArg(2)));
        table.add("DECRBY", 3, StringCommands::decrBy);
    }

    /** SET key value [NX | XX] [GET] [EX s | PX ms | EXAT s | PXAT ms | KEEPTTL] */
    private static void set(Call c) {
        boolean onlyIfMissing = false;
        boolean onlyIfPresent = false;
        boolean returnOld = false;
        boolean keepExpiry = false;
        String expiryOption = null;
        String expiryAmount = null;
        for (int i = 3; i < c.args.length; i++) {
            String option = c.args[i].toUpperCase(Locale.ROOT);
            switch (option) {
                case "NX" -> onlyIfMissing = true;
                case "XX" -> onlyIfPresent = true;
                case "GET" -> returnOld = true;
                case "KEEPTTL" -> keepExpiry = true;
                case "EX", "PX", "EXAT", "PXAT" -> {
                    if (expiryOption != null || i + 1 == c.args.length) {
                        throw CommandException.syntax();
                    }
                    expiryOption = option;
                    expiryAmount = c.args[++i];
                }
                default -> throw CommandException.syntax();
            }
        }
        if ((onlyIfMissing && onlyIfPresent) || (keepExpiry && expiryOption != null)) {
            throw CommandException.syntax();
        }
        Long deadline = expiryOption == null ? null : parseExpiry(c.db, expiryOption, expiryAmount);

        String key = c.args[1];
        String value = c.args[2];
        String old = returnOld ? c.db.get(key, String.class) : null;
        boolean exists = c.db.get(key) != null;
        boolean allowed = !(onlyIfMissing && exists) && !(onlyIfPresent && !exists);
        if (allowed) {
            c.db.put(key, value);
            if (deadline != null) {
                c.db.setExpiry(key, deadline);
                c.changedAs(key, "SET", key, value, "PXAT", Long.toString(deadline));
            } else if (keepExpiry) {
                c.changedAs(key, "SET", key, value, "KEEPTTL");
            } else {
                c.db.clearExpiry(key);
                c.changedAs(key, "SET", key, value);
            }
        }
        if (returnOld) {
            c.out.bulk(old);
        } else if (allowed) {
            c.out.ok();
        } else {
            c.out.bulk(null);
        }
    }

    private static long parseExpiry(Database db, String option, String text) {
        long amount = Call.parseLong(text);
        if (amount <= 0) {
            throw KeyCommands.invalidExpire("set");
        }
        long unit = option.startsWith("EX") ? 1000 : 1;
        return KeyCommands.deadline(db, amount, unit, !option.endsWith("AT"), "set");
    }

    /** Returns the value and deletes the key. Logged as a DEL, because a replay has nobody to return it to. */
    private static void getDel(Call c) {
        String key = c.args[1];
        String value = c.db.get(key, String.class);
        if (value != null) {
            c.db.remove(key);
            c.changedAs(key, "DEL", key);
        }
        c.out.bulk(value);
    }

    private static void mset(Call c) {
        if (c.args.length % 2 == 0) {
            throw new CommandException("ERR wrong number of arguments for 'mset' command");
        }
        for (int i = 1; i < c.args.length; i += 2) {
            c.db.put(c.args[i], c.args[i + 1]);
            c.db.clearExpiry(c.args[i]);
            c.server.touch(c.args[i]);
        }
        c.server.propagate(c.args);
        c.out.ok();
    }

    private static void mget(Call c) {
        c.out.array(c.args.length - 1);
        for (int i = 1; i < c.args.length; i++) {
            c.out.bulk(c.db.get(c.args[i]) instanceof String value ? value : null);
        }
    }

    private static void append(Call c) {
        String old = c.db.get(c.args[1], String.class);
        String value = old == null ? c.args[2] : old + c.args[2];
        if (value.length() > RespParser.MAX_BULK) {
            throw new CommandException("ERR string exceeds maximum allowed size");
        }
        c.db.put(c.args[1], value);
        c.changed(c.args[1]);
        c.out.integer(value.length());
    }

    private static void strlen(Call c) {
        String value = c.db.get(c.args[1], String.class);
        c.out.integer(value == null ? 0 : value.length());
    }

    private static void decrBy(Call c) {
        long amount = c.longArg(2);
        if (amount == Long.MIN_VALUE) {
            throw new CommandException("ERR decrement would overflow");
        }
        add(c, -amount);
    }

    private static void add(Call c, long amount) {
        String old = c.db.get(c.args[1], String.class);
        long result;
        try {
            result = Math.addExact(old == null ? 0 : Call.parseLong(old), amount);
        } catch (ArithmeticException e) {
            throw new CommandException("ERR increment or decrement would overflow");
        }
        c.db.put(c.args[1], Long.toString(result));
        c.changed(c.args[1]);
        c.out.integer(result);
    }
}
