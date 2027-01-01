// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/** Wake on size, verdict, timeout or shutdown. Only this thread owns a dequeued batch. */
final class BatchWriter implements AutoCloseable {
    private final PluginConfig config;
    private final Outbox outbox;
    private final Supplier<Payload> factory;
    private final Health health;
    private final ArrayDeque<Object> events = new ArrayDeque<>();
    private final Thread worker;
    private final LongAdder lostObservations = new LongAdder(), lostMatches = new LongAdder();
    private volatile boolean closing;
    private long firstAt;
    private boolean flush;

    BatchWriter(PluginConfig config, Outbox outbox, Supplier<Payload> factory, Health health) {
        this.config = config;
        this.outbox = outbox;
        this.factory = factory;
        this.health = health;
        worker = new Thread(this::loop, "eirs-journal");
        worker.setDaemon(true);
    }
    void start() { worker.start(); }
    synchronized boolean offer(Object event) {
        if (closing) return false;
        boolean verdict = event instanceof Payload.Match;
        boolean important = verdict || "leave".equals(((Payload.Observation)event).eventType);
        int reserved = Math.max(2,config.queueCapacity / 16);
        int bound = important ? config.queueCapacity : config.queueCapacity - reserved;
        if (events.size() >= bound) {
            if (verdict) lostMatches.increment();
            else lostObservations.increment();
            return false;
        }
        if (events.isEmpty()) firstAt = System.nanoTime();
        events.addLast(event);
        flush |= important;
        if (flush || events.size() == 1 || events.size() >= config.batchSize) notifyAll();
        return true;
    }
    private synchronized Payload drain() throws InterruptedException {
        while (!closing) {
            if (events.isEmpty()) wait();
            else {
                long left = config.lingerMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-firstAt);
                if (left <= 0 || flush || events.size() >= config.batchSize) break;
                wait(left);
            }
        }
        if (events.isEmpty()) return null;
        Payload batch = factory.get();
        for (int i = 0; i < config.batchSize && !events.isEmpty(); i++) {
            Object item = events.removeFirst();
            if (item instanceof Payload.Observation) batch.observations.add((Payload.Observation)item);
            else batch.matches.add((Payload.Match)item);
        }
        flush = !events.isEmpty();
        return batch;
    }
    private void loop() {
        Payload batch = null;
        while (true) {
            try {
                if (batch == null) batch = drain();
                if (batch == null) return;
                outbox.store(batch);
                batch = null;
                health.clear("缓存不可写");
            } catch (InterruptedException wake) {
                // Re-evaluate close without losing an owned batch.
            } catch (IOException | RuntimeException failure) {
                health.problem("缓存不可写");
                if (closing) {
                    if (batch != null) {
                        lostMatches.add(batch.matches.size());
                        lostObservations.add(batch.observations.size());
                    }
                    if (batch == null) return;
                    batch = null;
                } else {
                    synchronized (this) {
                        try { if (!closing) wait(1000); }
                        catch (InterruptedException wake) { /* recheck */ }
                    }
                }
            }
        }
    }
    synchronized int size() { return events.size(); }
    long lost() { return lostMatches.sum() + lostObservations.sum(); }
    String status() { return "内存队列=" + size() + " 丢弃观测=" + lostObservations.sum() + " 丢弃对局=" + lostMatches.sum(); }
    public void close() {
        synchronized (this) {
            closing = true;
            notifyAll();
        }
        try { worker.join(2800); }
        catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        if (worker.isAlive()) health.problem("停服缓存未封存完毕");
        if (lost() != 0) health.problem("事件未完整保存");
    }
}
