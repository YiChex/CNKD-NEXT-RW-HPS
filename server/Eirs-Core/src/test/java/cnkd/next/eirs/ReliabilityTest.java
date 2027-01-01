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

class ReliabilityTest {
    @TempDir Path dir;
    final PluginConfig config = new PluginConfig();
    final List<String> notices = new CopyOnWriteArrayList<>();
    final Health health = new Health(config, notices::add);
    Outbox outbox;
    @BeforeEach void init() throws IOException { outbox = new Outbox(dir,"demo",config,health); }
    Payload make() {
        Payload p = new Payload();
        p.sentAt = System.currentTimeMillis();
        p.batchId = UUID.randomUUID().toString();
        p.serverId = "demo";
        return p;
    }
    JsonObject reply(String id) {
        JsonObject result = new JsonObject();
        result.addProperty("batchId",id); result.addProperty("duplicate",false);
        result.addProperty("status","accepted"); result.addProperty("received",2);
        result.addProperty("skipped",0);
        return result;
    }
    private static Payload.Observation sessionEvent(String type, String id, String sid, String quality) {
        Payload.Observation event = new Payload.Observation();
        event.eventType = type;
        event.connectHexId = id;
        event.sessionId = sid;
        event.identityQuality = quality;
        event.name = "same";
        return event;
    }
    private static Payload mixedSessions(Payload p) {
        p.observations.add(sessionEvent("join", "AB", "s1", "weak"));
        p.observations.add(sessionEvent("join", "CD", "s2", "strong"));
        p.observations.add(sessionEvent("leave", "CD", "s2", "strong"));
        p.observations.add(sessionEvent("leave", "AB", "s3", "strong"));
        p.observations.add(sessionEvent("leave", "CD", "s1", "strong"));
        p.observations.add(sessionEvent("join", "AB", "s1", "strong"));
        p.observations.add(sessionEvent("leave", "ab", "s1", "strong"));
        p.observations.add(sessionEvent("leave", "AB", null, "weak"));
        p.observations.add(sessionEvent("leave", "AB", "s4", "strong"));
        p.observations.add(sessionEvent("join", "AB", "s4", "weak"));
        p.observations.add(sessionEvent("leave", "AB", "s4", "invalid"));
        return p;
    }
    @Test void onlySameSessionEventsInheritWeakJoinsAndOldWireBytesAreUntouched() throws Exception {
        Payload p = mixedSessions(make());
        JsonObject expected = Wire.GSON.toJsonTree(p).getAsJsonObject();
        expected.getAsJsonArray("observations").get(5).getAsJsonObject().addProperty("identityQuality","weak");
        expected.getAsJsonArray("observations").get(6).getAsJsonObject().addProperty("identityQuality","weak");
        String original = Wire.GSON.toJson(p);
        assertTrue(outbox.store(p));
        assertEquals(original,Wire.GSON.toJson(p));
        Outbox.Batch fresh = outbox.next();
        assertEquals(expected,fresh.data);
        assertEquals(fresh.raw,new Outbox(dir,"demo",config,health).next().raw);

        Path old = Files.createDirectories(dir.resolve("old"));
        Files.writeString(old.resolve("buffer-sessions.jsonl"),original+"\n");
        Outbox migrated = new Outbox(dir.resolve("other"),"demo",config,health);
        migrated.importLegacy(old);
        assertEquals(original,migrated.next().raw);
    }
    @Test void aJoinInAnotherPartOfAnOversizeBatchDoesNotChangeLeaveQuality() throws Exception {
        Payload p = make();
        var join = sessionEvent("join","AB","sid","weak");
        var leave = sessionEvent("leave","AB","sid","strong");
        join.name = leave.name = "n".repeat(500000);
        p.observations.add(join);
        p.observations.add(leave);
        assertTrue(outbox.store(p));
        assertEquals(2,outbox.size());
        for (int i=0; i<2; i++) {
            Outbox.Batch piece = outbox.next();
            var row = piece.data.getAsJsonArray("observations").get(0).getAsJsonObject();
            assertEquals("join".equals(Wire.string(row,"eventType")) ? "weak" : "strong",Wire.string(row,"identityQuality"));
            JsonObject ok = reply(Wire.string(piece.data,"batchId"));
            ok.addProperty("received",1);
            outbox.acknowledge(piece,BatchAck.verify(piece.data,ok));
        }
    }
    @Test void closeWakesLingerAndRecoversSameBytes() throws Exception {
        config.lingerMs = 30000;
        BatchWriter writer = new BatchWriter(config,outbox,this::make,health);
        writer.start();
        writer.offer(new Payload.Observation());
        writer.offer(new Payload.Observation());
        Thread.sleep(60);
        assertEquals(0,outbox.size());
        assertTimeout(Duration.ofSeconds(3),writer::close);
        assertFalse(writer.offer(new Payload.Observation()));
        assertEquals(1,outbox.size());
        Outbox.Batch first = outbox.next();
        outbox = new Outbox(dir,"demo",config,health);
        Outbox.Batch second = outbox.next();
        assertEquals(first.raw,second.raw);
        assertEquals(2,second.data.getAsJsonArray("observations").size());
        JsonObject success = reply(Wire.string(first.data,"batchId"));
        success.addProperty("duplicate",true);
        outbox.acknowledge(second,BatchAck.verify(second.data,success));
        assertEquals(0,outbox.size());
        assertEquals(2,outbox.accepted());
    }
    @Test void partialAcknowledgementPreservesOnlySkippedItems() throws Exception {
        Payload p = make();
        p.observations.add(new Payload.Observation());
        Payload.Match match = new Payload.Match();
        match.matchId = "test";
        p.matches.add(match);
        outbox.store(p);
        Outbox.Batch batch = outbox.next();
        JsonObject result = reply("other");
        assertThrows(RuntimeException.class,()->BatchAck.verify(batch.data,result));
        result.addProperty("batchId",p.batchId);
        result.addProperty("received",1);
        result.addProperty("skipped",1);
        result.addProperty("status","partial");
        assertThrows(RuntimeException.class,()->BatchAck.verify(batch.data,result));
        result.add("skippedItems",JsonParser.parseString("[{\"stream\":\"matches\",\"index\":1}]"));
        assertThrows(RuntimeException.class,()->BatchAck.verify(batch.data,result));
        assertEquals(1,outbox.size());
        result.getAsJsonArray("skippedItems").get(0).getAsJsonObject().addProperty("index",0);
        outbox.acknowledge(batch,BatchAck.verify(batch.data,result));
        assertEquals(1,outbox.accepted());
        assertEquals(1,outbox.reviews());
        assertEquals(0,outbox.size());
        JsonObject review = Wire.parse(Files.readString(dir.resolve("review").resolve(batch.file.getFileName())));
        assertEquals(0,review.getAsJsonArray("observations").size());
        assertEquals(1,review.getAsJsonArray("matches").size());
    }
    @Test void rejectedTailsAndIndividualIndicesCannotOverlap() throws Exception {
        Payload p = make();
        for (int n=0;n<6;n++) {
            Payload.Match match = new Payload.Match();
            match.matchId="m"+n;
            p.matches.add(match);
        }
        JsonObject data=Wire.parse(Wire.GSON.toJson(p));
        JsonObject ack=reply(p.batchId);
        ack.addProperty("status","partial");
        ack.addProperty("skipped",4);
        ack.add("skippedItems", JsonParser.parseString("[{\"stream\":\"matches\",\"index\":0}]"));
        ack.add("skippedRanges", JsonParser.parseString("[{\"stream\":\"matches\",\"start\":3,\"count\":3}]"));
        BatchAck result=BatchAck.verify(data,ack);
        assertEquals(4,result.review.getAsJsonArray("matches").size());
        assertEquals("m5",Wire.string(result.review.getAsJsonArray("matches").get(3).getAsJsonObject(),"matchId"));
        ack.getAsJsonArray("skippedRanges").get(0).getAsJsonObject().addProperty("start",0);
        assertThrows(IllegalArgumentException.class,()->BatchAck.verify(data,ack));
        ack.getAsJsonArray("skippedRanges").get(0).getAsJsonObject().addProperty("start",5);
        assertThrows(IllegalArgumentException.class,()->BatchAck.verify(data,ack));
    }

