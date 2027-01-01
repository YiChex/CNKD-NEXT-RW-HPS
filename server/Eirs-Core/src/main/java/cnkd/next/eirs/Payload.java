// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class Payload {

    public static final class Observation {
        public String connectHexId;
        public String name;
        public String ip;
        public String ipLong24;
        public String ipCountry;
        public String ipCountryAll;
        public int position;
        public int team;
        public boolean ai;
        public boolean admin;
        public String connection;

        public String clientVersion;

        public String clientVersionSource = "engine-server-build";

        public long at;

        public String identityQuality = "weak";

        public String identitySource = "client-declared";

        public String ipStability = "unknown";

        public int seenCount = 1;

        public long lastSeenAt;

        public String eventType = "join";
        public String eventId;
        public boolean reconnected;

        public String sessionId;

        public String previousSessionId;

        public long durationMs;

        public long silenceMs;

        public String connectionAgreement;

        public boolean banned;

        public Observation() {
        }
    }

    public static final class MatchPlayer {
        public String connectHexId;   // 开局席位的连接标识。结算同名时仅放弃统计归属。
        public String name;
        public boolean ai;
        public boolean mapped;        // 是否成功映射到 connectHexId
        public boolean ambiguous;
        public boolean combatPresent; // distinguishes an observed zero from missing statistics
        public int team;
        public boolean survive;
        public boolean winner;
        public int unitsKilled;
        public int unitsLost;
        public int buildingsKilled;
        public int buildingsLost;
        public int experimentalsKilled;
        public int experimentalsLost;

        public MatchPlayer() {
        }
    }

    public static final class Match {
        public String matchId;
        public String mapName;
        public String replayName;
        public long startedAt;
        public long endedAt;
        public int durationSeconds;
        public boolean hasVerdict;     // gameOverData 是否为 null
        public String verdictSource;   // event / fallback
        public List<String> winners = new ArrayList<>();
        public List<MatchPlayer> players = new ArrayList<>();

        public Match() {
        }
    }

    public String serverId;
    public String serverName;

    public int gamePort;

    public String pluginId;
    public String pluginVersion;
    public String batchId;
    public long sentAt;
    public final List<Observation> observations = new ArrayList<>();
    public final List<Match> matches = new ArrayList<>();

    /**
     * A repeated join or a leave in the same request adds no prior history
     * for a weak join. Work on a wire copy so a split can reconsider
     * each part independently. Replays always use the bytes saved previously.
     */
    String encodeNewBatch(Gson gson) {
        if (observations.size() < 2) return gson.toJson(this);
        Map<String, String> weakJoins = new HashMap<>();
        JsonObject body = null;
        for (int i = 0; i < observations.size(); i++) {
            Observation event = observations.get(i);
            if (event == null || event.sessionId == null || event.sessionId.isBlank()
                    || IdentityQualityTracker.isInvalidId(event.connectHexId)) continue;
            if ("join".equals(event.eventType) && "weak".equals(event.identityQuality)) {
                weakJoins.putIfAbsent(event.sessionId, event.connectHexId.trim());
            } else if (("join".equals(event.eventType) || "leave".equals(event.eventType))
                    && "strong".equals(event.identityQuality)
                    && event.connectHexId.trim().equalsIgnoreCase(weakJoins.get(event.sessionId))) {
                if (body == null) body = gson.toJsonTree(this).getAsJsonObject();
                body.getAsJsonArray("observations").get(i).getAsJsonObject().addProperty("identityQuality", "weak");
            }
        }
        return body == null ? gson.toJson(this) : gson.toJson(body);
    }

    public int totalRecords() {
        int n = observations.size();
        for (Match m : matches) {
            n += 1 + m.players.size();
        }
        return n;
    }

    public boolean isEmpty() {
        return observations.isEmpty() && matches.isEmpty();
    }
}
