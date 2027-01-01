// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import cnkd.next.eirs.tofu.AuthStrategy;
import com.google.gson.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

import static cnkd.next.eirs.Wire.*;

/** Only called by background workers. A 2xx status by itself is not a business acknowledgement. */
final class EirsClient {
    static final class Failure extends IOException {
        final int http, retrySeconds;
        Failure(int http, int retrySeconds) {
            super("HTTP " + http);
            this.http = http;
            this.retrySeconds = retrySeconds;
        }
    }
    private final AuthStrategy auth;
    private final String ingest, snapshot, receipt;
    private final HttpClient client;
    final String key, pluginId;

    EirsClient(PluginConfig config, AuthStrategy auth) {
        require(auth.isUsable());
        this.auth = auth;
        this.ingest = config.endpoint;
        this.pluginId = auth.mode() == AuthStrategy.Mode.TOFU ? auth.tofuServerIdHeader() : config.serverId;
        require(pluginId.matches("[a-zA-Z0-9_-]{1,64}"));
        key = auth.mode() == AuthStrategy.Mode.TOFU
            ? pluginId.substring(0, Math.min(40, pluginId.length())) + "-" + fingerprint(auth.publicKeyHeader().replaceAll("=+$", "")).substring(0,12)
            : pluginId;
        String endpoint = config.banEndpoint.isEmpty() ? ingest : config.banEndpoint;
        int path = endpoint.indexOf(config.banEndpoint.isEmpty() ? "/ingest/v1/batch" : "/ban/v");
        if (path < 0 && endpoint.contains("/api/v1")) path = endpoint.indexOf("/api/v1") + "/api/v1".length();
        if (config.banSyncEnabled && path <= 0) throw new IllegalArgumentException("EIRS endpoint");
        String base = path > 0 ? endpoint.substring(0,path) : "";
        String root = base + "/ban/v2/servers/" + key;
        snapshot = root + "/snapshot";
        receipt = root + "/receipts";
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static String fingerprint(String input) {
        return fingerprint(input.getBytes(StandardCharsets.UTF_8));
    }
    static String fingerprint(byte[] input) {
        try {
            StringBuilder text = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(input))
                text.append(String.format(Locale.ROOT,"%02x", b & 255));
            return text.toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
    String directory() { return fingerprint(key + "\n" + ingest + "\n" + snapshot).substring(0,24); }
    JsonObject snapshot(String instance, String boot, String known) throws IOException, InterruptedException {
        return request(snapshot + "?instanceId=" + instance + "&bootId=" + boot
            + (known.isEmpty() ? "" : "&revision=" + known), null);
    }
    void acknowledge(String body) throws IOException, InterruptedException {
        verifyReceipt(key, parse(body), request(receipt, body));
    }
    static void verifyReceipt(String key, JsonObject sent, JsonObject reply) {
        require(bool(reply, "accepted") && key.equals(string(reply, "serverKey")));
        bool(reply, "duplicate");
        for (String field : new String[]{"instanceId", "bootId", "revision", "sequence"})
            require(string(sent, field).equals(string(reply, field)));
    }
    JsonObject upload(String body) throws IOException, InterruptedException {
        JsonObject reply = request(ingest, body);
        require(key.equals(string(reply, "serverKey")));
        return reply;
    }

    private JsonObject request(String endpoint, String raw) throws IOException, InterruptedException {
        long timestamp = System.currentTimeMillis();
        String signature = auth.signature(timestamp, raw == null ? "" : raw);
        require(!signature.isEmpty());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(8))
            .header("Accept","application/json")
            .header("Authorization", auth.authorizationHeader())
            .header("X-CNKD-Server-Id", pluginId)
            .header("X-CNKD-Timestamp", Long.toString(timestamp))
            .header("X-CNKD-Signature", signature);
        if (auth.publicKeyHeader() != null) builder.header("X-CNKD-Public-Key", auth.publicKeyHeader());
        if (raw != null) builder.header("Content-Type","application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(raw));
        CompletableFuture<HttpResponse<byte[]>> call = client.sendAsync(builder.build(), info -> new LimitedBody());
        try {
            HttpResponse<byte[]> response = call.get(10, TimeUnit.SECONDS);
            if (response.statusCode() != 200) throw new Failure(response.statusCode(),
                retryAfter(response.headers().firstValue("Retry-After").orElse("")));
            JsonObject envelope = parse(new String(response.body(), StandardCharsets.UTF_8));
            require(bool(envelope, "ok") && envelope.has("data") && envelope.get("data").isJsonObject());
            return envelope.getAsJsonObject("data");
        } catch (TimeoutException | ExecutionException e) {
            throw new IOException("EIRS transport", e);
        } finally { if (!call.isDone()) call.cancel(true); }
    }
    static int retryAfter(String text) {
        try { return Math.max(0,Integer.parseInt(text)); }
        catch (NumberFormatException ignored) {
            try {
                long until = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return (int)Math.min(Integer.MAX_VALUE, Math.max(0, (until-System.currentTimeMillis()+999)/1000));
            } catch (RuntimeException invalid) { return 0; }
        }
    }

    /** Enforce a bound even for chunked replies without Content-Length. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> inner = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = MAX_RESPONSE;
        public CompletionStage<byte[]> getBody() { return inner.getBody(); }
        public void onSubscribe(Flow.Subscription s) { subscription = s; inner.onSubscribe(s); }
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    inner.onError(new IOException("EIRS response too large"));
                    return;
                }
            }
            inner.onNext(buffers);
        }
        public void onError(Throwable error) { inner.onError(error); }
        public void onComplete() { inner.onComplete(); }
    }
}