    @Test void interruptedLegacyMarkerResumesFromDurablePayload() throws Exception {
        Path buffer = Files.createDirectories(dir.resolve("buffer"));
        Payload p = pair();
        String raw = Wire.GSON.toJson(p);
        String id = EirsClient.fingerprint(raw);
        Files.writeString(buffer.resolve("buffer-01.jsonl"),raw+"\n");
        assertTrue(outbox.importLegacy(buffer));
        Path marker = dir.resolve("imported/"+id.substring(0,2)+".seen");
        // Crash after pending file became durable, halfway through the ledger write.
        Files.writeString(marker,id.substring(0,15));
        outbox = new Outbox(dir,"demo",config,health);
        assertTrue(outbox.importLegacy(buffer));
        assertEquals(1,outbox.size());
        confirmPair(p);
        outbox = new Outbox(dir,"demo",config,health);
        assertTrue(outbox.importLegacy(buffer));
        assertNull(outbox.next());
    }

    @Test void largeLegacyMarkerSetChecksTailBeforeReimport() throws Exception {
        Path markers=Files.createDirectories(dir.resolve("imported"));
        String prefix="aa";
        StringBuilder entries=new StringBuilder();
        for (int i=0; i<=32768; i++) entries.append(prefix).append(String.format("%062x",i)).append('\n');
        Files.writeString(markers.resolve(prefix+".seen"),entries.toString());
        LegacyLedger ledger=new LegacyLedger(markers);
        assertTrue(ledger.contains(prefix+String.format("%062x",32768)));
        assertTrue(ledger.contains(prefix+String.format("%062x",1)));
        String newId=prefix+String.format("%062x",40000);
        assertFalse(ledger.contains(newId));
        ledger.record(newId);
        assertTrue(ledger.contains(newId));
    }

