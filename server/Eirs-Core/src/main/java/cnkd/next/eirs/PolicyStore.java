// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import io.netty.util.NetUtil;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.zip.CRC32;

import static cnkd.next.eirs.Wire.*;

/** Single writer (sync worker), lock-free readers (game threads). No writes to Administration. */
final class PolicyStore {
    private static final long CLOCK_SKEW = 120_000L;
    private final Path file, heartbeat;
    private final String scope, instance;
    private final PluginConfig config;
    private final LongSupplier wall, elapsed;
    private final AtomicLong highWater = new AtomicLong();
    private volatile View current;
    private volatile boolean forceFull;

    static final class View {
        final Map<String, Long> exact, segments;
        final long revision, generated, confirmed, started;
        final JsonArray rules;
        View(long rev, long gen, long at, long mono, Map<String,Long> exact, Map<String,Long> segments, JsonArray rules) {
            revision = rev;
            generated = gen;
            confirmed = at;
            started = mono;
            this.exact = exact;
            this.segments = segments;
            this.rules = rules;
        }
        int size() { return exact.size() + segments.size(); }
    }

    PolicyStore(Path root, String scope, String instance, PluginConfig config, LongSupplier wall, LongSupplier elapsed) {
        this.file = root.resolve("policy.json");
        this.heartbeat = root.resolve("confirmed.json");
        this.scope = scope;
        this.instance = instance;
        this.config = config;
        this.wall = wall;
        this.elapsed = elapsed;
    }

    // A corrupt snapshot or clock rollback at startup must not extend the offline window.
    void restore() throws IOException {
        if (!Files.exists(file)) return;
        JsonObject saved = read(file);
        JsonObject policy = saved.getAsJsonObject("policy");
        long at = id(saved, "at");
        View v = decode(policy, at, null);
        if (Files.exists(heartbeat)) {
            JsonObject stamp = read(heartbeat);
            if (id(stamp, "revision") == v.revision && id(stamp, "at") >= at) {
                long seen = id(stamp, "at");
                long gen = id(stamp, "generated");
                require(gen >= v.generated && Math.abs(gen - seen) <= CLOCK_SKEW);
                v = new View(v.revision, gen, seen, elapsed.getAsLong(), v.exact, v.segments, v.rules);
            }
        }
        long now = wall.getAsLong();
        require(now >= v.confirmed);
        // The monotonic baseline must include time already spent offline before this restart.
        current = new View(v.revision, v.generated, v.confirmed, elapsed.getAsLong() - (now - v.confirmed),
            v.exact, v.segments, v.rules);
    }

    private JsonObject read(Path path) throws IOException {
        require(Files.size(path) <= MAX_RESPONSE * 2L);
        JsonObject root = parse(Files.readString(path));
        JsonObject body = root.getAsJsonObject("body");
        require(checksum(body).equals(string(root,"crc")) && scope.equals(string(body,"serverKey"))
            && instance.equals(string(body,"instanceId")));
        return body;
    }
    private String checksum(JsonObject data) {
        CRC32 crc = new CRC32();
        crc.update(bytes(data));
        return Long.toString(crc.getValue());
    }
    private void save(Path path, JsonObject body) throws IOException {
        body.addProperty("instanceId", instance);
        body.addProperty("serverKey", scope);
        JsonObject root = new JsonObject();
        root.add("body", body);
        root.addProperty("crc", checksum(body));
        Filesafe.replace(path, bytes(root));
    }

    View apply(JsonObject response) throws IOException {
        long now = wall.getAsLong();
        View previous = current;
        try {
            View next = decode(response, now, previous);
            JsonObject record = new JsonObject();
            record.addProperty("at", Long.toString(now));
            if (bool(response,"unchanged")) {
                require(!forceFull && Files.isRegularFile(file));
                record.addProperty("revision", Long.toString(next.revision));
                record.addProperty("generated", Long.toString(next.generated));
                save(heartbeat, record);
            } else {
                record.add("policy", response);
                save(file, record);
                Files.deleteIfExists(heartbeat);
            }
            current = next;
            forceFull = false;
            return next;
        } catch (RuntimeException | IOException invalid) {
            forceFull = true;
            throw invalid;
        }
    }

