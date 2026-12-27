package miniredis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class SortedSetCommands {
    private static final String NOT_A_FLOAT = "ERR value is not a valid float";

    /** One end of a score range. "(5" means "5, but not 5 itself". */
    private record Bound(double score, boolean exclusive) {
        static Bound parse(String text) {
            boolean exclusive = text.startsWith("(");
            return new Bound(
                    Call.parseDouble(exclusive ? text.substring(1) : text, "ERR min or max is not a float"), exclusive);
        }
    }

    private SortedSetCommands() {}

    static void register(CommandTable table) {
        table.add("ZADD", -4, SortedSetCommands::add);
        table.add("ZINCRBY", 4, SortedSetCommands::incrBy);
        table.add("ZREM", -3, SortedSetCommands::remove);
        table.add("ZSCORE", 3, SortedSetCommands::score);
        table.add("ZCARD", 2, SortedSetCommands::size);
        table.add("ZRANK", 3, SortedSetCommands::rank);
        table.add("ZRANGE", -4, c -> range(c, false));
        table.add("ZREVRANGE", -4, c -> range(c, true));
        table.add("ZRANGEBYSCORE", -4, SortedSetCommands::rangeByScore);
    }

    private static SortedSet find(Call c) {
        return c.db.get(c.args[1], SortedSet.class);
    }

    /** ZADD key score member [score member ...] */
    private static void add(Call c) {
        if (c.args.length % 2 != 0) {
            throw CommandException.syntax();
        }
        // Check every score first, so a bad one can't leave half of the command applied.
        double[] scores = new double[c.args.length / 2 - 1];
        for (int i = 0; i < scores.length; i++) {
            scores[i] = Call.parseDouble(c.args[2 + i * 2], NOT_A_FLOAT);
        }
        SortedSet set = c.db.getOrCreate(c.args[1], SortedSet.class, SortedSet::new);
        int added = 0;
        for (int i = 0; i < scores.length; i++) {
            if (set.set(c.args[3 + i * 2], scores[i])) {
                added++;
            }
        }
        c.changed(c.args[1]);
        c.out.integer(added);
    }

    private static void incrBy(Call c) {
        double amount = Call.parseDouble(c.args[2], NOT_A_FLOAT);
        SortedSet set = find(c);
        Double old = set == null ? null : set.score(c.args[3]);
        double result = (old == null ? 0 : old) + amount;
        if (Double.isNaN(result)) {
            throw new CommandException("ERR resulting score is not a number (NaN)");
        }
        c.db.getOrCreate(c.args[1], SortedSet.class, SortedSet::new).set(c.args[3], result);
        c.changed(c.args[1]);
        c.out.bulk(Call.format(result));
    }

    private static void remove(Call c) {
        SortedSet set = find(c);
        int removed = 0;
        if (set != null) {
            for (int i = 2; i < c.args.length; i++) {
                if (set.remove(c.args[i])) {
                    removed++;
                }
            }
            if (set.size() == 0) {
                c.db.remove(c.args[1]);
            }
        }
        if (removed > 0) {
            c.changed(c.args[1]);
        }
        c.out.integer(removed);
    }

    private static void score(Call c) {
        SortedSet set = find(c);
        Double score = set == null ? null : set.score(c.args[2]);
        c.out.bulk(score == null ? null : Call.format(score));
    }

    private static void size(Call c) {
        SortedSet set = find(c);
        c.out.integer(set == null ? 0 : set.size());
    }

    private static void rank(Call c) {
        SortedSet set = find(c);
        Integer rank = set == null ? null : set.rank(c.args[2]);
        if (rank == null) {
            c.out.bulk(null);
        } else {
            c.out.integer(rank);
        }
    }

    /** ZRANGE key start stop [WITHSCORES], and the same from the highest score down for ZREVRANGE. */
    private static void range(Call c, boolean reversed) {
        int start = c.intArg(2);
        int stop = c.intArg(3);
        boolean withScores = c.args.length > 4;
        if (c.args.length > 5 || (withScores && !c.args[4].equalsIgnoreCase("WITHSCORES"))) {
            throw CommandException.syntax();
        }
        SortedSet set = find(c);
        List<SkipList.Node> found = new ArrayList<>();
        if (set != null) {
            int[] range = Call.range(start, stop, set.size());
            int count = range[1] - range[0];
            SkipList.Node node = count == 0 ? null : set.at(reversed ? set.size() - range[1] : range[0]);
            for (int i = 0; i < count; i++) {
                found.add(node);
                node = node.next();
            }
        }
        if (reversed) {
            Collections.reverse(found);
        }
        reply(c, found, withScores);
    }

    /** ZRANGEBYSCORE key min max [WITHSCORES] [LIMIT offset count] */
    private static void rangeByScore(Call c) {
        boolean withScores = false;
        int skip = 0;
        int limit = -1;
        for (int i = 4; i < c.args.length; i++) {
            String option = c.args[i].toUpperCase(Locale.ROOT);
            if (option.equals("WITHSCORES")) {
                withScores = true;
            } else if (option.equals("LIMIT") && i + 2 < c.args.length) {
                skip = c.intArg(++i);
                limit = c.intArg(++i);
            } else {
                throw CommandException.syntax();
            }
        }
        Bound min = Bound.parse(c.args[2]);
        Bound max = Bound.parse(c.args[3]);
        SortedSet set = find(c);
        List<SkipList.Node> found = new ArrayList<>();
        SkipList.Node node = set == null || skip < 0 ? null : set.firstFrom(min.score(), min.exclusive());
        while (node != null && found.size() != limit
                && (max.exclusive() ? node.score < max.score() : node.score <= max.score())) {
            if (skip > 0) {
                skip--;
            } else {
                found.add(node);
            }
            node = node.next();
        }
        reply(c, found, withScores);
    }

    private static void reply(Call c, List<SkipList.Node> nodes, boolean withScores) {
        c.out.array(withScores ? nodes.size() * 2 : nodes.size());
        for (SkipList.Node node : nodes) {
            c.out.bulk(node.member);
            if (withScores) {
                c.out.bulk(Call.format(node.score));
            }
        }
    }
}
