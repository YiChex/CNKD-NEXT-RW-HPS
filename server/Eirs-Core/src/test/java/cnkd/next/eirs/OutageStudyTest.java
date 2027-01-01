// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OutageStudyTest {
    @TempDir Path home;

    @Test void publishingAnEnumeratedFileCannotAbortSampling() throws IOException {
        Path pending = Files.createDirectory(home.resolve("pending"));
        Path stage = Files.write(pending.resolve("test.part"), new byte[37]);
        BasicFileAttributes attrs = Files.readAttributes(stage, BasicFileAttributes.class);
        Path published = pending.resolve("test.batch");
        Files.move(stage, published);
        assertThrows(NoSuchFileException.class, () -> Files.size(stage));

        OutageStudy.DiskSample sample = new OutageStudy.DiskSample(home);
        assertEquals(FileVisitResult.CONTINUE, sample.visitFile(stage, attrs));
        assertEquals(37, sample.bytes());
        assertEquals(FileVisitResult.CONTINUE, sample.visitFileFailed(stage, new NoSuchFileException(stage.toString())));
        Files.write(home.resolve("snapshot"), new byte[6]);
        assertEquals(43, OutageStudy.sampleDisk(home));
    }

    @Test void missingRootAndIoErrorsRemainFailures() {
        OutageStudy.DiskSample sample = new OutageStudy.DiskSample(home);
        Path missing = home.resolve("missing");
        assertThrows(NoSuchFileException.class, () -> OutageStudy.sampleDisk(missing));
        IOException failure = new AccessDeniedException(missing.toString());
        assertSame(failure, assertThrows(IOException.class, () -> sample.visitFileFailed(missing, failure)));
    }
}
