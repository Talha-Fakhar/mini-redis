package miniredis;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

/** One command being executed: its arguments, where to reply, and what it may touch. */
final class Call {
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?");

    final String[] args;
    final Client client;
    final Server server;
    final Database db;
    final ReplyBuffer out;

    Call(String[] args, Client client, Server server) {
        this.args = args;
        this.client = client;
        this.server = server;
        this.db = server.db();
        this.out = client.out;
    }

    /** Must be called after every successful write: it logs the command and wakes up WATCH. */
    void changed(String key) {
        changedAs(key, args);
    }

    /**
     * Same, but logs a different command. Relative times are logged as absolute ones, because
     * "expire in 10 seconds" would mean something else when the log is replayed tomorrow.
     */
    void changedAs(String key, String... logged) {
        server.touch(key);
        server.propagate(logged);
    }

    long longArg(int index) {
        return parseLong(args[index]);
    }

    int intArg(int index) {
        long value = longArg(index);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw CommandException.notAnInteger();
        }
        return (int) value;
    }

    static long parseLong(String text) {
        try {
            long value = Long.parseLong(text);
            if (Long.toString(value).equals(text)) { // rejects "+1" and "007", like Redis
                return value;
            }
        } catch (NumberFormatException e) {
            // falls through to the same error
        }
        throw CommandException.notAnInteger();
    }

    static double parseDouble(String text, String error) {
        switch (text.toLowerCase(Locale.ROOT)) {
            case "inf", "+inf", "infinity", "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf", "-infinity":
                return Double.NEGATIVE_INFINITY;
            default:
        }
        if (DECIMAL.matcher(text).matches()) {
            return Double.parseDouble(text);
        }
        throw new CommandException(error);
    }

    static String format(double value) {
        if (Double.isInfinite(value)) {
            return value > 0 ? "inf" : "-inf";
        }
        return new BigDecimal(Double.toString(value)).stripTrailingZeros().toPlainString();
    }

    /** Turns Redis start/stop positions (negative counts from the end) into {from, to}; to is exclusive. */
    static int[] range(int start, int stop, int size) {
        long from = start < 0 ? Math.max(0, (long) start + size) : start;
        long to = Math.min(size, (stop < 0 ? (long) stop + size : (long) stop) + 1);
        return from >= to ? new int[] {0, 0} : new int[] {(int) from, (int) to};
    }
}