    @Test void legacyMigrationKeepsOriginalAndDoesNotReimport() throws Exception {
        Payload p = make(); p.observations.add(new Payload.Observation()); p.observations.add(new Payload.Observation());
        String line = Wire.GSON.toJson(p);
        Path buffer = Files.createDirectories(dir.resolve("buffer"));
        Files.writeString(buffer.resolve("buffer-01.jsonl"),line+"\n");
        Files.createDirectories(buffer.resolve("failed"));
        Files.writeString(buffer.resolve("failed/buffer-02.jsonl"),line+"\n");
        outbox.importLegacy(buffer);
        Outbox.Batch batch = outbox.next();
        assertEquals(line,batch.raw);
        outbox.acknowledge(batch,BatchAck.verify(batch.data,reply(p.batchId)));
        outbox.importLegacy(buffer);
        assertEquals(0,outbox.size());
        assertEquals(line+"\n",Files.readString(buffer.resolve("buffer-01.jsonl")));
        assertTrue(Files.isRegularFile(buffer.resolve("failed/buffer-02.jsonl")));
    }
    private Payload pair() {
        Payload p = make();
        p.observations.add(new Payload.Observation());
        p.observations.add(new Payload.Observation());
        return p;
    }
    private void confirmPair(Payload p) throws IOException {
        Outbox.Batch b = outbox.next();
        assertNotNull(b);
        assertEquals(p.batchId, Wire.string(b.data,"batchId"));
        outbox.acknowledge(b, BatchAck.verify(b.data,reply(p.batchId)));
    }

