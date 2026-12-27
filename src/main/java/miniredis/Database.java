package miniredis;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * All keys, their values and their expiry times.
 *
 * <p>Only the event-loop thread touches this class, so it needs no locks.
 *
 * <p>Value types: String, ArrayDeque (list), LinkedHashMap (hash), LinkedHashSet (set),
 * {@link SortedSet} and {@link SearchIndex}.
 */
final class Database {
    private record Deadline(long time, String key) {}

    private final Map<String, Object> values = new HashMap<>();
    private final Map<String, Long> expiry = new HashMap<>();
    /** The same deadlines ordered by time, so finding expired keys never needs a full scan. */
    private final TreeSet<Deadline> deadlines =
            new TreeSet<>(Comparator.comparingLong(Deadline::time).thenComparing(Deadline::key));

    private final LongSupplier clock;
    private Consumer<String> onExpired = key -> {};
    private boolean loading;

    Database(LongSupplier clock) {
        this.clock = clock;
    }

    void onExpired(Consumer<String> listener) {
        this.onExpired = listener;
    }

    /**
     * While the log is being replayed nothing may expire by itself. The log holds a DEL for every key
     * that expired, so replaying it without a clock gives exactly the state the server had.
     */
    void setLoading(boolean loading) {
        this.loading = loading;
    }

    boolean isLoading() {
        return loading;
    }

    long now() {
        return clock.getAsLong();
    }

    Object get(String key) {
        Long deadline = expiry.get(key);
        if (deadline != null && !loading && deadline <= now()) {
            expire(key);
            return null;
        }
        return values.get(key);
    }

    /** Like get, but leaves an expired key in place. Safe while looping over {@link #keys()}. */
    Object peek(String key) {
        return values.get(key);
    }

    /** Returns the value if it has the wanted type, null if the key is missing, or fails with WRONGTYPE. */
    <T> T get(String key, Class<T> type) {
        Object value = get(key);
        if (value != null && !type.isInstance(value)) {
            throw new CommandException("WRONGTYPE Operation against a key holding the wrong kind of value");
        }
        return type.cast(value);
    }

    <T> T getOrCreate(String key, Class<T> type, Supplier<T> factory) {
        T value = get(key, type);
        if (value == null) {
            value = factory.get();
            values.put(key, value);
        }
        return value;
    }

    /** Replaces the value and keeps any expiry time. */
    void put(String key, Object value) {
        values.put(key, value);
    }

    boolean remove(String key) {
        if (get(key) == null) {
            return false;
        }
        drop(key);
        return true;
    }

    void clear() {
        values.clear();
        expiry.clear();
        deadlines.clear();
    }

    int size() {
        return values.size();
    }

    Set<String> keys() {
        return values.keySet();
    }

    boolean isExpired(String key) {
        Long deadline = expiry.get(key);
        return deadline != null && !loading && deadline <= now();
    }

    void setExpiry(String key, long time) {
        clearExpiry(key);
        expiry.put(key, time);
        deadlines.add(new Deadline(time, key));
    }

    boolean clearExpiry(String key) {
        Long old = expiry.remove(key);
        return old != null && deadlines.remove(new Deadline(old, key));
    }

    /** The absolute expiry time in milliseconds, or null if the key never expires. */
    Long expiryOf(String key) {
        return expiry.get(key);
    }

    /** Deletes up to {@code limit} keys whose time has passed, so one call can't block the server for long. */
    int removeExpired(int limit) {
        int removed = 0;
        while (removed < limit && !deadlines.isEmpty() && deadlines.first().time() <= now()) {
            expire(deadlines.first().key());
            removed++;
        }
        return removed;
    }

    private void expire(String key) {
        drop(key);
        onExpired.accept(key);
    }

    private void drop(String key) {
        values.remove(key);
        clearExpiry(key);
    }
}
