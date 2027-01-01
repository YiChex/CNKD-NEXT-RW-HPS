// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Imported batch fingerprints are scoped to one outbox. A legacy writer can shorten,
 * reorder or replace a daily file, so neither its name nor a line offset proves
 * a particular payload was copied. Only the import worker uses this ledger.
 */
final class LegacyLedger {
    private static final int MAX_CACHED = 32768;
    private final Path directory;
    private final Map<String,Set<String>> cache = new LinkedHashMap<>(32,0.75f,true);
    private int cached;

    LegacyLedger(Path directory) {
        this.directory = directory;
    }

    private Path file(String key) { return directory.resolve(key + ".seen"); }

    boolean contains(String fingerprint) throws IOException {
        String key = fingerprint.substring(0,2);
        Set<String> known = cache.get(key);
        if (known != null) return known.contains(fingerprint);
        known = new HashSet<>();
        Path source = file(key);
        if (Files.exists(source)) {
            try (BufferedReader reader = Files.newBufferedReader(source, StandardCharsets.ISO_8859_1)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.length() != 64) continue; // interrupted append
                    if (known.size() < MAX_CACHED) known.add(line);
                    else if (fingerprint.equals(line)) return true;
                }
            }
        }
        // Very large shards remain readable without retaining their full history.
        if (known.size() < MAX_CACHED) {
            while (cached + known.size() >= MAX_CACHED) evictOldest();
            cache.put(key,known);
            cached += known.size();
        }
        return known.contains(fingerprint);
    }

    private void evictOldest() {
        String oldest = cache.keySet().iterator().next();
        cached -= cache.remove(oldest).size();
    }

    void record(String fingerprint) throws IOException {
        String key = fingerprint.substring(0,2);
        Files.createDirectories(directory);
        // A leading delimiter separates an interrupted record from the next ID.
        // Publish after the pending/review file is durable, never before.
        Files.writeString(file(key),"\n" + fingerprint + "\n",StandardCharsets.US_ASCII,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
        Set<String> known = cache.get(key);
        if (known != null && known.add(fingerprint)) {
            if (++cached >= MAX_CACHED) evictOldest();
        }
    }
}
