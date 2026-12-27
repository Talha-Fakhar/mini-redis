package miniredis;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Maps command names to the code that runs them. */
final class CommandTable {
    interface Handler {
        void run(Call call);
    }

    /**
     * @param arity number of arguments including the name; a negative number means "at least this many"
     * @param allowedInMulti false for commands that make no sense inside a transaction
     */
    record Command(String name, int arity, boolean allowedInMulti, Handler handler) {
        boolean accepts(int argCount) {
            return arity >= 0 ? argCount == arity : argCount >= -arity;
        }
    }

    private final Map<String, Command> commands = new HashMap<>();

    CommandTable() {
        KeyCommands.register(this);
        StringCommands.register(this);
        ListCommands.register(this);
        HashCommands.register(this);
        SetCommands.register(this);
        SortedSetCommands.register(this);
        SearchCommands.register(this);
        ConnectionCommands.register(this);
    }

    void add(String name, int arity, Handler handler) {
        commands.put(name, new Command(name, arity, true, handler));
    }

    void addOutsideMulti(String name, int arity, Handler handler) {
        commands.put(name, new Command(name, arity, false, handler));
    }

    /** Finds the command and checks the number of arguments. */
    Command find(String[] args) {
        Command command = commands.get(args[0].toUpperCase(Locale.ROOT));
        if (command == null) {
            throw new CommandException("ERR unknown command '" + shorten(args[0]) + "'");
        }
        if (!command.accepts(args.length)) {
            throw new CommandException("ERR wrong number of arguments for '"
                    + command.name().toLowerCase(Locale.ROOT) + "' command");
        }
        return command;
    }

    private static String shorten(String text) {
        return text.length() > 128 ? text.substring(0, 128) : text;
    }
}
