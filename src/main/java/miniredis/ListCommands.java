package miniredis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Lists are array deques: adding and removing at either end is O(1). */
final class ListCommands {
    private ListCommands() {}

    static void register(CommandTable table) {
        table.add("LPUSH", -3, c -> push(c, true));
        table.add("RPUSH", -3, c -> push(c, false));
        table.add("LPOP", 2, c -> pop(c, true));
        table.add("RPOP", 2, c -> pop(c, false));
        table.add("LLEN", 2, ListCommands::length);
        table.add("LRANGE", 4, ListCommands::range);
    }

    @SuppressWarnings("unchecked")
    private static ArrayDeque<String> find(Call c) {
        return c.db.get(c.args[1], ArrayDeque.class);
    }

    @SuppressWarnings("unchecked")
    private static void push(Call c, boolean left) {
        ArrayDeque<String> list = c.db.getOrCreate(c.args[1], ArrayDeque.class, ArrayDeque::new);
        for (int i = 2; i < c.args.length; i++) {
            if (left) {
                list.addFirst(c.args[i]);
            } else {
                list.addLast(c.args[i]);
            }
        }
        c.changed(c.args[1]);
        c.out.integer(list.size());
    }

    private static void pop(Call c, boolean left) {
        ArrayDeque<String> list = find(c);
        if (list == null) {
            c.out.bulk(null);
            return;
        }
        String value = left ? list.pollFirst() : list.pollLast();
        if (list.isEmpty()) {
            c.db.remove(c.args[1]); // Redis never keeps empty collections
        }
        c.changed(c.args[1]);
        c.out.bulk(value);
    }

    private static void length(Call c) {
        ArrayDeque<String> list = find(c);
        c.out.integer(list == null ? 0 : list.size());
    }

    private static void range(Call c) {
        int start = c.intArg(2);
        int stop = c.intArg(3);
        ArrayDeque<String> list = find(c);
        if (list == null) {
            c.out.array(0);
            return;
        }
        int[] range = Call.range(start, stop, list.size());
        List<String> found = new ArrayList<>(range[1] - range[0]);
        Iterator<String> items = list.iterator();
        for (int i = 0; i < range[1]; i++) {
            String item = items.next();
            if (i >= range[0]) {
                found.add(item);
            }
        }
        c.out.bulks(found);
    }
}
