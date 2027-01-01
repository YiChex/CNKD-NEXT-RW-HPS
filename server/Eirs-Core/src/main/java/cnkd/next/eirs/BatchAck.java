// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import com.google.gson.*;
import java.util.*;

import static cnkd.next.eirs.Wire.*;

/** Validate counts and individual skipped indices before releasing any pending data. */
final class BatchAck {
    final int accepted, skipped;
    final JsonObject review;
    private BatchAck(int accepted, int skipped, JsonObject review) {
        this.accepted = accepted;
        this.skipped = skipped;
        this.review = review;
    }

    static BatchAck verify(JsonObject batch, JsonObject reply) {
        String id = string(batch,"batchId");
        require(id.equals(string(reply, "batchId")));
        bool(reply,"duplicate");
        int total = batch.getAsJsonArray("observations").size() + batch.getAsJsonArray("matches").size();
        int received = count(reply, "received"), skipped = count(reply, "skipped");
        require(received + (long)skipped == total);
        String status = string(reply,"status");
        if (skipped == 0) {
            require("accepted".equals(status));
            require(!reply.has("skippedItems") || reply.getAsJsonArray("skippedItems").size() == 0);
            require(!reply.has("skippedRanges") || reply.getAsJsonArray("skippedRanges").size() == 0);
            return new BatchAck(received,0,null);
        }
        require((received == 0 ? "rejected" : "partial").equals(status));
        JsonObject review = batch.deepCopy();
        review.add("observations", new JsonArray());
        review.add("matches", new JsonArray());
        Set<String> seen = new HashSet<>();
        for (String field : List.of("skippedItems","skippedRanges")) {
            if (!reply.has(field)) continue;
            boolean range = field.equals("skippedRanges");
            for (JsonElement entry : reply.getAsJsonArray(field)) {
                JsonObject item = entry.getAsJsonObject();
                String stream = string(item,"stream");
                require("observations".equals(stream) || "matches".equals(stream));
                int from = count(item,range ? "start" : "index");
                int size = range ? count(item,"count") : 1;
                JsonArray originals = batch.getAsJsonArray(stream);
                require(size > 0 && size <= originals.size()-from);
                for (int index=from; index<from+size; index++) {
                    require(seen.add(stream+index));
                    review.getAsJsonArray(stream).add(originals.get(index));
                }
            }
        }
        require(seen.size()==skipped);
        return new BatchAck(received,skipped,review);
    }
}
