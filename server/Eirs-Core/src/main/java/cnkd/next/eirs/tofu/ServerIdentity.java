// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs.tofu;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;

public final class ServerIdentity {

    private ServerIdentity() {
    }

    private static final String[] CONFIG_CANDIDATES = {
        "../../ServerConfig.json",
        "../ServerConfig.json",
        "../../../ServerConfig.json"
    };

    private static final int MAX_UPWARD_PROBE = 4;

    private static volatile String cachedConfigServerId = null;

    private static volatile String cachedSource = "";

    public static String derive(String engineServerId, Path dataDir) {
        if (isUsable(engineServerId)) {
            return "srv-" + shortHash(engineServerId.trim());
        }

        String fromConfig = configServerId(dataDir);
        if (isUsable(fromConfig)) {
            return "srv-" + shortHash(fromConfig.trim());
        }

        String host = hostname();
        if (isUsable(host)) {
            return "srv-" + shortHash(host.trim());
        }

        String ip = primaryIp();
        if (isUsable(ip)) {
            return "srv-" + shortHash(ip.trim());
        }

        return "";
    }

    public static String derive(String engineServerId) {
        return derive(engineServerId, null);
    }

    private static String configServerId(Path dataDir) {
        String cached = cachedConfigServerId;
        if (cached != null) {
            return cached;
        }
        synchronized (ServerIdentity.class) {
            if (cachedConfigServerId != null) {
                return cachedConfigServerId;
            }
            String found = readConfigServerId(dataDir);
            if (!found.isEmpty()) {
                cachedConfigServerId = found;
                return found;
            }
            cachedSource = "(未命中，回退 hostname)";
            cachedConfigServerId = "";
            return "";
        }
    }

    private static String readConfigServerId(Path dataDir) {
        if (dataDir == null) {
            return "";
        }

        for (String rel : CONFIG_CANDIDATES) {
            try {
                Path p = dataDir.resolve(rel).normalize();
                String v = tryReadServerId(p);
                if (isUsable(v)) {
                    cachedSource = p.toString();
                    return v.trim();
                }
            } catch (Throwable ignored) {
            }
        }

        try {
            Path dir = dataDir.toAbsolutePath().normalize();
            for (int i = 0; i < MAX_UPWARD_PROBE && dir != null; i++) {
                Path candidate = dir.resolve("ServerConfig.json");
                String v = tryReadServerId(candidate);
                if (isUsable(v)) {
                    cachedSource = candidate.toString();
                    return v.trim();
                }
                dir = dir.getParent();
            }
        } catch (Throwable ignored) {
        }

        return "";
    }

    private static String tryReadServerId(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return null;
            }
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return extractGameplayServerId(json);
        } catch (Throwable t) {
            return null;
        }
    }

    static String extractGameplayServerId(String json) {
        try {
            JsonElement root = JsonParser.parseString(json);
            if (root == null || !root.isJsonObject()) {
                return null;
            }
            JsonObject obj = root.getAsJsonObject();
            JsonElement gameplay = obj.get("gameplay");
            if (gameplay == null || !gameplay.isJsonObject()) {
                return null;
            }
            JsonElement id = gameplay.getAsJsonObject().get("serverID");
            if (id == null || id.isJsonNull() || !id.isJsonPrimitive()) {
                return null;
            }
            return id.getAsString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isUsable(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return false;
        }
        String lower = t.toLowerCase();
        if (lower.equals("null")
            || lower.equals("none")
            || lower.equals("unknown")
            || lower.equals("default")
            || lower.equals("0")) {
            return false;
        }
        if (lower.equals("net.rwhps.server")) {
            return false;
        }
        return true;
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String primaryIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nifs =
                java.net.NetworkInterface.getNetworkInterfaces();
            while (nifs != null && nifs.hasMoreElements()) {
                java.net.NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                    continue;
                }
                java.util.Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isAnyLocalAddress()) {
                        continue;
                    }
                    String ip = a.getHostAddress();
                    if (ip.startsWith("172.1") || ip.startsWith("172.2")
                        || ip.startsWith("172.3")) {
                        continue;
                    }
                    return ip;
                }
            }
        } catch (Throwable t) {
        }
        return null;
    }

    private static String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    public static void resetCacheForTest() {
        synchronized (ServerIdentity.class) {
            cachedConfigServerId = null;
            cachedSource = "";
        }
    }

    public static String lastConfigSource() {
        return cachedSource;
    }

    public static String deriveFromDir(String dataDirPath) {
        if (dataDirPath == null || dataDirPath.trim().isEmpty()) {
            return derive(null, (Path) null);
        }
        try {
            return derive(null, Paths.get(dataDirPath));
        } catch (Throwable t) {
            return derive(null, (Path) null);
        }
    }

    public static String deriveFromDir(File dataDir) {
        return dataDir == null ? derive(null, (Path) null) : derive(null, dataDir.toPath());
    }
}
