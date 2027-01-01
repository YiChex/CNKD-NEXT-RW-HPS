// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;

/** Only fixed event labels and counters belong here. No request/response, identities or player fields. */
final class Diagnostics {
    private final Path root;
    private final boolean enabled;
    private final Health health;
    Diagnostics(Path root, PluginConfig config, Health health) {
        this.root = root;
        this.enabled = "debug".equalsIgnoreCase(config.logLevel);
        this.health = health;
    }
    synchronized void record(String label) {
        if (!enabled) return;
        try {
            Path current = root.resolve("diagnostic.log");
            if (Files.exists(current) && Files.size(current) >= 5L * 1024 * 1024) {
                Path previous = root.resolve("diagnostic.log.1");
                if (Files.exists(previous)) Files.move(previous,root.resolve("diagnostic.log.2"),StandardCopyOption.REPLACE_EXISTING);
                Files.move(current,previous,StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(current,Instant.now()+" "+label+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        } catch (IOException failed) { health.problem("诊断日志不可写"); }
    }
}
