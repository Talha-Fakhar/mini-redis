package miniredis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

final class SetCommands {
    private SetCommands() {}

    static void register(CommandTable table) {
        table.add("SADD", -3, SetCommands::add);
        table.add("SREM", -3, SetCommands::remove);
        table.add("SISMEMBER", 3, SetCommands::contains);
        table.add("SCARD", 2, SetCommands::size);
        table.add("SMEMBERS", 2, SetCommands::intersect);
        table.add("SINTER", -2, SetCommands::intersect);
    }

    @SuppressWarnings("unchecked")
    private static LinkedHashSet<String> find(Call c, String key) {
        return c.db.get(key, LinkedHashSet.class);
    }

    @SuppressWarnings("unchecked")
    private static void add(Call c) {
        LinkedHashSet<String> set = c.db.getOrCreate(c.args[1], LinkedHashSet.class, LinkedHashSet::new);
        int added = 0;
        for (int i = 2; i < c.args.length; i++) {
            if (set.add(c.args[i])) {
                added++;
            }
        }
        if (added > 0) {
            c.changed(c.args[1]);
        }
        c.out.integer(added);
    }

    private static void remove(Call c) {
        LinkedHashSet<String> set = find(c, c.args[1]);
        int removed = 0;
        if (set != null) {
            for (int i = 2; i < c.args.length; i++) {
                if (set.remove(c.args[i])) {
                    removed++;
                }
            }
            if (set.isEmpty()) {
                c.db.remove(c.args[1]);
            }
        }
        if (removed > 0) {
            c.changed(c.args[1]);
        }
        c.out.integer(removed);
    }

    private static void contains(Call c) {
        LinkedHashSet<String> set = find(c, c.args[1]);
        c.out.bool(set != null && set.contains(c.args[2]));
    }

    private static void size(Call c) {
        LinkedHashSet<String> set = find(c, c.args[1]);
        c.out.integer(set == null ? 0 : set.size());
    }

    /** Walks the smallest set and checks the others. SMEMBERS is the same thing with a single set. */
    private static void intersect(Call c) {
        List<LinkedHashSet<String>> sets = new ArrayList<>();
        for (int i = 1; i < c.args.length; i++) {
            LinkedHashSet<String> set = find(c, c.args[i]);
            sets.add(set == null ? new LinkedHashSet<>() : set);
        }
        sets.sort(Comparator.comparingInt(LinkedHashSet::size));
        List<String> common = new ArrayList<>();
        for (String member : sets.get(0)) {
            if (sets.stream().allMatch(set -> set.contains(member))) {
                common.add(member);
            }
        }
        c.out.bulks(common);
    }
}
