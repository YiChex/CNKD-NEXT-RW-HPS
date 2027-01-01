// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** One incident per instance, separate retry state per workload. Times are monotonic milliseconds. */
final class Health implements LogSink {
    private static final class Lane {
        long firstFailure, firstGood = -1;
        int attempts;
        Lane(long now) { firstFailure = now; }
    }
    private final Map<String, Lane> lanes = new TreeMap<>();
    private final Set<String> localProblems = new HashSet<>();
    private final Consumer<String> output;
    private final PluginConfig c;
    private boolean announced;
    private Path incident;
    private String recorded = "";
    private long remoteFailures, localErrors;
    private String last = "无";
    private long delivered, atIncident;
    synchronized void delivered(int n) { delivered += n; }
    Health(PluginConfig c, Consumer<String> output) { this.c = c; this.output = output; }
    // Only channel names are persisted. A restart during a long outage must not announce it twice.
    synchronized void resume(Path root, Set<String> enabled, long now) {
        incident = root.resolve("incident.txt");
        try {
            if (!Files.isRegularFile(incident)) return;
            if (Files.size(incident) > 512) throw new IOException("invalid incident");
            for (String name : Files.readAllLines(incident)) {
                if (enabled.contains(name)) lanes.put(name, new Lane(now));
            }
            announced = !lanes.isEmpty();
            recorded = Files.readString(incident);
            save();
        } catch (IOException | RuntimeException ex) {
            problem("故障提示状态无法读取");
        }
    }
    private void save() {
        if (incident == null) return;
        String next = announced ? String.join("\n", lanes.keySet()) : "";
        if (recorded.equals(next)) return;
        try {
            if (next.isEmpty()) Files.deleteIfExists(incident);
            else Filesafe.replace(incident, next.getBytes(StandardCharsets.UTF_8));
            recorded = next;
            clear("故障提示状态无法写入");
        } catch (IOException | RuntimeException ex) {
            problem("故障提示状态无法写入");
        }
    }
    synchronized boolean awaitingSuccess(String name) {
        Lane lane = lanes.get(name);
        return lane != null && lane.firstGood < 0;
    }
    synchronized void failed(String name, long now, String reason) {
        Lane lane = lanes.computeIfAbsent(name, k -> new Lane(now));
        if (lane.firstGood >= 0) {
            lane.attempts = 0;
            lane.firstFailure = now;
        }
        lane.attempts++;
        lane.firstGood = -1;
        last = name + " " + reason;
        remoteFailures++;
        tick(now);
        if (announced) save();
    }
    synchronized void tick(long now) {
        if (announced || "quiet".equalsIgnoreCase(c.logLevel)) return;
        if (lanes.values().stream().anyMatch(l -> l.firstGood < 0 && l.attempts >= 3 && now - l.firstFailure >= 1000L*c.outageNoticeSeconds)) {
            announced = true;
            atIncident = delivered;
            save();
            output.accept("EIRS 部分服务暂不可用，游戏继续运行。输入 eirs status 查看状态。");
        }
    }
    synchronized boolean recovering(String name) { return lanes.containsKey(name); }
    synchronized void ok(String name, long now, int pending) {
        Lane lane = lanes.get(name);
        if (lane == null) return;
        if (lane.firstGood < 0) lane.firstGood = now;
        if (now - lane.firstGood < 30000) return;
        lanes.remove(name);
        if (announced && lanes.isEmpty()) {
            announced = false;
            if (!"quiet".equalsIgnoreCase(c.logLevel))
                output.accept("EIRS 已恢复，本次运行期间确认 " + (delivered-atIncident) + " 条，待补传 " + pending + " 批。");
        }
        save();
    }
    synchronized void problem(String kind) {
        if (localProblems.add(kind)) {
            localErrors++;
            output.accept("EIRS " + kind + "，请查看 eirs status detail。");
        }
    }
    synchronized void clear(String kind) { localProblems.remove(kind); }
    synchronized String detail() {
        return "异常通道=" + lanes.keySet() + " 最近失败=" + last + " 故障次数=" + remoteFailures
            + " 本地异常=" + localErrors + " " + localProblems;
    }
    // Local callbacks must never dump player details or full exceptions on the game console.
    public void info(String s) {}
    public synchronized void warn(String s) { localErrors++; }
    public void error(String s) { problem("采集异常"); }
    public void error(String s, Throwable t) { error(s); }
}
