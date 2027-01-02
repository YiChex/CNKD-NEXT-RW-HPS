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

class EngineTest {
    @TempDir Path dir;
    private final List<String> console = new CopyOnWriteArrayList<>();
    private final List<JsonObject> receipts = new CopyOnWriteArrayList<>();
    private final List<String> batches = new CopyOnWriteArrayList<>();
    private final AtomicInteger size = new AtomicInteger(2);
    private final AtomicLong revision = new AtomicLong(1);
    private final CountDownLatch hold = new CountDownLatch(1);
    private final PluginConfig config = new PluginConfig();
    private com.sun.net.httpserver.HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicBoolean maintenance = new AtomicBoolean();
    @BeforeEach void setup() throws Exception {
        server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.setExecutor(pool);
        server.createContext("/api/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            JsonObject data = new JsonObject();
            boolean html = false;
            if (path.endsWith("/snapshot")) {
                data = PolicyStoreTest.full(System.currentTimeMillis(),revision.get(),size.get());
            } else if (path.endsWith("/receipts")) {
                JsonObject message = Wire.parse(body);
                receipts.add(message);
                data.addProperty("accepted",true);
                data.addProperty("duplicate",false);
                data.addProperty("serverKey","demo");
                for (String k : List.of("instanceId","bootId","revision","sequence")) data.add(k,message.get(k));
            } else {
                batches.add(body);
                html = maintenance.get();
                if (html) {
                    try { hold.await(7,TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
                JsonObject batch = Wire.parse(body);
                data.addProperty("serverKey","demo");
                data.addProperty("batchId",Wire.string(batch,"batchId"));
                data.addProperty("status","accepted");
                data.addProperty("received",batch.getAsJsonArray("observations").size()+batch.getAsJsonArray("matches").size());
                data.addProperty("skipped",0);
                data.addProperty("duplicate",false);
            }
            JsonObject envelope = new JsonObject();
            envelope.addProperty("ok",true); envelope.add("data",data);
            byte[] response = html ? "<html>maintenance</html>".getBytes() : Wire.bytes(envelope);
            exchange.sendResponseHeaders(200,response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        config.endpoint = "http://127.0.0.1:"+server.getAddress().getPort()+"/api/v1/ingest/v1/batch";
        config.runtimeMode = "builtin";
        config.token = UUID.randomUUID().toString();
        config.serverId = "demo";
        config.lingerMs = 20;
    }
    @AfterEach void stop() { hold.countDown(); server.stop(0); pool.shutdownNow(); }
    private void until(java.util.function.BooleanSupplier condition) throws Exception {
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while (!condition.getAsBoolean() && System.nanoTime()<end) Thread.sleep(30);
        assertTrue(condition.getAsBoolean());
    }
    private EirsEngine open() throws IOException { return EirsEngine.open(dir,config,"test",5123,console::add); }
    private Payload.Observation player() {
        Payload.Observation event = new Payload.Observation();
        event.name = "Test"; event.ip = "203.0.113.1"; event.connectHexId = "EEEE000000000001";
        return event;
    }
    @Test void occupancyTravelsOnlyOnAnExistingReceiptWithAnActiveUploader() throws Exception {
        for (boolean occupied : new boolean[]{false,true}) {
            // The mock gives every full snapshot new deadlines, so it must advance the revision.
            revision.incrementAndGet();
            receipts.clear();
            long before = System.currentTimeMillis();
            try (EirsEngine engine = EirsEngine.prepare(dir,config,"room",5100,console::add)) {
                engine.start(() -> occupied);
                until(() -> !receipts.isEmpty());
                assertEquals("applied",Wire.string(receipts.get(0),"state"));
                JsonObject room = receipts.get(0).getAsJsonObject("telemetry").getAsJsonObject("room");
                assertEquals(Set.of("state","snapshotAt"),room.keySet());
                assertEquals(occupied ? "occupied" : "empty", Wire.string(room,"state"));
                long when = room.get("snapshotAt").getAsLong();
                assertTrue(when >= before && when <= System.currentTimeMillis());
                assertTrue(batches.isEmpty());
            }
        }
        assertTrue(console.isEmpty());
    }

    @Test void noRoomStateForDisabledUploadUnreadyHostOrSnapshotFailure() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        for (int i=0; i<3; i++) {
            receipts.clear();
            revision.incrementAndGet();
            int mode=i;
            config.uploadEnabled = mode != 0;
            try (EirsEngine engine = EirsEngine.prepare(dir,config,"room",5100,console::add)) {
                engine.start(() -> {
                    calls.incrementAndGet();
                    if (mode==2) throw new IllegalStateException("room closed");
                    return null;
                });
                until(() -> !receipts.isEmpty());
                assertEquals("applied",Wire.string(receipts.get(0),"state"));
                assertFalse(receipts.get(0).getAsJsonObject("telemetry").has("room"));
                assertTrue(engine.denied(false,PolicyStoreTest.IP,PolicyStoreTest.KEY));
                assertEquals(i,calls.get());
            }
        }
        assertTrue(batches.isEmpty());
        assertTrue(console.isEmpty());
    }

    @Test void busyServerRevokesDuringBlockedUploadAndReplaysAfterMaintenance() throws Exception {
        maintenance.set(true);
        try (EirsEngine engine=open()) {
            until(()->receipts.size()==1);
            assertTrue(engine.denied(false,PolicyStoreTest.IP,PolicyStoreTest.KEY));
            engine.joined(player());
            until(()->batches.size()==1);
            size.set(0); revision.incrementAndGet();
            for (int i=0;i<100;i++) engine.requestSync();
            until(()->receipts.size()>=2);
            assertEquals(2,receipts.size());
            assertEquals(0,Wire.count(receipts.get(1),"effectiveCount"));
            assertFalse(engine.denied(false,PolicyStoreTest.IP,PolicyStoreTest.KEY));
            assertTrue(engine.denied(true,PolicyStoreTest.IP,PolicyStoreTest.KEY));
            maintenance.set(false); hold.countDown();
            until(()->batches.size()==2 && engine.status(true).contains("已确认=1"));
            assertEquals(batches.get(0),batches.get(1));
            assertTrue(console.isEmpty());
        }
    }
    @Test void receiptConfirmationMustBelongToThisRequest() {
        JsonObject request = new JsonObject();
        request.addProperty("instanceId","node");
        request.addProperty("bootId","run");
        request.addProperty("revision","123");
        request.addProperty("sequence","2");
        JsonObject reply = request.deepCopy();
        reply.addProperty("accepted",true);
        reply.addProperty("duplicate",true);
        reply.addProperty("serverKey","demo");
        EirsClient.verifyReceipt("demo",request,reply);
        for (String k : List.of("serverKey","instanceId","bootId","revision","sequence")) {
            JsonObject other = reply.deepCopy();
            other.addProperty(k,"other");
            assertThrows(IllegalArgumentException.class, () -> EirsClient.verifyReceipt("demo",request,other));
        }
    }
    @Test void observerDoesNotRejectAndUploadOffSendsNothing() throws Exception {
        config.banApplyToEngine = false;
        config.runtimeMode = "observe";
        config.uploadEnabled = false;
        try (EirsEngine engine=open()) {
            until(()->receipts.size()==1);
            assertEquals("observed",Wire.string(receipts.get(0),"state"));
            assertFalse(engine.denied(false,PolicyStoreTest.IP,PolicyStoreTest.KEY));
            assertTrue(engine.denied(true,PolicyStoreTest.IP,PolicyStoreTest.KEY));
            engine.joined(player());
            assertFalse(engine.capturing()); assertTrue(batches.isEmpty());
        }
    }
    @Test void shutdownDoesNotWaitForNetworkAndNextStartDrainsPending() throws Exception {
        config.banSyncEnabled = false;
        maintenance.set(true);
        EirsEngine first=open();
        first.joined(player());
        until(()->batches.size()==1);
        first.left(player().connectHexId,"Test",false);
        assertTimeout(Duration.ofSeconds(3),first::close);
        maintenance.set(false); hold.countDown();
        try(EirsEngine second=open()) {
            until(()->batches.size()==3 && second.status(true).contains("已确认=2"));
            assertEquals(batches.get(0),batches.get(1));
            JsonObject join=Wire.parse(batches.get(1)).getAsJsonArray("observations").get(0).getAsJsonObject();
            JsonObject leave=Wire.parse(batches.get(2)).getAsJsonArray("observations").get(0).getAsJsonObject();
            assertEquals(Wire.string(join,"sessionId"),Wire.string(leave,"sessionId"));
            assertNotEquals(Wire.string(join,"eventId"),Wire.string(leave,"eventId"));
            assertEquals("leave",Wire.string(leave,"eventType"));
        }
    }
}
