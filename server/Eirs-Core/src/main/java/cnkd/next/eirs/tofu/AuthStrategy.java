// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs.tofu;

import cnkd.next.eirs.PluginConfig;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

public final class AuthStrategy {

    public enum Mode {
        HMAC,
        TOFU
    }

    private final Mode mode;
    private final String token;
    private final TofuIdentity identity;

    private AuthStrategy(Mode mode, String token, TofuIdentity identity) {
        this.mode = mode;
        this.token = token;
        this.identity = identity;
    }

    public static AuthStrategy decide(PluginConfig config, TofuIdentity identity) {
        boolean hasToken = config != null
            && config.token != null
            && !config.token.trim().isEmpty();

        if (hasToken) {
            return new AuthStrategy(Mode.HMAC, config.token.trim(), identity);
        }
        return new AuthStrategy(Mode.TOFU, null, identity);
    }

    public Mode mode() {
        return mode;
    }

    public boolean isUsable() {
        if (mode == Mode.HMAC) {
            return token != null && !token.isEmpty();
        }
        return identity != null;
    }

    public String unavailableReason() {
        if (isUsable()) {
            return "";
        }
        if (mode == Mode.HMAC) {
            return "token 为空";
        }
        return "Ed25519 身份不可用（密钥生成失败或 JDK 不支持）";
    }

    public String authorizationHeader() {
        if (mode == Mode.HMAC) {
            return "Bearer " + token;
        }
        return "CNKD-Ed25519 " + (identity == null ? "" : identity.serverId());
    }

    public String signature(long timestamp, String body) {
        if (mode == Mode.HMAC) {
            return hmacHex(timestamp, body);
        }
        if (identity == null) {
            return "";
        }
        String s = identity.sign(timestamp, body);
        return s == null ? "" : s;
    }

    public String publicKeyHeader() {
        if (mode == Mode.TOFU && identity != null) {
            return identity.publicKeyBase64();
        }
        return null;
    }

    public String tofuServerIdHeader() {
        if (mode == Mode.TOFU && identity != null) {
            return identity.serverId();
        }
        return null;
    }

    private String hmacHex(long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
