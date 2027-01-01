// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;

final class Filesafe {
    private Filesafe() {}
    static void replace(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path stage = Files.createTempFile(file.getParent(), "eirs-", ".part");
        try {
            try (FileChannel out = FileChannel.open(stage, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            Files.move(stage, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(stage); }
    }
    static String instance(Path root) throws IOException {
        Files.createDirectories(root);
        Path file = root.resolve("instance.id");
        if (!Files.exists(file)) Files.writeString(file, UUID.randomUUID().toString(), StandardOpenOption.CREATE_NEW);
        return UUID.fromString(Files.readString(file).trim()).toString();
    }
}
