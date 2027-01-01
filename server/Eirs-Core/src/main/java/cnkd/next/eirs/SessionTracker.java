// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class SessionTracker {

    private static final class Session {
        final String sessionId;
        final String connectHexId;
        final String name;
        final String ip;
        final String ipLong24;
        final String ipCountry;
        final int position;
        final int team;
        final long joinedAt;
        final String previousSessionId;

        Session(String sessionId, String connectHexId, String name, String ip, String ipLong24,
                String ipCountry, int position, int team, long joinedAt, String previousSessionId) {
            this.sessionId = sessionId;
            this.connectHexId = connectHexId;
            this.name = name;
            this.ip = ip;
            this.ipLong24 = ipLong24;
            this.ipCountry = ipCountry;
            this.position = position;
            this.team = team;
            this.joinedAt = joinedAt;
            this.previousSessionId = previousSessionId;
        }
    }

    private final Map<String, Session> active = new ConcurrentHashMap<>();
    private final Map<String, String> lastClosed = new ConcurrentHashMap<>();

    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong joinCount = new AtomicLong();
    private final AtomicLong leaveCount = new AtomicLong();
    private final AtomicLong unmatchedLeaveCount = new AtomicLong();

    private final LogSink log;

    public SessionTracker(LogSink log) {
        this.log = log;
    }

    public String onJoin(String connectHexId, String name, String ip, String ipLong24,
                         String ipCountry, int position, int team, long at) {
        if (IdentityQualityTracker.isInvalidId(connectHexId)) {
            return null;   // 无有效身份，无法配对，不追踪
        }
        String key = norm(connectHexId);

        Session existing = active.get(key);
        if (existing != null) {
            // A recovered seat retains its original session. This is an expected lifecycle event.
            return existing.sessionId;
        }

        String sid = "s" + Long.toString(at, 36) + "-" + seq.incrementAndGet();
        String prev = lastClosed.get(key);

        active.put(key, new Session(sid, connectHexId, name, ip, ipLong24, ipCountry,
            position, team, at, prev));
        joinCount.incrementAndGet();
        return sid;
    }

    public Payload.Observation onLeave(String connectHexId, String name, long at) {
        if (IdentityQualityTracker.isInvalidId(connectHexId)) {
            return null;
        }
        String key = norm(connectHexId);
        Session s = active.remove(key);
        if (s == null) {
            unmatchedLeaveCount.incrementAndGet();
            return null;   // 调用方自行产出「无会话离服」记录
        }
        lastClosed.put(key, s.sessionId);
        leaveCount.incrementAndGet();

        Payload.Observation o = new Payload.Observation();
        o.connectHexId = s.connectHexId;
        o.name = s.name != null ? s.name : name;
        o.ip = s.ip;
        o.ipLong24 = s.ipLong24;
        o.ipCountry = s.ipCountry;
        o.position = s.position;
        o.team = s.team;
        o.at = at;
        o.eventType = "leave";
        o.sessionId = s.sessionId;
        o.previousSessionId = s.previousSessionId;
        o.durationMs = Math.max(0, at - s.joinedAt);
        o.identitySource = "client-declared";
        o.identityQuality = "strong";   // 同批弱入服的离服声明在首次序列化时沿用 weak
        o.ipStability = "unknown";      // 离服不产生新的 IP 变化判断
        o.seenCount = 1;
        o.lastSeenAt = at;
        return o;
    }

    public boolean isActive(String connectHexId) {
        return connectHexId != null && active.containsKey(norm(connectHexId));
    }

    public int activeCount() {
        return active.size();
    }

    public long joinCount() {
        return joinCount.get();
    }

    public long leaveCount() {
        return leaveCount.get();
    }

    public long unmatchedLeaveCount() {
        return unmatchedLeaveCount.get();
    }

    public void evictClosed(int limit) {
        if (lastClosed.size() <= limit) {
            return;
        }
        int before = lastClosed.size();
        lastClosed.clear();
        log.warn("已结束会话记录超过上限（" + before + " > " + limit + "），已清空。"
            + "重连串联信息将暂时缺失，不影响进/离服原始记录。");
    }

    public void clear() {
        active.clear();
        lastClosed.clear();
    }

    private static String norm(String id) {
        return id.trim().toUpperCase(Locale.ROOT);
    }
}
