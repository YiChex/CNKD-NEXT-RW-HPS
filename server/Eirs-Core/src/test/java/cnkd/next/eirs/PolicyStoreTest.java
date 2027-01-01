// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyStoreTest {
    @TempDir Path dir;
    final long start = Instant.parse("2027-01-01T00:00:00Z").toEpochMilli();
    long now = start, elapsed = 0;
    final PluginConfig config = new PluginConfig();
    PolicyStore store;
    static final String IP = "192.0.2.1", KEY = "[IPV4]-3221225984";
    PolicyStore make() { return new PolicyStore(dir, "demo", "node", config, () -> now, () -> elapsed); }
    @BeforeEach void init() { store = make(); }
    void advance(long seconds) { now += seconds*1000; elapsed += seconds*1000; }

    static JsonObject full(long now, long rev, int size) {
        JsonObject data = new JsonObject();
        data.addProperty("schema",2);
        data.addProperty("serverKey","demo");
        data.addProperty("revision",Long.toString(rev));
        data.addProperty("generatedAt",Instant.ofEpochMilli(now).toString());
        data.addProperty("unchanged",false);
        data.addProperty("complete",true);
        data.addProperty("totalCount",size);
        data.addProperty("segmentCount",size>=2 ? 1 : 0);
        JsonArray rules = new JsonArray();
        data.add("rules",rules);
        for (int i=0; i<size; i++) {
            JsonObject rule = new JsonObject();
            rule.addProperty("id",Integer.toString(i+1));
            rule.addProperty("kind",i==1 ? "segment" : "exact");
            rule.addProperty("target",i==0 ? IP : i==1 ? "192.0.2.0" : i==2 ? "2001:db8::1" : "10.1."+(i/256)+"."+(i%256));
            rule.addProperty("expiresAt",Instant.ofEpochMilli(now+(i==0 ? 60000L : 90000000L)).toString());
            rules.add(rule);
        }
        return data;
    }
    JsonObject unchanged(long rev) {
        JsonObject data = full(now,rev,0);
        for (String key : List.of("rules","totalCount","segmentCount","complete")) data.remove(key);
        data.addProperty("unchanged",true);
        return data;
    }
    @Test void expiresAtExactBoundaryWithoutPolling() throws IOException {
        assertEquals(KEY,PolicyStore.segmentKey(IP));
        PolicyStore.View view = store.apply(full(now,1,3));
        assertTrue(store.matches(IP,null));
        assertTrue(store.matches("2001:0DB8:0000:0:0:0:0:1",null));
        assertEquals(3,store.effective(view));
        advance(60);
        assertFalse(store.matches(IP,null));
        assertTrue(store.matches(IP,KEY));
        advance(1740);
        assertFalse(store.matches(IP,KEY));
        assertEquals(1,store.effective(view));
        advance(19800);
        assertEquals(0,store.effective(view));
    }
    @Test void restoreAndHeartbeatDoNotExtendRuleExpiry() throws IOException {
        assertThrows(Exception.class,()->store.apply(unchanged(1)));
        store.apply(full(start,1,3));
        advance(30);
        store.apply(unchanged(1));
        elapsed = 0;
        store = make();
        store.restore();
        advance(30);
        assertFalse(store.matches(IP,null));
        advance(1769);
        assertTrue(store.matches(IP,KEY));
        advance(1);
        assertFalse(store.matches(IP,KEY));
        store = make();
        store.restore();
        assertFalse(store.matches(IP,KEY));
        assertEquals("1",store.known());
    }
    @Test void invalidOrWrongScopeNeverPublishesAndValidEmptyClears() throws IOException {
        store.apply(full(now,5,1));
        List<JsonObject> invalid = new ArrayList<>();
        invalid.add(full(now,4,0)); invalid.add(full(now,5,0)); invalid.add(unchanged(6));
        invalid.add(full(now+600000,6,1));
        for (String field : List.of("complete","rules","schema","generatedAt","totalCount","segmentCount","unchanged","serverKey")) {
            JsonObject data = full(now,6,0); data.remove(field); invalid.add(data);
        }
        for (String field : List.of("kind","target","id","expiresAt")) {
            JsonObject data = full(now,6,1);
            data.getAsJsonArray("rules").get(0).getAsJsonObject().addProperty(field,"malformed");
            invalid.add(data);
        }
        JsonObject duplicate = full(now,6,4);
        duplicate.getAsJsonArray("rules").get(3).getAsJsonObject().addProperty("target",IP);
        invalid.add(duplicate);
        JsonObject other = full(now,6,1); other.addProperty("serverKey","other"); invalid.add(other);
        JsonObject truncated = full(now,6,1); truncated.addProperty("totalCount",2); invalid.add(truncated);
        for (JsonObject bad : invalid) {
            assertThrows(RuntimeException.class,()->store.apply(bad));
            assertTrue(store.matches(IP,null));
        }
        assertEquals("",store.known());
        config.banMaxSegmentEntries = 0;
        assertThrows(RuntimeException.class,()->store.apply(full(now,6,2)));
        store.apply(full(now,6,0));
        assertFalse(store.matches(IP,KEY));
        assertEquals("6",store.known());
    }
    @Test void persistedScopeCorruptionAndRollbackFailLocal() throws IOException {
        store.apply(full(now,1,3));
        PolicyStore other = new PolicyStore(dir,"demo","other",config,()->now,()->elapsed);
        assertThrows(RuntimeException.class,other::restore);
        assertFalse(other.matches(IP,KEY));
        elapsed += 61_000;
        assertFalse(store.matches(IP,null));
        now -= 300_000;
        assertFalse(store.matches(IP,KEY));
        assertThrows(RuntimeException.class,make()::restore);
        now = start;
        Path file = dir.resolve("policy.json");
        Files.writeString(file,Files.readString(file).replace(IP,"192.0.2.4"));
        assertThrows(RuntimeException.class,make()::restore);
    }
    @Test void writeFailureLeavesConfirmedView() throws IOException {
        store.apply(full(now,1,1));
        Files.delete(dir.resolve("policy.json"));
        Files.createDirectory(dir.resolve("policy.json"));
        assertThrows(IOException.class,()->store.apply(full(now,2,0)));
        assertTrue(store.matches(IP,KEY));
        assertEquals("",store.known());
    }
    @Test void largeIndexStaysAvailableDuringPublish() throws Exception {
        store.apply(full(now,1,10000));
        assertTrue(store.matches("10.1.39.15",null));
        CompletableFuture<Void> reads = CompletableFuture.runAsync(()->{
            for (int i=0;i<100000;i++) {
                assertTrue(store.matches(IP,KEY));
                assertFalse(store.matches("198.51.100.5",null));
            }
        });
        store.apply(full(now,2,1));
        reads.get(5,TimeUnit.SECONDS);
        assertFalse(store.matches("10.1.39.15",null));
    }
}
