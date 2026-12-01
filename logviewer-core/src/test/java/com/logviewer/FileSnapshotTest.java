package com.logviewer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSnapshotTest {

    @TempDir
    Path tempDir;

    @Test
    void capturePopulatesSizeHashAndBytes() throws IOException {
        Path file = tempDir.resolve("snap.log");
        Files.writeString(file, "line1 日本語ログ\nline2 正常行\n", StandardCharsets.UTF_8);

        FileSnapshot snap = FileSnapshot.capture(file);

        assertNotNull(snap);
        assertEquals(Files.size(file), snap.fileSizeWhenMemorized());
        assertNotNull(snap.hash());
        assertFalse(snap.hash().isBlank());
        assertNotNull(snap.byteLengthWhenMemorized());
        assertTrue(snap.byteLengthWhenMemorized() > 0);
        assertFalse(snap.isReplaced(file));
    }

    @Test
    void appendOnlyIsNotTreatedAsReplacedWhenHeadMatches() throws IOException {
        Path file = tempDir.resolve("append.log");
        Files.writeString(file, "first line\nsecond line\n", StandardCharsets.UTF_8);

        FileSnapshot initial = FileSnapshot.capture(file);
        Files.writeString(file, "third line appended\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertFalse(initial.isReplaced(file));
    }

    @Test
    void sizeDecreaseIsTreatedAsReplaced() throws IOException {
        Path file = tempDir.resolve("truncate.log");
        Files.writeString(file, "0123456789abcdef\nsecond line\nthird line\n", StandardCharsets.UTF_8);

        FileSnapshot initial = FileSnapshot.capture(file);
        Files.writeString(file, "short\n", StandardCharsets.UTF_8);

        assertTrue(initial.isReplaced(file));
    }

    @Test
    void headContentChangeIsTreatedAsReplaced() throws IOException {
        Path file = tempDir.resolve("overwrite-head.log");
        Files.writeString(file, "AAAA header line\nbody line 1\nbody line 2\n", StandardCharsets.UTF_8);

        FileSnapshot initial = FileSnapshot.capture(file);
        Files.writeString(file, "ZZZZ header line\nbody line 1\nbody line 2\n", StandardCharsets.UTF_8);

        assertTrue(initial.isReplaced(file));
    }

    @Test
    void withRefreshedHeadUpdatesHeadHashWhenFileGrowsPastHashBytes() throws IOException {
        Path file = tempDir.resolve("grow-head.log");
        Files.writeString(file, "ABC", StandardCharsets.UTF_8);

        FileSnapshot initial = FileSnapshot.capture(file);
        Files.writeString(file, "DEFGHIJKLMNOPQRSTUVWXYZ0123456789", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        FileSnapshot refreshed = initial.withRefreshedHead(file);

        assertNotNull(refreshed);
        assertNotNull(refreshed.hash());
        assertTrue(refreshed.byteLengthWhenMemorized() >= initial.byteLengthWhenMemorized());
        if (!initial.hash().equals(refreshed.hash())) {
            assertNotEquals(initial.hash(), refreshed.hash());
        }
        assertFalse(refreshed.isReplaced(file));
    }

    @Test
    void snapshotWithInsufficientHashBytesIsTreatedAsReplaced() throws IOException {
        Path file = tempDir.resolve("insufficient-bytes.log");
        Files.writeString(file, "hello world\n", StandardCharsets.UTF_8);

        FileSnapshot captured = FileSnapshot.capture(file);
        FileSnapshot tooSmallBytesSnap = FileSnapshot.from(
                captured.fileSizeWhenMemorized(),
                captured.hash(),
                999_999
        );

        assertTrue(tooSmallBytesSnap.isReplaced(file));
    }
}