// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class IdentityQualityTracker {

    public static final long DEDUP_WINDOW_MS = 5 * 60 * 1000L;

    public static final long HISTORY_TTL_MS = 24 * 60 * 60 * 1000L;

    private static final class State {
        String lastIp;
        String lastIpLong24;
        volatile long lastSeenAt;
        long lastEmittedAt;
        int observations;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong foldedCount =
        new java.util.concurrent.atomic.AtomicLong();

    public Payload.Observation process(Payload.Observation obs) {
        if (obs == null) {
            return null;
        }
        obs.identitySource = "client-declared";
        obs.seenCount = 1;
        obs.lastSeenAt = obs.at;

        if (isInvalidId(obs.connectHexId)) {
            obs.identityQuality = "invalid";
            obs.ipStability = "unknown";
            return obs;   // 不进状态表，避免污染
        }

        String key = obs.connectHexId.trim().toUpperCase(Locale.ROOT);
        long now = obs.at;

        State st = states.get(key);
        if (st == null) {
            st = new State();
            st.lastSeenAt = now;
            st.lastEmittedAt = now;
            st.observations = 1;
            st.lastIp = obs.ip;
            st.lastIpLong24 = obs.ipLong24;
            states.put(key, st);

            obs.identityQuality = "weak";
            obs.ipStability = "unknown";
            return obs;
        }

        st.lastSeenAt = now;
        boolean sameIp = obs.ip != null && !obs.ip.isBlank() && equalsIgnoreCase(st.lastIp, obs.ip);
        boolean withinWindow = (now - st.lastEmittedAt) <= DEDUP_WINDOW_MS;
        if (sameIp && withinWindow) {
            // A repeated callback can describe one session. Repetition alone adds no evidence.
            obs.identityQuality = st.observations > 1 ? "strong" : "weak";
            obs.ipStability = "stable";
            foldedCount.incrementAndGet();
            return null;
        }

        obs.ipStability = classifyIpChange(st, obs);
        st.observations += 1;
        st.lastIp = obs.ip;
        st.lastIpLong24 = obs.ipLong24;
        st.lastEmittedAt = now;
        obs.identityQuality = "strong";
        return obs;
    }

    private static String classifyIpChange(State st, Payload.Observation obs) {
        if (obs.ip == null || obs.ip.isEmpty()) {
            return "unknown";
        }
        if (st.lastIp == null || st.lastIp.isEmpty()) {
            return "unknown";
        }
        if (equalsIgnoreCase(st.lastIp, obs.ip)) {
            return "stable";
        }
        if (st.lastIpLong24 != null && obs.ipLong24 != null
            && !equalsIgnoreCase(st.lastIpLong24, obs.ipLong24)) {
            return "changed-segment";
        }
        return "changed";
    }

    public void evictExpired(long now) {
        long cutoff = now - HISTORY_TTL_MS;
        states.entrySet().removeIf(e -> e.getValue().lastSeenAt < cutoff);
    }

    public int trackedCount() {
        return states.size();
    }

    public long foldedCount() {
        return foldedCount.get();
    }

    public void clear() {
        states.clear();
    }

    public static boolean isInvalidId(String id) {
        if (id == null) {
            return true;
        }
        String v = id.trim();
        return v.isEmpty() || v.equalsIgnoreCase("N/A");
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.equalsIgnoreCase(b);
    }
}
