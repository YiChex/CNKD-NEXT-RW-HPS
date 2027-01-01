// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

import static cnkd.next.eirs.Wire.*;

/** One immutable wire payload per file. No network calls under a filesystem or queue lock. */
final class Outbox {
    static final int MAX_BATCH_BYTES = 900 * 1024;
    private final Path root, pending, review;
    private final String serverId;
    private final long limit;
    private final Health health;
    private final NavigableSet<Path> files = new TreeSet<>();
    private final LongAdder dropped = new LongAdder(), confirmed = new LongAdder(), reviewed = new LongAdder();
    private volatile long used, oldest, legacySkipped;
    private final LongAdder lateBatches = new LongAdder();
    private volatile int backlog, quarantined;
    private boolean pickFresh;
    static final class Batch {
        final Path file;
        final String raw;
        final JsonObject data;
        Batch(Path file, String raw) throws IOException {
            this.file = file;
            this.raw = raw;
            // A malformed JSON string is a record error, unlike a read error on disk.
            try { this.data = parse(raw); }
            catch (IOException invalid) { throw new IllegalArgumentException("Malformed batch",invalid); }
            // Some earlier plugins sent only one of the two streams. The API
            // treats an omitted stream as empty. Keep the actual wire bytes intact.
            if (file == null || file.getFileName().toString().contains("-legacy-")) {
                require(data.has("observations") || data.has("matches"));
                if (!data.has("observations")) data.add("observations", new JsonArray());
                if (!data.has("matches")) data.add("matches", new JsonArray());
            }
            int idSize = string(data, "batchId").length();
            require(idSize >= 8 && idSize <= 64 && data.getAsJsonArray("observations") != null
                && data.getAsJsonArray("matches") != null);
        }
        long sentAt() {
            // Older senders omitted this field or used a date string. It only
            // controls local age metrics and must not prevent an acknowledgement.
            try {
                JsonPrimitive at = data.getAsJsonPrimitive("sentAt");
                if (at == null) return 0;
                long stamp = at.isNumber() ? at.getAsLong() : Instant.parse(at.getAsString()).toEpochMilli();
                return Math.max(stamp,0);
            } catch (RuntimeException invalid) { return 0; }
        }
    }