    private View decode(JsonObject data, long at, View old) {
        require(count(data,"schema") == 2 && scope.equals(string(data,"serverKey")));
        long rev = id(data, "revision"), generated = instant(data, "generatedAt");
        require(Math.abs(generated - at) <= CLOCK_SKEW);
        require(old == null || (rev >= old.revision && generated >= old.generated && at >= old.confirmed));
        if (bool(data,"unchanged")) {
            require(old != null && rev == old.revision && !data.has("rules") && !data.has("totalCount"));
            return new View(rev, generated, at, elapsed.getAsLong(), old.exact, old.segments, old.rules);
        }
        require(bool(data, "complete"));
        int count = count(data, "totalCount"), segs = count(data, "segmentCount");
        require(count <= config.banMaxEntries && segs <= config.banMaxSegmentEntries);
        JsonArray rules = data.getAsJsonArray("rules");
        require(rules != null && rules.size() == count);
        require(old == null || rev != old.revision || old.rules.equals(rules));
        Map<String, Long> exact = new HashMap<>(), segments = new HashMap<>();
        Set<Long> ids = new HashSet<>();
        for (JsonElement element : rules) {
            JsonObject item = element.getAsJsonObject();
            require(ids.add(id(item,"id")));
            String type = string(item,"kind"), address = string(item,"target");
            long expires = instant(item,"expiresAt");
            require(expires > generated);
            if ("segment".equals(type)) {
                require(address.endsWith(".0") && segments.put(segmentKey(address), expires) == null);
            } else {
                require("exact".equals(type) && exact.put(canonical(address), expires) == null);
            }
        }
        require(segments.size() == segs);
        return new View(rev, generated, at, elapsed.getAsLong(),
            Collections.unmodifiableMap(exact), Collections.unmodifiableMap(segments), rules.deepCopy());
    }

    static String canonical(String address) {
        require(address != null && address.indexOf('%') < 0 && !address.startsWith("["));
        byte[] parts = NetUtil.createByteArrayFromIpAddressString(address);
        require(parts != null);
        String normalized = NetUtil.bytesToIpAddress(parts);
        if (parts.length == 4) require(normalized.equals(address));
        return normalized;
    }
    static String segmentKey(String ip) {
        require(NetUtil.isValidIpV4Address(ip));
        byte[] parts = NetUtil.createByteArrayFromIpAddressString(canonical(ip));
        long key = (parts[0] & 255L) << 24 | (parts[1] & 255L) << 16 | (parts[2] & 255L) << 8;
        return "[IPV4]-" + key;
    }
    String known() {
        View v = current;
        return v == null || forceFull ? "" : Long.toString(v.revision);
    }
    private long time(View v) {
        long value = wall.getAsLong();
        long mono = Math.max(0, elapsed.getAsLong() - v.started);
        long trusted = Math.max(v.confirmed, v.generated) + mono;
        long now = Math.max(value, trusted);
        long last = highWater.get();
        if (now > last) last = highWater.accumulateAndGet(now, Math::max);
        if (value + CLOCK_SKEW < last || value + CLOCK_SKEW < trusted) return Long.MAX_VALUE;
        return last;
    }
    private long limit(View v, boolean segment) {
        return v.confirmed + (segment ? config.segmentOfflineSeconds : config.exactOfflineSeconds) * 1000L;
    }
    boolean matches(String address, String segment) {
        View v = current;
        if (v == null || address == null || v.size() == 0) return false;
        long now = time(v);
        if (now >= limit(v,false)) return false;
        if (address.indexOf(':') >= 0) {
            try { address = canonical(address); } catch (IllegalArgumentException invalid) { return false; }
        }
        Long end = v.exact.get(address);
        if (end != null && now < end) return true;
        if (segment == null || now >= limit(v,true)) return false;
        end = v.segments.get(segment);
        return end != null && now < end;
    }
    int effective(View v) {
        long now = time(v);
        return active(v.exact, now, limit(v,false)) + active(v.segments, now, limit(v,true));
    }
    private static int active(Map<String,Long> map, long now, long limit) {
        if (now >= limit) return 0;
        int result = 0;
        for (long expiry : map.values()) if (expiry > now) result++;
        return result;
    }
    String status(boolean detail) {
        View v = current;
        if (v == null) return "尚未取得名单";
        int active = effective(v);
        return "版本=" + v.revision + " 有效=" + active + "/" + v.size() + " 暂停或过期=" + (v.size()-active)
            + " 最近确认=" + Instant.ofEpochMilli(v.confirmed)
            + (detail ? " 精确沿用至=" + Instant.ofEpochMilli(limit(v,false))
                + " 网段沿用至=" + Instant.ofEpochMilli(limit(v,true)) : "");
    }
}
