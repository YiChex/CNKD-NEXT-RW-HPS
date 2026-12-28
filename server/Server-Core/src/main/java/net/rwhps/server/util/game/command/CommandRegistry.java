package net.rwhps.server.util.game.command;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Published tables are never mutated. A registration callback can see its own
 * edits, while dispatch, help and completion on other threads see a committed table.
 * Neither registration callbacks nor command runners execute under the writer lock.
 */
final class CommandRegistry<T> {
    static final class Table<T> {
        private String prefix;
        private final Map<String, T> commands;

        Table(String prefix, Map<String, T> commands) {
            this.prefix = prefix;
            this.commands = commands;
        }

        String prefix() { return prefix; }
        T get(String name) { return commands.get(key(name)); }
        Collection<T> values() { return java.util.Collections.unmodifiableCollection(commands.values()); }

        Table<T> copy() { return new Table<>(prefix, new LinkedHashMap<>(commands)); }
    }

    private static final class Change<T> {
        final Table<T> before;
        final Table<T> draft;
        final Set<String> touched = new LinkedHashSet<>();

        Change(Table<T> before) {
            this.before = before;
            this.draft = before.copy();
        }
    }

    private volatile Table<T> current;
    private final ThreadLocal<Change<T>> pending = new ThreadLocal<>();

    CommandRegistry(String prefix) {
        current = new Table<>(prefix, new LinkedHashMap<>());
    }

    private static String key(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Command name cannot be blank");
        return text.toLowerCase(Locale.ROOT);
    }

    Table<T> view() {
        Change<T> change = pending.get();
        return change == null ? current : change.draft;
    }

    void setPrefix(String prefix) {
        Change<T> change = pending.get();
        if (change != null) {
            change.draft.prefix = prefix;
        } else {
            synchronized (this) {
                current = new Table<>(prefix, current.commands);
            }
        }
    }

    void put(String name, T command) {
        String key = key(name);
        Change<T> change = pending.get();
        if (change != null) {
            replace(change.draft, key, command);
            touch(change, key);
        } else {
            synchronized (this) {
                Table<T> next = current.copy();
                replace(next, key, command);
                current = next;
            }
        }
    }

    boolean remove(String name, T expected, boolean exact) {
        String key = key(name);
        Change<T> change = pending.get();
        if (change != null) {
            if (!matches(change.draft, key, expected, exact)) return false;
            change.draft.commands.remove(key);
            touch(change, key);
        } else {
            synchronized (this) {
                if (!matches(current, key, expected, exact)) return false;
                Table<T> next = current.copy();
                next.commands.remove(key);
                current = next;
            }
        }
        return true;
    }

    private boolean matches(Table<T> table, String key, T expected, boolean exact) {
        T found = table.commands.get(key);
        return found != null && (!exact || found == expected);
    }

    private void replace(Table<T> table, String key, T value) {
        table.commands.remove(key);
        if (value != null) table.commands.put(key, value);
    }

    // A replacement moves to the end of the help list, including repeated edits.
    private void touch(Change<T> change, String key) {
        change.touched.remove(key);
        change.touched.add(key);
    }

    void transaction(Runnable registration) {
        Change<T> parent = pending.get();
        Change<T> change = new Change<>(parent == null ? current : parent.draft);
        pending.set(change);
        try {
            registration.run();
            if (parent == null) {
                publish(change);
            } else {
                merge(parent.draft, change);
                for (String key : change.touched) touch(parent, key);
            }
        } finally {
            if (parent == null) pending.remove();
            else pending.set(parent);
        }
    }

    private synchronized void publish(Change<T> change) {
        boolean prefixChanged = !Objects.equals(change.before.prefix, change.draft.prefix);
        if (change.touched.isEmpty() && !prefixChanged) return;
        if (current == change.before) {
            current = change.draft;
            return;
        }
        // Concurrent, unrelated writes survive. Do not replay plugin code on conflict.
        if (prefixChanged && !Objects.equals(change.before.prefix, current.prefix)) {
            throw new IllegalStateException("Command prefix changed during registration");
        }
        for (String key : change.touched) {
            if (current.commands.get(key) != change.before.commands.get(key)) {
                throw new IllegalStateException("Command changed during registration: " + key);
            }
        }
        Table<T> next = current.copy();
        merge(next, change);
        current = next;
    }

    private void merge(Table<T> table, Change<T> change) {
        if (!Objects.equals(change.before.prefix, change.draft.prefix)) table.prefix = change.draft.prefix;
        for (String key : change.touched) replace(table, key, change.draft.commands.get(key));
    }
}
