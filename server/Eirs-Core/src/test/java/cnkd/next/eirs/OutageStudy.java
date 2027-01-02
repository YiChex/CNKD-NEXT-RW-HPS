// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Optional real-time exercise. No external services, production credentials, clock overrides or game data. */
public final class OutageStudy {
    private static final String KEY = "offline-study";
    private static final String EXACT = "192.0.2.12", SEGMENT = "198.51.100.0", SHORT = "203.0.113.5";
    private final AtomicInteger gets = new AtomicInteger(), receipts = new AtomicInteger(), posts = new AtomicInteger();
    private final Set<String> events = ConcurrentHashMap.newKeySet(), batches = ConcurrentHashMap.newKeySet();
    private final List<String> notices = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    private final PluginConfig config = new PluginConfig();
    private volatile boolean down, recovered, initialAck, finalAck, postedBeforePolicy;
    private volatile Instant generated;
    private volatile long start;
    private Path home;
    private EirsEngine engine;
    private int sent, restarts;
    private long peakBytes, peakHeap;

    private long elapsed() { return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-start); }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private JsonObject snapshot() {
        Instant at = Instant.now();
        if (!recovered && generated == null) generated = at;
        JsonObject data = new JsonObject();
        data.addProperty("schema",2);
        data.addProperty("serverKey",KEY);
        data.addProperty("revision",recovered ? "2" : "1");
        data.addProperty("generatedAt",at.toString());
        data.addProperty("unchanged",false);
        data.addProperty("complete",true);
        JsonArray rules = new JsonArray();
        if (!recovered) {
            for (String ip : List.of(EXACT,SEGMENT,SHORT)) {
                JsonObject r = new JsonObject();
                r.addProperty("id",Integer.toString(rules.size()+1));
                r.addProperty("kind",ip.equals(SEGMENT) ? "segment" : "exact");
                r.addProperty("target",ip);
                r.addProperty("expiresAt",generated.plusSeconds(ip.equals(SHORT) ? 120 : 172800).toString());
                rules.add(r);
            }
        }
        data.add("rules",rules);
        data.addProperty("totalCount",rules.size());
        data.addProperty("segmentCount",recovered ? 0 : 1);
        return data;
    }
    private void receive(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            boolean list = path.endsWith("/snapshot"), ack = path.endsWith("/receipts");
            if (list) gets.incrementAndGet();
            else if (ack) receipts.incrementAndGet();
            else posts.incrementAndGet();
            String body = new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            if (down) { x.sendResponseHeaders(503,-1); return; }
            JsonObject data = new JsonObject();
            if (list) data = snapshot();
            else if (ack) {
                JsonObject request = Wire.parse(body);
                check("applied".equals(Wire.string(request,"state")), "unexpected state");
                JsonObject room = request.getAsJsonObject("telemetry").getAsJsonObject("room");
                check(room != null && room.size() == 2, "missing or unexpected room details");
                check(Wire.string(room,"state").equals(recovered ? "occupied" : "empty"), "wrong room state");
                long snapshotAt = room.get("snapshotAt").getAsLong();
                check(snapshotAt >= generated.toEpochMilli() && snapshotAt <= System.currentTimeMillis(), "wrong room time");
                if (recovered ? !finalAck : !initialAck)
                    System.out.printf("%s receipt room=%s snapshotAt=%d%n",Instant.now(),Wire.string(room,"state"),snapshotAt);
                check(Wire.count(request,"effectiveCount") == (recovered ? 0 : 3), "wrong rule count");
                check(Wire.string(request,"revision").equals(recovered ? "2" : "1"), "wrong version");
                for (String k : List.of("instanceId","bootId","revision","sequence")) data.add(k,request.get(k));
                data.addProperty("accepted",true);
                data.addProperty("duplicate",false);
                if (recovered) finalAck = true;
                else initialAck = true;
            } else {
                if (!finalAck) postedBeforePolicy = true;
                JsonObject batch = Wire.parse(body);
                String id = Wire.string(batch,"batchId");
                boolean duplicate = !batches.add(id);
                JsonArray observations = batch.getAsJsonArray("observations");
                if (!duplicate) observations.forEach(row -> check(events.add(Wire.string(row.getAsJsonObject(),"eventId")),
                    "same event in multiple batches"));
                data.addProperty("batchId",id);
                data.addProperty("status","accepted");
                data.addProperty("received",observations.size());
                data.addProperty("skipped",0);
                data.addProperty("duplicate",duplicate);
            }
            data.addProperty("serverKey",KEY);
            JsonObject response = new JsonObject();
            response.addProperty("ok",true);
            response.add("data",data);
            byte[] raw = Wire.bytes(response);
            x.sendResponseHeaders(200,raw.length);
            x.getResponseBody().write(raw);
        } catch (Throwable e) {
            error.compareAndSet(null,e);
        } finally { x.close(); }
    }
    private void open() throws IOException {
        engine = EirsEngine.prepare(home,config,KEY,5123, message -> {
            notices.add(message);
            System.out.printf("%s console %s%n", Instant.now(), message);
        });
        // Only the optional aggregate changes. No players are created for this room sample.
        engine.start(() -> recovered);
    }
    private void event() {
        Payload.Observation p = new Payload.Observation();
        p.name = "Study";
        p.connectHexId = "00000000000000AB";
        p.ip = "192.0.2.98";
        engine.joined(p);
        engine.left(p.connectHexId,p.name,false);
        sent += 2;
    }
    /** Sample each entry once. A writer can publish a .part or retire an acknowledged
     * batch while the directory is being enumerated. Never reopen a sampled path. */
    static final class DiskSample extends SimpleFileVisitor<Path> {
        private final Path root;
        private long bytes;
        DiskSample(Path root) { this.root = root; }
        @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
            if (attrs.isRegularFile()) bytes += attrs.size();
            return FileVisitResult.CONTINUE;
        }
        @Override public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
            if (failure instanceof NoSuchFileException && !path.equals(root)) return FileVisitResult.CONTINUE;
            throw failure;
        }
        long bytes() { return bytes; }
    }
    static long sampleDisk(Path root) throws IOException {
        DiskSample sample = new DiskSample(root);
        Files.walkFileTree(root, sample);
        return sample.bytes();
    }
    private void report() throws IOException {
        long disk = sampleDisk(home);
        peakBytes = Math.max(peakBytes,disk);
        Runtime runtime = Runtime.getRuntime();
        long heap = runtime.totalMemory()-runtime.freeMemory();
        peakHeap = Math.max(peakHeap,heap);
        System.out.printf(Locale.ROOT,
            "%s elapsed=%ds restarts=%d sent=%d unique=%d requests=%d/%d/%d notices=%d bytes=%d heap=%d %s%n",
            Instant.now(),elapsed(),restarts,sent,events.size(),gets.get(),receipts.get(),posts.get(),
            notices.size(),disk,heap,engine.status(false));
    }
    private void verifyTime(long seconds, long limit, String ip) {
        if (Math.abs(seconds-limit) > 5) check(engine.cloudDenied(ip) == (seconds < limit), "incorrect TTL "+limit);
    }
    private void waitFor(BooleanSupplier ok, long seconds) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while (!ok.getAsBoolean()) {
            if (error.get()!=null) throw new AssertionError(error.get());
            check(System.nanoTime() < deadline,"condition timed out");
            Thread.sleep(200);
        }
    }
    private void exercise(long duration) throws Exception {
        open();
        waitFor(() -> initialAck && engine.status(false).contains("v1 applied"),20);
        start = System.nanoTime();
        down = true;
        engine.requestSync();
        long nextEvent = 0, nextReport = 0;
        var reboot = new TreeSet<Long>();
        for (long t : new long[]{600,2100,21900}) if (t < duration-120) reboot.add(t);
        if (reboot.isEmpty() && duration >= 300) reboot.add(duration/2);
        while (elapsed() < duration) {
            long s = elapsed();
            if (error.get()!=null) throw new AssertionError(error.get());
            if (!reboot.isEmpty() && s >= reboot.first()) {
                reboot.pollFirst();
                engine.close();
                open();
                restarts++;
                report();
            }
            verifyTime(s,120,SHORT);
            verifyTime(s,1800,"198.51.100.31");
            verifyTime(s,21600,EXACT);
            check(engine.denied(true,EXACT,null), "local decision changed");
            check(!engine.cloudDenied("192.0.2.98"),"unexpected match");
            if (s >= nextEvent) { event(); nextEvent += 300; }
            if (s >= nextReport) { report(); nextReport += 600; }
            check(notices.size() <= 1,"repeated outage warning");
            Thread.sleep(1000);
        }
        report();
        check(notices.size()==1 && notices.get(0).contains("暂不可用"),"missing outage notice");
        recovered = true;
        down = false;
        long resume = elapsed();
        waitFor(() -> finalAck && events.size()==sent && notices.size()==2
            && engine.status(false).contains("待补传=0"), 600 + sent);
        report();
        check(!postedBeforePolicy,"backlog replayed before policy recovery");
        check(notices.get(1).contains("已恢复"),"missing recovery summary");
        check(!engine.cloudDenied(EXACT) && engine.denied(true,EXACT,null),"wrong final state");
        check(error.get()==null,"HTTP fixture failed");
        System.out.printf("PASS outage=%ds recoveredIn=%ds restarts=%d uniqueEvents=%d sampledPeakDisk=%d sampledPeakHeap=%d%n",
            resume,elapsed()-resume,restarts,events.size(),peakBytes,peakHeap);
    }
    private void run(long seconds) throws Exception {
        home = Files.createTempDirectory("eirs-outage-study-");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        server.setExecutor(pool);
        server.createContext("/api/v1/",this::receive);
        server.start();
        config.endpoint = "http://127.0.0.1:"+server.getAddress().getPort()+"/api/v1/ingest/v1/batch";
        config.runtimeMode = "builtin";
        config.serverId = KEY;
        config.token = UUID.randomUUID().toString();
        config.autoRegister = false;
        try { exercise(seconds); }
        finally {
            if (engine!=null) engine.close();
            server.stop(0);
            pool.shutdownNow();
            try (var stream = Files.walk(home)) {
                for (Path p : (Iterable<Path>)stream.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        int minutes = args.length==0 ? 1440 : Integer.parseInt(args[0]);
        check(minutes>=5 && minutes<=1440,"choose 5 to 1440 real minutes");
        new OutageStudy().run(minutes*60L);
    }
}
