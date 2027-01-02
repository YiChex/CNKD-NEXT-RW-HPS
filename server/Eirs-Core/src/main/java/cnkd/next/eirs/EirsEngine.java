// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import cnkd.next.eirs.tofu.*;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One engine per running NEXT instance. The game adapter never waits for an HTTP response. */
public final class EirsEngine implements AutoCloseable {
    private static final String SYNC = "名单", ACK = "回执", UPLOAD = "上报";
    private final String boot = UUID.randomUUID().toString(), instance;
    private final PluginConfig config;
    private final Health health;
    private final Diagnostics diagnostics;
    private final EirsClient client;
    private final int port;
    private final Path legacyBuffer;
    private final AtomicBoolean started = new AtomicBoolean();
    private final PolicyStore policy;
    private final SessionTracker sessions;
    private final IdentityQualityTracker quality = new IdentityQualityTracker();
    private final Outbox outbox;
    private final BatchWriter writer;
    private final ScheduledExecutorService workers;
    private final Retry sync, acknowledge, upload;
    private final AtomicBoolean closing = new AtomicBoolean(), syncing = new AtomicBoolean();
    private final AtomicReference<String> receipt = new AtomicReference<>();
    private final LongAdder[] results = {new LongAdder(),new LongAdder(),new LongAdder(),new LongAdder()};
    private final AtomicLong sequence = new AtomicLong();
    private volatile long firstUpload, nextProbe, nextMaintenance, nextManual;
    private volatile boolean registration, registrationAttempted, importComplete;
    private volatile String lastTarget = "未知", lastReceipt = "尚无确认";
    private String probe;
    private volatile long lastPullCompleted = -1;
    private long priorityFrom, priorityUntil;

