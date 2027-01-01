// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs.tofu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

public final class TofuIdentity {

    private static final String KEY_FILE = "tofu-identity.json";

    private final PrivateKey privateKey;
    private final PublicKey publicKey;
    private final String serverId;
    private final boolean created;

    private TofuIdentity(PrivateKey priv, PublicKey pub, String serverId, boolean created) {
        this.privateKey = priv;
        this.publicKey = pub;
        this.serverId = serverId;
        this.created = created;
    }

    public static TofuIdentity loadOrCreate(Path dataDir, String fallbackServerId) {
        Path file = dataDir.resolve(KEY_FILE);

        TofuIdentity existing = tryLoad(file);
        if (existing != null || Files.exists(file)) {
            return existing;
        }

        Path lock = dataDir.resolve(KEY_FILE + ".lock");
        boolean iOwnLock = false;
        try {
            Files.createFile(lock);
            iOwnLock = true;
        } catch (java.nio.file.FileAlreadyExistsException already) {
            for (int i = 0; i < 20; i++) {          // 最多等 2 秒
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                TofuIdentity other = tryLoad(file);
                if (other != null) {
                    return other;
                }
            }
            return null;
        } catch (IOException io) {
            return null;
        }

        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair kp = kpg.generateKeyPair();

            String serverId = (fallbackServerId == null || fallbackServerId.isEmpty())
                ? "srv-" + shortHash(kp.getPublic().getEncoded())
                : fallbackServerId;

            TofuIdentity mine = new TofuIdentity(
                kp.getPrivate(), kp.getPublic(), serverId, true);

            boolean iWon = mine.persistCreateNew(file);

            if (iWon) {
                return mine;                       // 我是赢家
            }

            return tryLoad(file);
        } catch (Exception e) {
            return null;
        } finally {
            if (iOwnLock) {
                try {
                    Files.deleteIfExists(lock);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static TofuIdentity tryLoad(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);

            String privB64 = extract(json, "privateKeyPkcs8");
            String pubB64 = extract(json, "publicKeySpki");
            String serverId = extract(json, "serverId");
            if (privB64 == null || pubB64 == null) {
                return null;
            }

            KeyFactory kf = KeyFactory.getInstance("Ed25519");
            PrivateKey priv = kf.generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privB64)));
            PublicKey pub = kf.generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)));

            return new TofuIdentity(priv, pub,
                serverId == null ? "" : serverId, false);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean persistCreateNew(Path file) {
        String json = renderJson();
        try {
            Files.write(file, json.getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);
            restrictPermissions(file);
            return true;
        } catch (java.nio.file.FileAlreadyExistsException lost) {
            return false;                 // 别人先创建 → 调用方去读它
        } catch (IOException e) {
            return false;
        }
    }

    private String renderJson() {
        return "{\n"
            + "  \"_comment\": \"TOFU 身份。删除此文件会让本服务器被识别为新服务器。\",\n"
            + "  \"serverId\": \"" + serverId + "\",\n"
            + "  \"publicKeySpki\": \"" + Base64.getEncoder().encodeToString(publicKey.getEncoded()) + "\",\n"
            + "  \"privateKeyPkcs8\": \"" + Base64.getEncoder().encodeToString(privateKey.getEncoded()) + "\",\n"
            + "  \"algorithm\": \"Ed25519\"\n"
            + "}\n";
    }


    private static void restrictPermissions(Path file) {
        try {
            java.io.File f = file.toFile();
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    public String sign(long timestamp, String body) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(privateKey);
            s.update((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (Exception e) {
            return null;
        }
    }

    public String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(publicKey.getEncoded());
    }

    public String serverId() {
        return serverId;
    }

    public boolean isNewlyCreated() {
        return created;
    }

    public String fingerprint() {
        return shortHash(publicKey.getEncoded());
    }

    private static String extract(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return null;
        }
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) {
            return null;
        }
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) {
            return null;
        }
        int q2 = json.indexOf('"', q1 + 1);
        if (q2 < 0) {
            return null;
        }
        return json.substring(q1 + 1, q2);
    }

    private static String shortHash(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