    @Test void rewritingDailyLegacyFileDoesNotHideNewBatchesOrRequeueOldOnes() throws Exception {
        Path buffer = Files.createDirectories(dir.resolve("buffer"));
        Path file = buffer.resolve("buffer-day.jsonl");
        Payload first=pair(), retained=pair(), replacement=pair(), last=pair();
        String a=Wire.GSON.toJson(first), b=Wire.GSON.toJson(retained);
        Files.writeString(file,a+"\n"+b+"\n");
        assertTrue(outbox.importLegacy(buffer));
        assertEquals(2,outbox.size());
        for (int i=0; i<2; i++) {
            Outbox.Batch next=outbox.next();
            outbox.acknowledge(next,BatchAck.verify(next.data,reply(Wire.string(next.data,"batchId"))));
        }
        // After a temporary return to the plugin the prefix is removed. A new batch
        // occupies the old line number, leaving the total number of lines unchanged.
        String changed=b+"\n"+Wire.GSON.toJson(replacement)+"\n";
        Files.writeString(file,changed);
        outbox=new Outbox(dir,"demo",config,health);
        assertTrue(outbox.importLegacy(buffer));
        assertEquals(1,outbox.size());
        confirmPair(replacement);
        assertEquals(changed,Files.readString(file));

        Files.delete(file);
        Files.writeString(file,Wire.GSON.toJson(last)+"\n");
        assertTrue(outbox.importLegacy(buffer));
        confirmPair(last);
        Files.writeString(file,b+"\n"+a+"\n");
        assertTrue(outbox.importLegacy(buffer));
        assertNull(outbox.next());
    }

    @Test void obsoleteOffsetDoesNotSilentlySkipReplacementAndMissingStreamPreservesWire() throws Exception {
        Path buffer=Files.createDirectories(dir.resolve("buffer"));
        Path legacy=buffer.resolve("buffer-test.jsonl");
        Files.writeString(Files.createDirectories(dir.resolve("imported")).resolve("buffer-test.jsonl.offset"),"2");
        Payload p=pair();
        JsonObject original=Wire.parse(Wire.GSON.toJson(p));
        original.remove("matches");
        String line=Wire.GSON.toJson(original);
        Files.writeString(legacy,line+"\n");
        assertTrue(outbox.importLegacy(buffer));
        assertEquals(1,outbox.size());
        outbox=new Outbox(dir,"demo",config,health);
        Outbox.Batch batch=outbox.next();
        assertEquals(line,batch.raw);
        assertEquals(0,batch.data.getAsJsonArray("matches").size());
        confirmPair(p);
        assertTrue(outbox.importLegacy(buffer));
        assertNull(outbox.next());
    }

    @Test void repeatedLegacyBatchAcrossFilesAndRepairedInvalidLine() throws Exception {
        Path buffer=Files.createDirectories(dir.resolve("buffer"));
        Path file=buffer.resolve("buffer-test.jsonl");
        Payload p=pair(),fixed=pair();
        String line=Wire.GSON.toJson(p);
        Files.writeString(file,"{broken\n"+line+"\n");
        assertTrue(outbox.importLegacy(buffer));
        confirmPair(p);
        Files.writeString(buffer.resolve("buffer-new.jsonl"),line+"\n");
        Files.writeString(file,Wire.GSON.toJson(fixed)+"\n"+line+"\n");
        outbox=new Outbox(dir,"demo",config,health);
        assertTrue(outbox.importLegacy(buffer));
        assertEquals(1,outbox.size());
        confirmPair(fixed);
        assertNull(outbox.next());
        assertEquals(1,notices.size());
    }

