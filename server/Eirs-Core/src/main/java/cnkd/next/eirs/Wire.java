// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import com.google.gson.stream.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** Typed reads for fields that must never accept Gson's implicit string/number conversions. */
final class Wire {
    static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    static final int MAX_RESPONSE = 4 * 1024 * 1024;
    private Wire() {}
    static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("EIRS response invalid");
    }
    static JsonObject parse(String json) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setLenient(false);
            JsonObject result = GSON.getAdapter(JsonObject.class).read(reader);
            require(result != null && reader.peek() == JsonToken.END_DOCUMENT);
            return result;
        }
    }
    static byte[] bytes(JsonObject object) { return GSON.toJson(object).getBytes(StandardCharsets.UTF_8); }
    private static JsonPrimitive field(JsonObject o, String key) {
        require(o.has(key) && o.get(key).isJsonPrimitive());
        return o.getAsJsonPrimitive(key);
    }
    static String string(JsonObject o, String key) {
        JsonPrimitive v = field(o, key);
        require(v.isString());
        return v.getAsString();
    }
    static long id(JsonObject o, String key) {
        String s = string(o, key);
        long value = Long.parseLong(s);
        require(value > 0 && Long.toString(value).equals(s));
        return value;
    }
    static int count(JsonObject o, String key) {
        JsonPrimitive v = field(o, key);
        require(v.isNumber());
        int n = Integer.parseInt(v.getAsString());
        require(n >= 0);
        return n;
    }
    static boolean bool(JsonObject o, String key) {
        JsonPrimitive v = field(o, key);
        require(v.isBoolean());
        return v.getAsBoolean();
    }
    static long instant(JsonObject o, String key) { return Instant.parse(string(o, key)).toEpochMilli(); }
}
