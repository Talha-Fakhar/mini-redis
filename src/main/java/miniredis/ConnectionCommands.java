package miniredis;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Connection, server, transaction and publish/subscribe commands. */
final class ConnectionCommands {
    private ConnectionCommands() {}

    static void register(CommandTable table) {
        table.add("PING", -1, ConnectionCommands::ping);
        table.add("ECHO", 2, c -> c.out.bulk(c.args[1]));
        table.add("SELECT", 2, ConnectionCommands::select);
        table.add("INFO", -1, c -> c.out.bulk(c.server.info()));
        table.add("CONFIG", -3, ConnectionCommands::config);
        table.add("CLIENT", -2, ConnectionCommands::client);
        table.add("COMMAND", -1, c -> c.out.array(0)); // redis-cli asks for documentation when it starts
        table.addOutsideMulti("QUIT", 1, c -> {
            c.out.ok();
            c.client.closing = true;
        });
        table.addOutsideMulti("BGREWRITEAOF", 1, c -> {
            c.server.rewriteLog();
            c.out.simple("Append only file rewritten");
        });

        table.add("MULTI", 1, ConnectionCommands::multi);
        table.add("EXEC", 1, ConnectionCommands::exec);
        table.add("DISCARD", 1, ConnectionCommands::discard);
        table.add("WATCH", -2, ConnectionCommands::watch);
        table.add("UNWATCH", 1, c -> {
            c.server.unwatch(c.client);
            c.out.ok();
        });

        table.add("PUBLISH", 3, c -> c.out.integer(c.server.publish(c.args[1], c.args[2])));
        table.addOutsideMulti("SUBSCRIBE", -2, ConnectionCommands::subscribe);
        table.addOutsideMulti("UNSUBSCRIBE", -1, ConnectionCommands::unsubscribe);
    }

    private static void ping(Call c) {
        if (c.args.length > 2) {
            throw new CommandException("ERR wrong number of arguments for 'ping' command");
        }
        String message = c.args.length == 2 ? c.args[1] : null;
        if (c.client.isSubscribed()) {
            c.out.bulks(List.of("pong", message == null ? "" : message));
        } else if (message == null) {
            c.out.simple("PONG");
        } else {
            c.out.bulk(message);
        }
    }

    private static void select(Call c) {
        if (c.intArg(1) != 0) {
            throw new CommandException("ERR DB index is out of range"); // there is one database
        }
        c.out.ok();
    }

    /** Just enough for redis-benchmark, which asks for these two settings. */
    private static void config(Call c) {
        if (!c.args[1].equalsIgnoreCase("GET")) {
            throw new CommandException("ERR CONFIG supports only GET");
        }
        switch (c.args[2].toLowerCase(Locale.ROOT)) {
            case "save" -> c.out.bulks(List.of("save", ""));
            case "appendonly" -> c.out.bulks(List.of("appendonly", c.server.hasLog() ? "yes" : "no"));
            default -> c.out.array(0);
        }
    }

    /** Client libraries send their name and version when they connect. */
    private static void client(Call c) {
        String action = c.args[1].toUpperCase(Locale.ROOT);
        if (!action.equals("SETINFO") && !action.equals("SETNAME")) {
            throw new CommandException("ERR CLIENT supports only SETNAME and SETINFO");
        }
        c.out.ok();
    }

    private static void multi(Call c) {
        if (c.client.queued != null) {
            throw new CommandException("ERR MULTI calls can not be nested");
        }
        c.client.queued = new ArrayList<>();
        c.client.queueFailed = false;
        c.out.ok();
    }

    private static void exec(Call c) {
        Client client = c.client;
        if (client.queued == null) {
            throw new CommandException("ERR EXEC without MULTI");
        }
        List<String[]> commands = client.queued;
        boolean queueFailed = client.queueFailed;
        boolean watchedKeyChanged = client.watchedKeyChanged || c.server.anyWatchedKeyExpired(client);
        client.queued = null;
        c.server.unwatch(client);
        if (queueFailed) {
            throw new CommandException("EXECABORT Transaction discarded because of previous errors.");
        }
        if (watchedKeyChanged) {
            c.out.nullArray();
            return;
        }
        c.out.array(commands.size());
        c.server.runTransaction(client, commands);
    }

    private static void discard(Call c) {
        if (c.client.queued == null) {
            throw new CommandException("ERR DISCARD without MULTI");
        }
        c.client.queued = null;
        c.server.unwatch(c.client);
        c.out.ok();
    }

    private static void watch(Call c) {
        if (c.client.queued != null) {
            throw new CommandException("ERR WATCH inside MULTI is not allowed");
        }
        for (int i = 1; i < c.args.length; i++) {
            c.server.watch(c.client, c.args[i]);
        }
        c.out.ok();
    }

    private static void subscribe(Call c) {
        for (int i = 1; i < c.args.length; i++) {
            c.server.subscribe(c.client, c.args[i]);
            replySubscription(c, "subscribe", c.args[i]);
        }
    }

    private static void unsubscribe(Call c) {
        List<String> channels = c.args.length > 1
                ? List.of(c.args).subList(1, c.args.length)
                : new ArrayList<>(c.client.channels);
        for (String channel : channels) {
            c.server.unsubscribe(c.client, channel);
            replySubscription(c, "unsubscribe", channel);
        }
        if (channels.isEmpty()) {
            replySubscription(c, "unsubscribe", null);
        }
    }

    private static void replySubscription(Call c, String action, String channel) {
        c.out.array(3);
        c.out.bulk(action);
        c.out.bulk(channel);
        c.out.integer(c.client.channels.size());
    }
}