    @Test void malformedPendingDoesNotBlockOrReplaceEarlierReview() throws Exception {
        Path bad = dir.resolve("pending/0-incomplete.json");
        Files.writeString(bad,"{\"batchId\":");
        Path existing = dir.resolve("review/0-incomplete.json");
        Files.writeString(existing,"previous");
        outbox=new Outbox(dir,"demo",config,health);
        Payload valid=make();
        valid.observations.add(new Payload.Observation());
        valid.observations.add(new Payload.Observation());
        assertTrue(outbox.store(valid));
        Outbox.Batch b=outbox.next();
        assertEquals(valid.batchId,Wire.string(b.data,"batchId"));
        assertEquals(2,outbox.reviews());
        assertEquals("previous",Files.readString(existing));
        assertEquals(1,notices.size());
        outbox.acknowledge(b,BatchAck.verify(b.data,reply(valid.batchId)));
        assertNull(outbox.next());
    }

    @Test void legacyBrokenUtf8PreservesSourceAndImportsValidNeighbors() throws Exception {
        Path original=Files.createDirectories(dir.resolve("buffer")).resolve("buffer-day.jsonl");
        Payload a=make(), b=make();
        for (Payload p:List.of(a,b)) {
            p.observations.add(new Payload.Observation());
            p.observations.add(new Payload.Observation());
            p.serverName="测试 UTF-8";
        }
        JsonObject second = Wire.parse(Wire.GSON.toJson(b));
        second.addProperty("sentAt","old-format");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(Wire.GSON.toJson(a).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        raw.write(new byte[]{13,10,(byte)0xff,10});
        raw.write(Wire.bytes(second));
        Files.write(original,raw.toByteArray());
        assertTrue(outbox.importLegacy(original.getParent()));
        assertEquals(2,outbox.size());
        for(int i=0;i<2;i++) {
            Outbox.Batch batch=outbox.next();
            assertEquals("测试 UTF-8",Wire.string(batch.data,"serverName"));
            outbox.acknowledge(batch,BatchAck.verify(batch.data,reply(Wire.string(batch.data,"batchId"))));
        }
        assertTrue(outbox.importLegacy(original.getParent()));
        assertNull(outbox.next());
        assertEquals(4,outbox.accepted());
        assertEquals(1,notices.size());
        assertArrayEquals(raw.toByteArray(),Files.readAllBytes(original));
    }

    @Test void shortFailuresAreSilentAndAllLanesMustRecover() {
        for (String lane : List.of("upload","sync","ack")) {
            for (int i=0;i<3;i++) health.failed(lane,10000L*i,"timeout");
        }
        health.tick(59999); assertTrue(notices.isEmpty());
        health.tick(60000);
        for (int i=0;i<100;i++) health.failed("upload",60000+i,"timeout");
        assertEquals(1,notices.size());
        for (String lane : List.of("sync","ack","upload")) health.ok(lane,70000,2);
        health.ok("upload",99999,1);
        health.ok("sync",100000,1);
        health.ok("ack",100000,1);
        assertEquals(1,notices.size());
        health.failed("upload",100001,"timeout");
        health.ok("upload",100100,1);
        health.ok("upload",130100,1);
        assertEquals(2,notices.size());
        assertTrue(notices.get(1).contains("恢复"));
    }
    @Test void restartKeepsOneIncidentAcrossAllEnabledLanes() throws Exception {
        var both = java.util.Set.of("sync","upload");
        health.resume(dir, both, 0);
        for (long t : new long[]{1,20000,60001}) health.failed("sync", t, "unavailable");
        health.failed("upload", 61000, "unavailable");
        assertEquals(1, notices.size());
        Health restarted = new Health(config, notices::add);
        restarted.resume(dir, both, 0);
        for (long t : new long[]{1,20000,60001}) restarted.failed("upload", t, "unavailable");
        assertEquals(1, notices.size());
        restarted.ok("sync", 61000, 1);
        restarted.ok("sync", 91000, 1);
        assertEquals(1, notices.size());
        assertTrue(restarted.awaitingSuccess("upload"));
        restarted.ok("upload", 91001, 1);
        assertFalse(restarted.awaitingSuccess("upload"));
        restarted.ok("upload", 121001, 0);
        assertEquals(2, notices.size());
        assertFalse(Files.exists(dir.resolve("incident.txt")));
        Health clean = new Health(config, notices::add);
        clean.resume(dir, both, 0);
        assertFalse(clean.recovering("upload"));
    }
    @Test void quietStillReportsLocalDataRiskOnce() {
        config.logLevel = "quiet";
        for (int i=0;i<10;i++) health.failed("upload",60000L*i,"timeout");
        assertTrue(notices.isEmpty());
        for (int i=0;i<3;i++) health.problem("缓存已满");
        assertEquals(1,notices.size());
    }
    @Test void retriesAreBoundedAndHonorProviderWait() {
        assertArrayEquals(new int[]{5,15,30,60,120,300,300},
            java.util.stream.IntStream.rangeClosed(0,6).map(Retry::seconds).toArray());
        Retry retry = new Retry(0);
        retry.failure(0,new EirsClient.Failure(429,600));
        assertFalse(retry.request(300000));
        assertFalse(retry.ready(599999));
        assertTrue(retry.ready(600000));
    }
    @Test void registeredServerKeyUsesUnpaddedPublicKey() {
        cnkd.next.eirs.tofu.TofuIdentity identity = cnkd.next.eirs.tofu.TofuIdentity.loadOrCreate(dir,"demo");
        EirsClient client = new EirsClient(config,cnkd.next.eirs.tofu.AuthStrategy.decide(config,identity));
        String normalized = Base64.getEncoder().withoutPadding().encodeToString(
            Base64.getDecoder().decode(identity.publicKeyBase64()));
        assertEquals("demo-" + EirsClient.fingerprint(normalized).substring(0,12),client.key);
    }
    @Test void migrationModesAndExplicitSwitches() throws Exception {
        assertEquals("external",PluginConfig.load(dir,true).runtimeMode);
        assertFalse(Files.exists(dir.resolve("config.json")));
        assertEquals("builtin",PluginConfig.load(dir,false).runtimeMode);
        Files.writeString(dir.resolve("config.json"),"{\"runtimeMode\":\"observe\",\"uploadEnabled\":false}");
        PluginConfig loaded=PluginConfig.load(dir,true);
        assertFalse(loaded.banApplyToEngine); assertFalse(loaded.uploadEnabled);
        assertThrows(IOException.class,()->EirsEngine.open(dir,loaded,"sample",1234,notices::add));
        assertFalse(Files.exists(dir.resolve("tofu-identity.json")));
        loaded.runtimeMode="off";
        assertNull(EirsEngine.open(dir,loaded,"sample",1234,notices::add));
    }
    @Test void capacityReservesSpaceForVerdicts() {
        config.queueCapacity = 64;
        BatchWriter writer = new BatchWriter(config,outbox,this::make,health);
        for (int n=0;n<64;n++) writer.offer(new Payload.Observation());
        assertTrue(writer.offer(new Payload.Match()));
        assertEquals(4,writer.lost());
        writer.start(); writer.close();
        assertTrue(outbox.size()>0);
    }
    @Test void resumesLegacyImportWhenQuotaBecomesAvailable() throws Exception {
        PluginConfig small = new PluginConfig();
        small.bufferMaxMb = 1;
        Outbox q = new Outbox(dir,"demo",small,health);
        Payload one = make(), two = make();
        one.serverName = two.serverName = "z".repeat(580000);
        one.observations.add(new Payload.Observation());
        two.observations.add(new Payload.Observation());
        Path original = Files.createDirectories(dir.resolve("buffer")).resolve("buffer-01.jsonl");
        Files.writeString(original,Wire.GSON.toJson(one)+"\n"+Wire.GSON.toJson(two)+"\n");
        assertFalse(q.importLegacy(original.getParent()));
        assertEquals(1,q.size());
        assertEquals(0,q.dropped());
        assertEquals(1,notices.size());
        Outbox.Batch b = q.next();
        assertEquals(one.batchId,Wire.string(b.data,"batchId"));
        JsonObject ok = reply(one.batchId);
        ok.addProperty("received",1);
        q.acknowledge(b,BatchAck.verify(b.data,ok));
        assertTrue(q.importLegacy(original.getParent()));
        assertEquals(1,q.size());
        assertEquals(two.batchId,Wire.string(q.next().data,"batchId"));
        assertTrue(q.importLegacy(original.getParent()));
        assertEquals(1,q.size());
        assertTrue(Files.exists(original));
    }
    @Test void largeMixedPayloadSplitsWithoutMutatingOrDuplicatingIt() throws Exception {
        Payload source = make();
        source.sentAt -= 8L*86400000;
        Payload.Observation observation = new Payload.Observation();
        observation.name="a".repeat(500000);
        Payload.Match match = new Payload.Match();
        match.mapName="b".repeat(500000);
        source.observations.add(observation);
        source.matches.add(match);
        assertTrue(outbox.store(source));
        assertTrue(outbox.store(source));
        assertEquals(2,outbox.size());
        assertEquals(1,source.observations.size());
        assertEquals(1,source.matches.size());
        Set<String> ids = new HashSet<>();
        while (outbox.size()>0) {
            Outbox.Batch batch=outbox.next();
            String id=Wire.string(batch.data,"batchId");
            assertTrue(ids.add(id));
            assertEquals(id.endsWith("-a")?1:0,batch.data.getAsJsonArray("observations").size());
            assertEquals(id.endsWith("-b")?1:0,batch.data.getAsJsonArray("matches").size());
            JsonObject ok=reply(id);
            ok.addProperty("received",1);
            outbox.acknowledge(batch,BatchAck.verify(batch.data,ok));
        }
        assertEquals(Set.of(source.batchId+"-a",source.batchId+"-b"),ids);
        assertEquals(2,outbox.lateBatches());
        assertEquals(0,outbox.usedBytes());
    }
    @Test void capacityPressureKeepsPriorBatchesAndCountsDroppedEvents() throws Exception {
        config.bufferMaxMb=1;
        outbox = new Outbox(dir,"demo",config,health);
        Payload large=make();
        large.serverName="s".repeat(880000);
        large.observations.add(new Payload.Observation());
        assertTrue(outbox.store(large));
        assertTrue(outbox.pressure());
        assertEquals(1048576,outbox.maxBytes());
        Payload later=make();
        later.observations.add(new Payload.Observation());
        later.matches.add(new Payload.Match());
        later.serverName="s".repeat(200000);
        assertFalse(outbox.store(later));
        assertFalse(outbox.store(later));
        assertEquals(4,outbox.dropped());
        assertEquals(1,notices.size());
        assertEquals(large.batchId,Wire.string(outbox.next().data,"batchId"));
    }
    @Test void aHundredStopsSealAllAcceptedEventsWithoutLinger() throws Exception {
        config.lingerMs=30000;
        for(int i=0;i<100;i++) {
            BatchWriter writer=new BatchWriter(config,outbox,this::make,health);
            writer.start();
            for(int n=0;n<16;n++) assertTrue(writer.offer(new Payload.Observation()));
            assertTimeout(Duration.ofSeconds(3),writer::close);
            assertEquals(0,writer.lost());
        }
        outbox = new Outbox(dir,"demo",config,health);
        assertEquals(100,outbox.size());
        while(outbox.size()>0) {
            Outbox.Batch batch=outbox.next();
            JsonObject ok=reply(Wire.string(batch.data,"batchId"));
            ok.addProperty("received",16);
            outbox.acknowledge(batch,BatchAck.verify(batch.data,ok));
        }
        assertEquals(1600,outbox.accepted());
        assertTrue(notices.isEmpty());
    }
}
