// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class PluginConfig {
    public String runtimeMode = "auto";
    public String endpoint = "https://eirs.cnkd.fun/api/v1/ingest/v1/batch";
    public String serverId = "", token = "", serverName = "", banEndpoint = "";
    public String logLevel = "normal";
    public boolean uploadEnabled = true, autoRegister = true, banSyncEnabled = true, banApplyToEngine = true;
    public boolean rawObservationMode = true, recordSessions = true;
    public int sessionTrackLimit = 4096, batchSize = 100, lingerMs = 2000, queueCapacity = 4096;
    public int bufferMaxMb = 32, banSyncIntervalSeconds = 60;
    public int deliveryIntervalSeconds = 0;
    public int banMaxEntries = 10000, banMaxSegmentEntries = 200;
    public int exactOfflineSeconds = 21600, segmentOfflineSeconds = 1800;
    public int outageNoticeSeconds = 60;

    public static PluginConfig load(Path dir, boolean external) throws IOException {
        Path path = dir.resolve("config.json");
        PluginConfig c;
        if (Files.exists(path)) {
            c = new Gson().fromJson(Files.readString(path), PluginConfig.class);
            if (c == null) throw new IOException("Empty EIRS config");
        } else {
            c = new PluginConfig();
            if (!external) {
                Files.createDirectories(dir);
                Files.writeString(path, new GsonBuilder().setPrettyPrinting().create().toJson(c), StandardOpenOption.CREATE_NEW);
            }
        }
        c.runtimeMode = Objects.requireNonNull(c.runtimeMode).trim().toLowerCase(Locale.ROOT);
        if (!Set.of("off", "external", "observe", "builtin", "auto").contains(c.runtimeMode))
            throw new IOException("Unknown EIRS runtimeMode");
        if ("auto".equals(c.runtimeMode)) c.runtimeMode = external ? "external" : "builtin";
        if ("observe".equals(c.runtimeMode)) c.banApplyToEngine = false;
        c.endpoint = c.endpoint.trim();
        if (c.endpoint.isEmpty()) c.endpoint = new PluginConfig().endpoint;
        c.serverName = c.serverName == null ? "" : c.serverName.strip();
        if (c.serverName.length() > 140) throw new IOException("EIRS serverName is too long");
        c.token = c.token.trim();
        c.serverId = c.serverId.trim();
        c.banEndpoint = c.banEndpoint.trim();
        c.batchSize = clamp(c.batchSize, 1, 100);
        c.lingerMs = clamp(c.lingerMs, 0, 30000);
        c.bufferMaxMb = clamp(c.bufferMaxMb, 1, 4096);
        c.queueCapacity = clamp(c.queueCapacity, 64, 1 << 20);
        c.sessionTrackLimit = clamp(c.sessionTrackLimit, 64, 1 << 20);
        // v1 shipped 300 seconds, longer than the v2 online lease. Keep the legacy file untouched.
        int requested = c.deliveryIntervalSeconds > 0 ? c.deliveryIntervalSeconds
            : c.banSyncIntervalSeconds == 300 ? 60 : c.banSyncIntervalSeconds;
        c.banSyncIntervalSeconds = clamp(requested, 30, 120);
        c.banMaxEntries = clamp(c.banMaxEntries, 1, 1000000);
        c.banMaxSegmentEntries = clamp(c.banMaxSegmentEntries, 0, c.banMaxEntries);
        c.exactOfflineSeconds = clamp(c.exactOfflineSeconds, 60, 86400);
        c.segmentOfflineSeconds = clamp(c.segmentOfflineSeconds, 60, c.exactOfflineSeconds);
        c.outageNoticeSeconds = clamp(c.outageNoticeSeconds, 10, 3600);
        return c;
    }
    private static int clamp(int n, int low, int high) { return Math.max(low, Math.min(high, n)); }
}
