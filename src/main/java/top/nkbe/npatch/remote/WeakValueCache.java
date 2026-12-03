package top.nkbe.npatch.remote;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class WeakValueCache<T> {
    private static final class Entry<T> extends WeakReference<T> {
        final String key;

        Entry(String key, T value, ReferenceQueue<T> queue) {
            super(value, queue);
            this.key = key;
        }
    }

    private final Map<String, Entry<T>> entries = new HashMap<>();
    private final ReferenceQueue<T> collected = new ReferenceQueue<>();

    synchronized T get(String key, Function<String, T> create) {
        drain();
        Entry<T> entry = entries.get(key);
        T value = entry == null ? null : entry.get();
        if (value == null) {
            value = create.apply(key);
            entries.put(key, new Entry<>(key, value, collected));
        }
        return value;
    }

    synchronized List<T> values() {
        drain();
        List<T> live = new ArrayList<>(entries.size());
        for (Entry<T> entry : entries.values()) {
            T value = entry.get();
            if (value != null) live.add(value);
        }
        return live;
    }

    private void drain() {
        Entry<?> entry;
        while ((entry = (Entry<?>) collected.poll()) != null) {
            entries.remove(entry.key, entry);
        }
    }
}