    private static final long CLOCK_ORIGIN = System.nanoTime();
    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-CLOCK_ORIGIN); }

    public static EirsEngine open(Path dir, PluginConfig config, String engineId, int port,
                                  Consumer<String> output) throws IOException {
        EirsEngine engine = prepare(dir,config,engineId,port,output);
        if (engine != null) engine.start();
        return engine;
    }

    /** The host installs this policy reader in the admission path before starting any receipt worker. */
    public static EirsEngine prepare(Path dir, PluginConfig config, String engineId, int port,
                                     Consumer<String> output) throws IOException {
        if (!("observe".equals(config.runtimeMode) || "builtin".equals(config.runtimeMode))
            || (!config.banSyncEnabled && !config.uploadEnabled)) return null;
        Files.createDirectories(dir);
        TofuIdentity identity = null;
        if (config.token.isEmpty() && config.autoRegister) {
            if (!config.uploadEnabled && !Files.isRegularFile(dir.resolve("tofu-identity.json")))
                throw new IOException("No registered identity");
            identity = TofuIdentity.loadOrCreate(dir, ServerIdentity.derive(engineId,dir));
        }
        AuthStrategy auth = AuthStrategy.decide(config, identity);
        if (!auth.isUsable()) throw new IOException("Identity unavailable");
        return new EirsEngine(dir,config,new EirsClient(config,auth),port,output);
    }

    private EirsEngine(Path dir, PluginConfig config, EirsClient client, int port,
                       Consumer<String> output) throws IOException {
        this.port = port;
        this.legacyBuffer = dir.resolve("buffer");
        this.config = config;
        this.client = client;
        this.health = new Health(config,output);
        this.sessions = new SessionTracker(health);
        Path root = dir.resolve("builtin").resolve(client.directory());
        this.instance = Filesafe.instance(root);
        diagnostics = new Diagnostics(root,config,health);
        policy = new PolicyStore(root, client.key, instance, config, System::currentTimeMillis, EirsEngine::now);
        if (config.banSyncEnabled) {
            try { policy.restore(); }
            catch (IOException | RuntimeException invalid) { health.problem("本地名单无法恢复"); }
        }
        Outbox queue = null;
        if (config.uploadEnabled) {
            try { queue = new Outbox(root,client.pluginId,config,health); }
            catch (IOException unavailable) { health.problem("缓存目录不可用，已暂停上报"); }
        }
        outbox = queue;
        writer = queue == null ? null : new BatchWriter(config,queue,this::payload,health);
        long start = now();
        var enabled = new java.util.HashSet<String>();
        if (config.banSyncEnabled) { enabled.add(SYNC); enabled.add(ACK); }
        if (writer != null) enabled.add(UPLOAD);
        health.resume(root, enabled, start);
        sync = new Retry(start+ThreadLocalRandom.current().nextInt(4001));
        acknowledge = new Retry(start);
        upload = new Retry(start);
        firstUpload = config.banSyncEnabled ? start+5000 : start;
        workers = Executors.newScheduledThreadPool(4, task -> {
            Thread t = new Thread(task,"eirs-worker");
            t.setDaemon(true);
            return t;
        });
    }

    private Supplier<Boolean> roomOccupied;
    public void start() { start(null); }

    /** Optional local snapshot, sampled on the receipt worker. Null means no room evidence. */
    public void start(Supplier<Boolean> roomOccupied) {
        if (closing.get() || !started.compareAndSet(false,true)) return;
        this.roomOccupied = roomOccupied;
        if (config.banSyncEnabled) {
            schedule(this::pull,250);
            schedule(this::sendReceipt,250);
        }
        if (writer != null) {
            writer.start();
            schedule(this::resumeImport,60000);
            schedule(this::transmit,250);
        }
        schedule(this::tick,1000);
    }

    private void resumeImport() {
        if (importComplete || outbox.pressure()) return;
        try {
            importComplete = outbox.importLegacy(legacyBuffer);
            if (importComplete) health.clear("旧缓存导入未完成");
        } catch (IOException | RuntimeException error) {
            if (!closing.get()) health.problem("旧缓存导入未完成");
        }
    }

    private void schedule(Runnable task, long interval) {
        workers.scheduleWithFixedDelay(() -> {
            if (closing.get()) return;
            try { task.run(); }
            catch (RuntimeException error) { health.problem("后台任务异常"); }
        },0,interval,TimeUnit.MILLISECONDS);
    }
    private int pending() { return outbox == null ? 0 : outbox.size(); }

    private void failed(String lane, Retry retry, Exception error) {
        if (closing.get()) return;
        long at = now();
        retry.failure(at,error);
        String code = error instanceof EirsClient.Failure ? "HTTP " + ((EirsClient.Failure)error).http
            : error instanceof IOException ? "通信异常" : "响应不符合协议";
        if (SYNC.equals(lane) && error instanceof EirsClient.Failure && ((EirsClient.Failure)error).http == 404)
            code += "，请检查主站名单 v2 地址，内置模式不采用缺少有效期的 v1 名单";
        health.failed(lane,at,code);
        diagnostics.record(lane + " " + code + " " + retry.status(at));
    }

    private void pull() {
        if (!sync.ready(now()) || !syncing.compareAndSet(false,true)) return;
        try {
            JsonObject data = client.snapshot(instance,boot,policy.known());
            long target = Wire.id(data,"revision");
            Wire.require(client.key.equals(Wire.string(data,"serverKey")));
            lastTarget = Long.toString(target);
            registrationAttempted = false;
            PolicyStore.View view;
            try {
                view = policy.apply(data);
                health.clear("名单持久化失败");
                health.clear("本地名单无法恢复");
            } catch (IOException | RuntimeException bad) {
                if (bad instanceof IOException) health.problem("名单持久化失败");
                queueReceipt(target,"failed",0,0);
                throw bad;
            }
            int count = policy.effective(view);
            String state = count == view.size() ? (config.banApplyToEngine ? "applied" : "observed") : "stale";
            queueReceipt(view.revision,state,count,view.generated);
            long at = now();
            sync.success(at,config.banSyncIntervalSeconds * 1000L + ThreadLocalRandom.current().nextInt(-5000,5001));
            health.ok(SYNC,at,pending());
            diagnostics.record("名单 v"+view.revision+" "+state+" "+count);
        } catch (Exception error) {
            if (error instanceof EirsClient.Failure && ((EirsClient.Failure)error).http == 401
                && writer != null && config.autoRegister && config.token.isEmpty() && !registrationAttempted) {
                // A new install is first registered by ingest. Never mark a normal first registration as an outage.
                sync.failure(now(),error);
                registrationAttempted = true;
                registration = true;
                firstUpload = now();
            } else failed(SYNC,sync,error);
        } finally { lastPullCompleted = now(); syncing.set(false); }
    }

    private void queueReceipt(long revision, String state, int count, long snapshotAt) {
        JsonObject body = new JsonObject();
        body.addProperty("instanceId",instance);
        body.addProperty("bootId",boot);
        body.addProperty("sequence",Long.toString(sequence.incrementAndGet()));
        body.addProperty("revision",Long.toString(revision));
        body.addProperty("mode",config.banApplyToEngine ? "builtin" : "observe");
        body.addProperty("state",state);
        body.addProperty("effectiveCount",count);
        JsonObject stats = new JsonObject();
        stats.addProperty("upload", !config.uploadEnabled ? "off" : writer == null ? "unavailable" : "on");
        stats.addProperty("pendingBatches",pending());
        stats.addProperty("queuedEvents",writer == null ? 0 : writer.size());
        stats.addProperty("reviewBatches",outbox == null ? 0 : outbox.reviews());
        stats.addProperty("discardedEvents",writer == null ? 0 : writer.lost()+outbox.dropped());
        stats.addProperty("exactOfflineSeconds",config.exactOfflineSeconds);
        stats.addProperty("segmentOfflineSeconds",config.segmentOfflineSeconds);
        if (outbox != null) {
            stats.addProperty("bufferBytes",outbox.usedBytes());
            stats.addProperty("bufferLimitBytes",outbox.maxBytes());
            stats.addProperty("oldestAgeSeconds",outbox.oldestAgeSeconds(System.currentTimeMillis()));
            stats.addProperty("lateBatches",outbox.lateBatches());
            if (roomOccupied != null && snapshotAt > 0) {
                // Bind to the server snapshot, so a delayed retry cannot make an old sample fresh.
                // A missing or resetting game room must never invalidate an applied policy.
                try {
                    Boolean occupied = roomOccupied.get();
                    if (occupied != null) {
                        JsonObject room = new JsonObject();
                        room.addProperty("state",occupied ? "occupied" : "empty");
                        room.addProperty("snapshotAt",snapshotAt);
                        stats.add("room",room);
                    }
                } catch (RuntimeException unavailable) { /* omit this optional observation */ }
            }
        }
        body.add("telemetry",stats);
        receipt.set(Wire.GSON.toJson(body));
    }

    private void sendReceipt() {
        String next = receipt.get();
        if (next == null || !acknowledge.ready(now())) return;
        try {
            client.acknowledge(next);
            JsonObject sent = Wire.parse(next);
            lastReceipt = "v" + Wire.string(sent,"revision")+" "+Wire.string(sent,"state");
            receipt.compareAndSet(next,null);
            acknowledge.success(now(),0);
            health.ok(ACK,now(),pending());
            firstUpload = now();
        } catch (Exception error) {
            failed(ACK,acknowledge,error);
            if (error instanceof EirsClient.Failure && ((EirsClient.Failure)error).http == 409) {
                receipt.compareAndSet(next,null);
                sync.request(now());
            }
        }
    }

    private Payload payload() {
        Payload p = new Payload();
        p.serverId = client.pluginId;
        p.serverName = config.serverName;
        p.gamePort = port;
        p.pluginId = "identity.reporter";
        p.pluginVersion = "next-builtin/2";
        p.batchId = UUID.randomUUID().toString();
        p.sentAt = System.currentTimeMillis();
        return p;
    }

    // Give a recovering list and its receipt a head start before a backlog. This never sleeps
    // on a worker or blocks reporting indefinitely when the list service alone stays down.
    private boolean waitForPolicy(long at) {
        if (!config.banSyncEnabled || registration || !health.awaitingSuccess(UPLOAD)) return false;
        if (priorityUntil != 0) {
            if (at < priorityUntil && (lastPullCompleted < priorityFrom || receipt.get() != null)) return true;
            priorityUntil = 0;
            return false;
        }
        boolean refresh = health.awaitingSuccess(SYNC) && at - lastPullCompleted > 4000;
        if (refresh && (syncing.get() || sync.request(at) || sync.ready(at))) {
            priorityFrom = at;
        } else if (receipt.get() != null) {
            priorityFrom = lastPullCompleted;
        } else return false;
        priorityUntil = at + 11000;
        return true;
    }

    private void transmit() {
        long at = now();
        if (at < firstUpload || !upload.ready(at) || waitForPolicy(at)) return;
        Outbox.Batch batch;
        try {
            batch = outbox.next();
            if (batch == null) {
                if (!registration && (!health.recovering(UPLOAD) || at < nextProbe)) return;
                if (probe == null) probe = Wire.GSON.toJson(payload());
                batch = new Outbox.Batch(null,probe);
            }
        } catch (Exception failure) {
            health.problem("待传缓存不可读");
            upload.failure(now(),failure);
            return;
        }
        BatchAck ack;
        try { ack = BatchAck.verify(batch.data,client.upload(batch.raw)); }
        catch (Exception error) { failed(UPLOAD,upload,error); return; }
        if (batch.file != null) {
            try {
                outbox.acknowledge(batch,ack);
                health.clear("待传缓存不可读");
                health.clear("缓存确认写入失败");
            } catch (IOException | RuntimeException error) {
                health.problem("缓存确认写入失败");
                upload.failure(now(),error);
                return;
            }
        }
        if (registration) {
            registration = false;
            sync.request(now());
        }
        probe = null;
        nextProbe = now()+30000;
        upload.success(now(),1000);
        health.delivered(ack.accepted);
        health.ok(UPLOAD,now(),pending());
        diagnostics.record("批次已确认="+ack.accepted+" 需复核="+ack.skipped+" 待补传="+pending());
    }

    private void tick() {
        long at = now();
        health.tick(at);
        if (writer != null && writer.lost() > 0) health.problem("事件队列已满");
        if (at >= nextMaintenance) {
            nextMaintenance = at + 60000;
            quality.evictExpired(System.currentTimeMillis());
            sessions.evictClosed(config.sessionTrackLimit);
        }
    }

    /** Return the joint decision without changing local administration data. */
    public boolean denied(boolean local, String ip, String segment) {
        boolean cloud = config.banSyncEnabled && policy.matches(ip,segment);
        results[(local ? 1 : 0) + (cloud ? 2 : 0)].increment();
        return local || (config.banApplyToEngine && cloud);
    }
    public boolean cloudDenied(String ip) {
        if (!config.banSyncEnabled || !config.banApplyToEngine) return false;
        String segment = null;
        try { segment = PolicyStore.segmentKey(ip); } catch (RuntimeException ignored) { /* IPv6 */ }
        return policy.matches(ip,segment);
    }
    public boolean capturing() { return writer != null && !closing.get(); }
    public synchronized void joined(Payload.Observation event) {
        if (!capturing()) return;
        event.at = System.currentTimeMillis();
        event.eventId = UUID.randomUUID().toString();
        event.eventType = "join";
        if (config.recordSessions && (sessions.activeCount() < config.sessionTrackLimit || sessions.isActive(event.connectHexId))) {
            event.sessionId = sessions.onJoin(event.connectHexId,event.name,event.ip,event.ipLong24,
                event.ipCountry,event.position,event.team,event.at);
        }
        if (quality.process(event) == null && !config.rawObservationMode && event.sessionId == null) return;
        writer.offer(event);
    }
    public synchronized void left(String id, String name, boolean ai) {
        if (!capturing()) return;
        long at = System.currentTimeMillis();
        Payload.Observation event = config.recordSessions ? sessions.onLeave(id,name,at) : null;
        if (event == null) {
            event = new Payload.Observation();
            event.name = name; event.connectHexId = id; event.at = event.lastSeenAt = at;
            event.eventType = "leave";
            event.identityQuality = IdentityQualityTracker.isInvalidId(id) ? "invalid" : "weak";
        }
        event.ai = ai;
        event.eventId = UUID.randomUUID().toString();
        writer.offer(event);
    }
    public void finished(Payload.Match match) { if (capturing()) writer.offer(match); }
    public void callbackFailure() { health.problem("宿主采集异常"); }

    public synchronized String requestSync() {
        if (!config.banSyncEnabled) return "名单同步已关闭";
        long at = now();
        if (syncing.get() || at < nextManual || !sync.request(at)) return "已排队或等待重试";
        nextManual = at + 5000;
        return "已排队异步同步";
    }
    public String status(boolean detail) {
        long at = now();
        String view = config.banSyncEnabled ? policy.status(detail) : "名单已关闭";
        String mode = config.banApplyToEngine ? "builtin" : "observe";
        String basic = "EIRS " + mode + " " + view + " 目标=" + lastTarget + " 回执=" + lastReceipt
            + " 待回执=" + (receipt.get()==null ? 0 : 1) + (writer == null ? (config.uploadEnabled ? " 上报不可用" : " 上报关闭") : " 待补传=" + pending());
        if (!detail) return basic;
        return basic + "\n实例=" + instance + " 服务器=" + client.key
            + "\n未命中/仅本地/仅云端/两者=" + results[0].sum()+"/"+results[1].sum()+"/"+results[2].sum()+"/"+results[3].sum()
            + (config.banSyncEnabled ? "\n名单 " + sync.status(at) + " 回执 " + acknowledge.status(at) : "")
            + (writer == null ? "" : "\n上报 " + upload.status(at)+" "+writer.status()+"\n"+outbox.detail())
            + (writer != null && !importComplete ? "\n旧缓存等待导入" : "")
            + "\n" + health.detail();
    }

    @Override public void close() {
        if (!closing.compareAndSet(false,true)) return;
        workers.shutdownNow();
        if (writer != null) writer.close();
    }
}
