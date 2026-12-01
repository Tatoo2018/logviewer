package com.logviewer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.logviewer.LogSliceReader.InitOrigin;
import com.logviewer.LogSliceReader.InvalidLineLookupException;
import com.logviewer.LogSliceReader.LogSlice;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LogSliceReaderTest {

    @TempDir
    Path tempDir;

    // 4バイト文字「😀」(U+1F600) の UTF-8 バイト列: F0 9F 98 80
    private static final byte[] EMOJI_4BYTE = new byte[]{
            (byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80
    };

    static Stream<Arguments> truncatedEmojiCases() {
        return Stream.of(
                Arguments.of("1byte", new byte[]{EMOJI_4BYTE[0]}),
                Arguments.of("2bytes", new byte[]{EMOJI_4BYTE[0], EMOJI_4BYTE[1]}),
                Arguments.of("3bytes", new byte[]{EMOJI_4BYTE[0], EMOJI_4BYTE[1], EMOJI_4BYTE[2]})
        );
    }

    @Test
    void initSliceHeadAndTailOnNormalFile() throws IOException {
        Path file = tempDir.resolve("normal.log");
        String text = "line-01 alpha\nline-02 beta\nline-03 gamma\nline-04 delta\n";
        Files.writeString(file, text, StandardCharsets.UTF_8);
        long size = Files.size(file);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice head = LogSliceReader.initSlice(file, "norm", snap, InitOrigin.HEAD, 20L);
        assertEquals(0L, head.startOffset());
        assertTrue(head.endOffset() > 0L);
        assertEquals(1L, head.startLineNumber());
        assertEquals(size, head.totalBytes());
        assertFalse(head.content().isEmpty());

        LogSlice tail = LogSliceReader.initSlice(file, "norm", snap, InitOrigin.TAIL, 20L);
        assertTrue(tail.startOffset() >= 0L);
        assertEquals(size, tail.endOffset());
        assertEquals(size, tail.totalBytes());
        assertTrue(tail.content().endsWith("\n"));
    }

    @Test
    void initOriginFromStringParsesHeadAndTail() {
        assertEquals(InitOrigin.HEAD, InitOrigin.fromString("head"));
        assertEquals(InitOrigin.HEAD, InitOrigin.fromString("HEAD"));
        assertEquals(InitOrigin.TAIL, InitOrigin.fromString("tail"));
        assertEquals(InitOrigin.TAIL, InitOrigin.fromString(null));
        assertEquals(InitOrigin.TAIL, InitOrigin.fromString("other"));
    }

    @Test
    void readPrevAndReadNextSliceWalkAcrossFile() throws IOException {
        Path file = tempDir.resolve("walk.log");
        String text = "01: first\n02: second\n03: third\n04: fourth\n";
        Files.writeString(file, text, StandardCharsets.UTF_8);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice next1 = LogSliceReader.readNextSlice(file, "walk", snap, 0L, 12L);
        assertEquals(0L, next1.startOffset());
        assertEquals(12L, next1.endOffset());
        assertEquals(1L, next1.startLineNumber());
        assertEquals("01: first\n02", next1.content());

        LogSlice next2 = LogSliceReader.readNextSlice(file, "walk", snap, next1.endOffset(), 12L);
        assertEquals(12L, next2.startOffset());
        assertEquals(24L, next2.endOffset());
        assertTrue(next2.startLineNumber() >= 2L);

        LogSlice prev = LogSliceReader.readPrevSlice(file, "walk", snap, next2.endOffset(), 12L);
        assertEquals(12L, prev.startOffset());
        assertEquals(24L, prev.endOffset());
    }

    @Test
    void trailingIncompleteUtf8BytesAreHeldAndCompletedOnAppend() throws IOException {
        Path file = tempDir.resolve("trailing-broken.log");
        byte[] prefix = "line1 日本語\nline2 テスト\n".getBytes(StandardCharsets.UTF_8);
        // 「漢」(E6 BC A2) の先頭2バイトだけ末尾に付与
        byte[] brokenTail = new byte[]{(byte) 0xE6, (byte) 0xBC};

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(prefix);
        out.write(brokenTail);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        LogSlice first = LogSliceReader.readNextSlice(file, "trailing", snap, 0L, 1024L);

        assertEquals(0L, first.startOffset());
        assertEquals(prefix.length, first.endOffset());
        assertFalse(first.content().contains("\uFFFD"));
        assertTrue(first.content().endsWith("line2 テスト\n"));

        // 残りの1バイト（A2）と後続行を追記すると「漢」が完成して読み込まれる
        byte[] restAndNext = new byte[]{(byte) 0xA2};
        Files.write(file, restAndNext, StandardOpenOption.APPEND);
        Files.writeString(file, "の続き\nline3\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        FileSnapshot updatedSnap = FileSnapshot.capture(file);
        LogSlice second = LogSliceReader.readNextSlice(file, "trailing", updatedSnap, first.endOffset(), 1024L);

        assertEquals(prefix.length, second.startOffset());
        assertEquals(Files.size(file), second.endOffset());
        assertTrue(second.content().startsWith("漢の続き\nline3\n"));
        assertFalse(second.content().contains("\uFFFD"));
    }

    @ParameterizedTest(name = "4バイト絵文字が{0}で切れているときendOffsetが手前で止まる")
    @MethodSource("truncatedEmojiCases")
    void trailingFourByteEmojiTruncatedAt1st2nd3rdByteStopsBeforeIncompleteBytes(
            String label, byte[] brokenTail) throws IOException {
        Path file = tempDir.resolve("emoji-" + label + ".log");
        byte[] prefix = "log-entry テスト😀\nnext-line ".getBytes(StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(prefix);
        out.write(brokenTail);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        LogSlice slice = LogSliceReader.readNextSlice(file, "emoji-" + label, snap, 0L, 1024L);

        assertEquals(0L, slice.startOffset());
        assertEquals(prefix.length, slice.endOffset());
        assertEquals(new String(prefix, StandardCharsets.UTF_8), slice.content());
        assertFalse(slice.content().contains("\uFFFD"));
        assertTrue(slice.content().endsWith("next-line "));
    }

    @Test
    void trailingFourByteEmojiCompletedOnAppend() throws IOException {
        Path file = tempDir.resolve("emoji-append.log");
        byte[] prefix = "line1 start ".getBytes(StandardCharsets.UTF_8);
        // 4バイト絵文字「😀」(F0 9F 98 80) の先頭2バイトまでを書き込む
        byte[] firstTwoBytes = new byte[]{EMOJI_4BYTE[0], EMOJI_4BYTE[1]};

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(prefix);
        out.write(firstTwoBytes);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        LogSlice first = LogSliceReader.readNextSlice(file, "emoji-append", snap, 0L, 1024L);

        assertEquals(0L, first.startOffset());
        assertEquals(prefix.length, first.endOffset());
        assertEquals("line1 start ", first.content());
        assertFalse(first.content().contains("\uFFFD"));

        // 残りの2バイト（98 80）と後続文字列を追記して再取得
        byte[] remainingTwoBytes = new byte[]{EMOJI_4BYTE[2], EMOJI_4BYTE[3]};
        Files.write(file, remainingTwoBytes, StandardOpenOption.APPEND);
        Files.writeString(file, " 復元完了\nline2\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        FileSnapshot updatedSnap = FileSnapshot.capture(file);
        LogSlice second = LogSliceReader.readNextSlice(file, "emoji-append", updatedSnap, first.endOffset(), 1024L);

        assertEquals(prefix.length, second.startOffset());
        assertEquals(Files.size(file), second.endOffset());
        assertEquals("😀 復元完了\nline2\n", second.content());
        assertFalse(second.content().contains("\uFFFD"));
    }

    @Test
    void readPrevSkipsLeadingOrphanedContinuationBytes() throws IOException {
        Path file = tempDir.resolve("leading-continuation.log");
        byte[] line1 = "line1\n".getBytes(StandardCharsets.UTF_8);
        // 「あ」(E3 81 82) の後ろ2バイト（81 82）のあとに "after\n" が続くケース
        byte[] payload = new byte[]{(byte) 0x81, (byte) 0x82, 'a', 'f', 't', 'e', 'r', '\n'};

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(line1);
        out.write(payload);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        long endOffset = Files.size(file);
        // payload 先頭（オフセット6）から endOffset までを readPrevSlice で取得
        LogSlice prev = LogSliceReader.readPrevSlice(file, "lead-cont", snap, endOffset, endOffset - 6L);

        assertEquals("after\n", prev.content());
        assertFalse(prev.content().contains("\uFFFD"));
        assertEquals(8L, prev.startOffset());
    }

    @Test
    void corruptedHeadBytesDoNotPreventReadingFollowingNormalLines() throws IOException {
        Path file = tempDir.resolve("corrupt-head.log");
        byte[] badHead = new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0x80};
        byte[] normalBody = "\n[INFO] 正常なログ行\n[ERROR] 次のログ行\n".getBytes(StandardCharsets.UTF_8);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(badHead);
        out.write(normalBody);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        LogSlice headSlice = LogSliceReader.initSlice(file, "corrupt-head", snap, InitOrigin.HEAD, 4096L);

        assertEquals(0L, headSlice.startOffset());
        assertTrue(headSlice.content().contains("[INFO] 正常なログ行\n"));
        assertTrue(headSlice.content().contains("[ERROR] 次のログ行\n"));
    }

    @Test
    void seekSliceAlignsStartToLineBoundaryWithinChunkLimit() throws IOException {
        Path file = tempDir.resolve("align.log");
        String text = "AAAA\nBBBBBBBBBB\nCCCCCCCCCC\nDDDD\n";
        Files.writeString(file, text, StandardCharsets.UTF_8);
        FileSnapshot snap = FileSnapshot.capture(file);

        // "AAAA\n" は5バイト。オフセット7（"BBBBBBBBBB" の途中）を指定しても行頭（5）に揃う
        LogSlice slice = LogSliceReader.seekSlice(file, "align", snap, 7L, 8L);
        assertEquals(5L, slice.startOffset());
        assertEquals(2L, slice.startLineNumber());
        assertEquals(13L, slice.endOffset());
        assertEquals("BBBBBBBB", slice.content());
    }

    @Test
    void seekLineSliceFindsTargetLineAndThrowsOnInvalidLine() throws IOException {
        Path file = tempDir.resolve("seekline.log");
        String text = "line1\nline2\nline3\n";
        Files.writeString(file, text, StandardCharsets.UTF_8);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice line2 = LogSliceReader.seekLineSlice(file, "seekline", snap, 2L, 64L);
        assertEquals(2L, line2.startLineNumber());
        assertTrue(line2.content().startsWith("line2\n"));

        assertThrows(InvalidLineLookupException.class,
                () -> LogSliceReader.seekLineSlice(file, "seekline", snap, 0L, 64L));
    }

    @Test
    void outOfRangeOffsetIsClampedSafely() throws IOException {
        Path file = tempDir.resolve("range.log");
        Files.writeString(file, "hello\n", StandardCharsets.UTF_8);
        long size = Files.size(file);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice afterEnd = LogSliceReader.readNextSlice(file, "range", snap, size + 100L, 10L);
        assertEquals(size, afterEnd.startOffset());
        assertEquals(size, afterEnd.endOffset());
        assertEquals("", afterEnd.content());

        LogSlice beforeZero = LogSliceReader.readPrevSlice(file, "range", snap, -10L, 10L);
        assertEquals(0L, beforeZero.startOffset());
        assertEquals(0L, beforeZero.endOffset());
        assertEquals("", beforeZero.content());
    }

    @Test
    void emptyFileReturnsEmptySlice() throws IOException {
        Path file = tempDir.resolve("empty.log");
        Files.write(file, new byte[0]);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice slice = LogSliceReader.initSlice(file, "empty", snap, InitOrigin.HEAD, 1024L);
        assertEquals("", slice.content());
        assertEquals(0L, slice.startOffset());
        assertEquals(0L, slice.endOffset());
        assertEquals(1L, slice.startLineNumber());
        assertEquals(0L, slice.totalBytes());
    }

    @Test
    void seekInsideVeryLongSingleLineDoesNotBreak() throws IOException {
        Path file = tempDir.resolve("very-long-line.log");

        // 約3MB（SCAN_BUFFER_BYTES=1MB を超える長さ）の1行を作成
        String repeatedChunk = "[INFO] 長いログ行のテストデータ_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ_日本語_";
        StringBuilder longLineBuilder = new StringBuilder(3_200_000);
        while (longLineBuilder.length() < 2_500_000) {
            longLineBuilder.append(repeatedChunk);
        }
        longLineBuilder.append("END_OF_LONG_LINE\n");
        String afterLine = "[WARN] 2行目の短いログ\n[ERROR] 3行目の短いログ\n";

        Files.writeString(file, longLineBuilder + afterLine, StandardCharsets.UTF_8);
        long fileSize = Files.size(file);
        FileSnapshot snap = FileSnapshot.capture(file);

        // 1行目の途中（約1.5MB付近）から 64KB 単位でシーク
        long midOffset = fileSize / 2L;
        long chunkBytes = 64L * 1024L;
        LogSlice slice = LogSliceReader.seekSlice(file, "longline", snap, midOffset, chunkBytes);

        assertNotNull(slice);
        assertEquals(fileSize, slice.totalBytes());
        assertEquals(1L, slice.startLineNumber());
        assertEquals(0L, slice.startOffset(), "1行目が非常に長い場合でも行頭(0)まで遡って破綻しないこと");
        assertTrue(slice.endOffset() > 0L);
        assertTrue(slice.endOffset() <= chunkBytes);
        assertFalse(slice.content().isEmpty());
        assertFalse(slice.content().contains("\uFFFD"));
    }

    @Test
    void trailingIncompleteUtf8BytesAtEndAreNotConsumed() throws IOException {
        Path file = tempDir.resolve("trailing-incomplete.log");
        byte[] prefix = "line1\nline2\n".getBytes(StandardCharsets.UTF_8); // 12 bytes
        // 3バイト文字「漢」(E6 BC A2) の先頭2バイトだけ末尾に付与（残り1バイトが来れば完成する）
        byte[] incompleteTail = new byte[]{(byte) 0xE6, (byte) 0xBC};

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(prefix);
        out.write(incompleteTail);
        Files.write(file, out.toByteArray());

        FileSnapshot snap = FileSnapshot.capture(file);
        LogSlice slice = LogSliceReader.readNextSlice(file, "trailing-incomplete", snap, 0L, 1024L);

        assertEquals(0L, slice.startOffset());
        assertEquals(prefix.length, slice.endOffset());
        assertEquals("line1\nline2\n", slice.content());
        assertFalse(slice.content().contains("\uFFFD"));
    }

    @Test
    void seekLineAfterVeryLongLineResolvesLineNumberAndSlice() throws IOException {
        Path file = tempDir.resolve("long-line-then-lines.log");

        String longLine = "X".repeat(2_200_000) + " 日本語末尾\n";
        String secondLine = "SECOND_LINE_MARKER\n";
        String thirdLine = "THIRD_LINE_MARKER\n";

        Files.writeString(file, longLine + secondLine + thirdLine, StandardCharsets.UTF_8);
        FileSnapshot snap = FileSnapshot.capture(file);

        LogSlice slice = LogSliceReader.seekLineSlice(file, "longline2", snap, 2L, 4096L);

        assertEquals(2L, slice.startLineNumber());
        assertTrue(slice.content().startsWith("SECOND_LINE_MARKER\n"));
    }
}