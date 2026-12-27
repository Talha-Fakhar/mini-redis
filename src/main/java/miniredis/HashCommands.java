package miniredis;

import java.util.LinkedHashMap;

final class HashCommands {
    private HashCommands() {}

    static void register(CommandTable table) {
        table.add("HSET", -4, HashCommands::set);
        table.add("HGET", 3, HashCommands::get);
        table.add("HDEL", -3, HashCommands::del);
        table.add("HEXISTS", 3, HashCommands::exists);
        table.add("HLEN", 2, HashCommands::length);
        table.add("HGETALL", 2, HashCommands::getAll);
        table.add("HINCRBY", 4, HashCommands::incrBy);
    }

    @SuppressWarnings("unchecked")
    private static LinkedHashMap<String, String> find(Call c) {
        return c.db.get(c.args[1], LinkedHashMap.class);
    }

    @SuppressWarnings("unchecked")
    private static LinkedHashMap<String, String> findOrCreate(Call c) {
        return c.db.getOrCreate(c.args[1], LinkedHashMap.class, LinkedHashMap::new);
    }

    private static void set(Call c) {
        if (c.args.length % 2 != 0) {
            throw new CommandException("ERR wrong number of arguments for 'hset' command");
        }
        LinkedHashMap<String, String> hash = findOrCreate(c);
        int added = 0;
        for (int i = 2; i < c.args.length; i += 2) {
            if (hash.put(c.args[i], c.args[i + 1]) == null) {
                added++;
            }
        }
        c.changed(c.args[1]);
        c.out.integer(added);
    }

    private static void get(Call c) {
        LinkedHashMap<String, String> hash = find(c);
        c.out.bulk(hash == null ? null : hash.get(c.args[2]));
    }

    private static void del(Call c) {
        LinkedHashMap<String, String> hash = find(c);
        int removed = 0;
        if (hash != null) {
            for (int i = 2; i < c.args.length; i++) {
                if (hash.remove(c.args[i]) != null) {
                    removed++;
                }
            }
            if (hash.isEmpty()) {
                c.db.remove(c.args[1]);
            }
        }
        if (removed > 0) {
            c.changed(c.args[1]);
        }
        c.out.integer(removed);
    }

    private static void exists(Call c) {
        LinkedHashMap<String, String> hash = find(c);
        c.out.bool(hash != null && hash.containsKey(c.args[2]));
    }

    private static void length(Call c) {
        LinkedHashMap<String, String> hash = find(c);
        c.out.integer(hash == null ? 0 : hash.size());
    }

    private static void getAll(Call c) {
        LinkedHashMap<String, String> hash = find(c);
        if (hash == null) {
            c.out.array(0);
            return;
        }
        c.out.array(hash.size() * 2);
        hash.forEach((field, value) -> {
            c.out.bulk(field);
            c.out.bulk(value);
        });
    }

    private static void incrBy(Call c) {
        long amount = c.longArg(3);
        LinkedHashMap<String, String> hash = find(c);
        String old = hash == null ? null : hash.get(c.args[2]);
        long result;
        try {
            result = Math.addExact(old == null ? 0 : Call.parseLong(old), amount);
        } catch (ArithmeticException e) {
            throw new CommandException("ERR increment or decrement would overflow");
        } catch (CommandException e) {
            throw new CommandException("ERR hash value is not an integer");
        }
        findOrCreate(c).put(c.args[2], Long.toString(result));
        c.changed(c.args[1]);
        c.out.integer(result);
    }
}
