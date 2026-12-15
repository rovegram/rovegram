package org.telegram.messenger;

import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Sparse, thread-safe account state. Slots do not allocate controllers eagerly. */
public final class AccountState<T> implements Iterable<T> {
    private final ConcurrentHashMap<Integer, T> values = new ConcurrentHashMap<>();
    private final Supplier<T> defaults;

    public AccountState() {
        this(null);
    }

    public AccountState(Supplier<T> defaults) {
        this.defaults = defaults;
    }

    public T get(int account) {
        if (account < 0)
            throw new IllegalArgumentException("Negative account slot");
        return defaults == null ? values.get(account) : values.computeIfAbsent(account, key -> defaults.get());
    }

    public T set(int account, T value) {
        if (account < 0)
            throw new IllegalArgumentException("Negative account slot");
        if (value == null)
            values.remove(account);
        else
            values.put(account, value);
        return value;
    }

    @Override
    public Iterator<T> iterator() {
        return values.values().iterator();
    }
}