    Outbox(Path root, String serverId, PluginConfig c, Health health) throws IOException {
        this.root = root;
        pending = root.resolve("pending");
        review = root.resolve("review");
        this.serverId = serverId;
        this.health = health;
        limit = (long)c.bufferMaxMb * 1024 * 1024;
        for (Path dir : List.of(pending,review)) {
            Files.createDirectories(dir);
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "*.json")) {
                for (Path path : entries) {
                    used += Files.size(path);
                    if (dir.equals(pending)) files.add(path);
                    else quarantined++;
                }
            }
        }
        update();
    }
    private void update() {
        backlog = files.size();
        oldest = 0;
        if (!files.isEmpty()) {
            try { oldest = Long.parseLong(files.first().getFileName().toString().split("-",2)[0]); }
            catch (NumberFormatException ignored) { /* a foreign file is checked before transfer */ }
        }
        if (used < limit * 8 / 10) health.clear("缓存已满");
    }
    int size() { return backlog; }
    long accepted() { return confirmed.sum(); }
    long dropped() { return dropped.sum(); }
    int reviews() { return quarantined; }
    long usedBytes() { return used; }
    long maxBytes() { return limit; }
    long oldestAgeSeconds(long now) { long at = oldest; return at <= 0 ? 0 : Math.max(0,(now-at)/1000); }
    long lateBatches() { return lateBatches.sum(); }
    boolean pressure() { return used >= limit * 8 / 10; }
    String detail() {
        return "持久缓存=" + used + "/" + limit + " 字节" + (pressure() ? " (≥80%)" : "")
            + " 最早待传=" + (oldest == 0 ? "无" : Instant.ofEpochMilli(oldest))
            + " 已确认=" + confirmed.sum() + " 待复核文件=" + quarantined
            + " 确认时超过七天=" + lateBatches.sum() + " 批"
            + " 本次隔离条目=" + reviewed.sum() + " 未导入旧批=" + legacySkipped + " 容量舍弃=" + dropped.sum();
    }
    synchronized boolean store(Payload payload) throws IOException {
        int n = payload.observations.size() + payload.matches.size();
        byte[] content = payload.encodeNewBatch(GSON).getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_BATCH_BYTES && n > 1) {
            // The queue producer normally makes small batches. Split unusually large verdicts before first send.
            int middle = n / 2;
            boolean first = store(slice(payload,0,middle,"a"));
            boolean rest = store(slice(payload,middle,n,"b"));
            return first && rest;
        }
        String file = payload.sentAt + "-" + payload.batchId + ".json";
        if (!append(file,content,content.length > MAX_BATCH_BYTES)) {
            dropped.add(n);
            return false;
        }
        return true;
    }
    // A disk failure halfway through a split must leave the caller's full batch intact.
    private static Payload slice(Payload p, int start, int end, String suffix) {
        Payload other = new Payload();
        other.serverId=p.serverId; other.serverName=p.serverName; other.gamePort=p.gamePort;
        other.pluginId=p.pluginId; other.pluginVersion=p.pluginVersion; other.sentAt=p.sentAt;
        other.batchId=p.batchId+"-"+suffix;
        int split = p.observations.size();
        if (start < split) other.observations.addAll(p.observations.subList(start,Math.min(end,split)));
        if (end > split) other.matches.addAll(p.matches.subList(Math.max(0,start-split),end-split));
        return other;
    }
    private synchronized boolean append(String name, byte[] body, boolean oversized) throws IOException {
        Path file = (oversized ? review : pending).resolve(name);
        if (Files.exists(file)) return Arrays.equals(body,Files.readAllBytes(file));
        if (body.length > limit-used) {
            health.problem("缓存已满");
            return false;
        }
        Filesafe.replace(file,body);
        used += body.length;
        if (oversized) {
            quarantined++;
            health.problem("单条记录超出容量");
        } else files.add(file);
        update();
        return true;
    }
    synchronized Batch next() throws IOException {
        while (!files.isEmpty()) {
            // Alternate oldest and newest so signed-off verdicts are not stuck behind an outage.
            Path file = pickFresh ? files.last() : files.first();
            pickFresh = !pickFresh;
            try {
                require(Files.size(file) <= MAX_BATCH_BYTES);
                Batch b = new Batch(file, Files.readString(file));
                require(serverId.equals(string(b.data, "serverId")));
                return b;
            } catch (RuntimeException | java.nio.charset.CharacterCodingException invalid) {
                moveToReview(file, "缓存格式异常");
            }
        }
        return null;
    }
    private void moveToReview(Path source, String problem) throws IOException {
        Path destination = review.resolve(source.getFileName());
        if (Files.exists(destination)) destination = review.resolve("damaged-" + UUID.randomUUID() + ".json");
        Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
        files.remove(source);
        quarantined++;
        update();
        health.problem(problem);
    }
    synchronized void acknowledge(Batch batch, BatchAck result) throws IOException {
        require(files.contains(batch.file));
        if (result.review != null) {
            Path rejected = review.resolve(batch.file.getFileName());
            byte[] data = bytes(result.review);
            if (!Files.exists(rejected)) {
                Filesafe.replace(rejected, data);
                used += data.length;
                quarantined++;
            } else require(Arrays.equals(data,Files.readAllBytes(rejected)));
            reviewed.add(result.skipped);
            health.problem("部分上报需复核");
        }
        long sentAt = batch.sentAt();
        long size = Files.size(batch.file);
        Files.delete(batch.file);
        if (sentAt > 0 && System.currentTimeMillis()-sentAt > 7L*86400000) lateBatches.increment();
        confirmed.add(result.accepted);
        files.remove(batch.file);
        used -= size;
        update();
    }

    // Original daily files are never rewritten. Old numeric offsets cannot
    // establish which bodies remain after returning to the independent plugin.
    boolean importLegacy(Path buffer) throws IOException {
        if (!Files.isDirectory(buffer)) return true;
        LegacyLedger imported = new LegacyLedger(root.resolve("imported"));
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(buffer,"buffer-*.jsonl")) {
            for (Path path : paths) {
                if (Thread.currentThread().isInterrupted()) return false;
                // Read byte-preserving lines, then decode UTF-8 separately. A bad
                // line in a legacy daily file must not strand all later batches.
                try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.ISO_8859_1)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (Thread.currentThread().isInterrupted()) return false;
                        byte[] body = line.getBytes(StandardCharsets.ISO_8859_1);
                        String fingerprint = EirsClient.fingerprint(body);
                        if (imported.contains(fingerprint)) continue;
                        Batch batch;
                        try {
                            String raw = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(body)).toString();
                            batch = new Batch(null, raw);
                            require(serverId.equals(string(batch.data, "serverId")));
                        } catch (RuntimeException | IOException invalid) {
                            legacySkipped++;
                            health.problem("旧缓存需人工复核");
                            // The original file is never removed. Do not count a bad line again on every retry.
                            imported.record(fingerprint);
                            continue;
                        }
                        long at = batch.sentAt();
                        String name = at + "-legacy-" + fingerprint + ".json";
                        if (!append(name,body,body.length > MAX_BATCH_BYTES)) return false;
                        imported.record(fingerprint);
                    }
                }
            }
        }
        return true;
    }
}
