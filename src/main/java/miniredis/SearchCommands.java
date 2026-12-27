package miniredis;

import java.util.List;

/** Full-text search. These commands are not part of Redis. */
final class SearchCommands {
    private static final int DEFAULT_LIMIT = 10;

    private SearchCommands() {}

    static void register(CommandTable table) {
        table.add("SEARCH.ADD", 4, SearchCommands::add);
        table.add("SEARCH.DEL", 3, SearchCommands::del);
        table.add("SEARCH.LEN", 2, SearchCommands::length);
        table.add("SEARCH.QUERY", -3, SearchCommands::query);
    }

    /** SEARCH.ADD index id text */
    private static void add(Call c) {
        SearchIndex index = c.db.getOrCreate(c.args[1], SearchIndex.class, SearchIndex::new);
        boolean isNew = index.add(c.args[2], c.args[3]);
        c.changed(c.args[1]);
        c.out.bool(isNew);
    }

    /** SEARCH.DEL index id */
    private static void del(Call c) {
        SearchIndex index = c.db.get(c.args[1], SearchIndex.class);
        boolean removed = index != null && index.remove(c.args[2]);
        if (removed) {
            if (index.size() == 0) {
                c.db.remove(c.args[1]);
            }
            c.changed(c.args[1]);
        }
        c.out.bool(removed);
    }

    private static void length(Call c) {
        SearchIndex index = c.db.get(c.args[1], SearchIndex.class);
        c.out.integer(index == null ? 0 : index.size());
    }

    /** SEARCH.QUERY index words [LIMIT n]. Replies with id, score, id, score... from best to worst. */
    private static void query(Call c) {
        int limit = DEFAULT_LIMIT;
        if (c.args.length == 5 && c.args[3].equalsIgnoreCase("LIMIT")) {
            limit = c.intArg(4);
        } else if (c.args.length != 3) {
            throw CommandException.syntax();
        }
        SearchIndex index = c.db.get(c.args[1], SearchIndex.class);
        List<SearchIndex.Result> results = index == null ? List.of() : index.search(c.args[2], limit);
        c.out.array(results.size() * 2);
        for (SearchIndex.Result result : results) {
            c.out.bulk(result.id());
            c.out.bulk(String.format(java.util.Locale.ROOT, "%.4f", result.score()));
        }
    }
}
