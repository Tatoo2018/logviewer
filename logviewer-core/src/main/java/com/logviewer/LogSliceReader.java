package com.logviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class LogSliceReader {

    public static final long ONE_MB = 1024L * 1024L;
    public static final long MIN_CHUNK_BYTES = 1L;
    public static final long MAX_CHUNK_BYTES = 2L * ONE_MB; // 1リクエストあたりの上限: 2MB
    private static final int SCAN_BUFFER_BYTES = 1024 * 1024; // 1MB

    private LogSliceReader() {}

    public enum InitOrigin {
        HEAD,
        TAIL;

        public static InitOrigin fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return TAIL;
            }
            return switch (raw.trim().toLowerCase()) {
                case "head" -> HEAD;
                case "tail" -> TAIL;
                default -> TAIL;
            };
        }
    }

    public enum DecodeBoundaryMode {
        NONE,
        LEADING_ONLY,
        TRAILING_ONLY,
        BOTH;

        public boolean checkLeading() {
            return this == LEADING_ONLY || this == BOTH;
        }

        public boolean checkTrailing() {
            return this == TRAILING_ONLY || this == BOTH;
        }
    }

    /**
     * 純粋なファイルスライス結果（先頭ハッシュ情報を含まない）。
     */
    public record LogSlice(
            String content,
            long startOffset,
            long endOffset,
            long startLineNumber,
            long totalBytes
    ) {
        public static LogSlice empty(long totalBytes) {
            return new LogSlice("", 0L, 0L, 1L, totalBytes);
        }
    }

    /**
     * レスポンス出力用にスライスとファイルスナップショットを束ねるデータ。
     */
    public record SliceResponseData(
            LogSlice slice,
            FileSnapshot snapshot
    ) {}

    private record DecodedChunk(String text, int leadingSkippedBytes, int consumedBytes) {}

    public static final class InvalidLineLookupException extends IOException {
        public InvalidLineLookupException(String message) {
            super(message);
        }
    }

    public static long resolveChunkBytesLong(long parsed) {
        return Math.max(MIN_CHUNK_BYTES, Math.min(parsed, MAX_CHUNK_BYTES));
    }

    /**
     * 先頭、または末尾から指定のchunkBytes分を最大値としてファイルを読み込みます。
     * (ファイルの先頭、または末尾に達した場合はそこまで）
     */
    public static LogSlice initSlice(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            InitOrigin origin,
            long chunkBytes
    ) throws IOException {
        long fileSize = Files.size(targetFile);
        if (fileSize == 0L) {
            return LogSlice.empty(0L);
        }

        InitOrigin effectiveOrigin = (origin != null) ? origin : InitOrigin.TAIL;
        long safeChunk = resolveChunkBytesLong(chunkBytes);
        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            if (effectiveOrigin == InitOrigin.HEAD) {
                return readLineAlignedForwardSlice(
                        channel, fileSize, cacheKey, snapshot, 0L, safeChunk, DecodeBoundaryMode.TRAILING_ONLY);
            } else {
                long rawStart = Math.max(0L, fileSize - safeChunk);
                long actualStart = (rawStart <= 0L) ? 0L : alignStartToLineBoundary(channel, rawStart);

                long startLineNumber = resolveStartLineNumberFromOffset(cacheKey, snapshot, channel, actualStart);
                return decodeSliceRange(
                        channel, fileSize, actualStart, fileSize, startLineNumber, DecodeBoundaryMode.BOTH);
            }
        }
    }

    public static LogSlice readPrevSlice(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            long rewindBeforeOffset,
            long chunkBytes
    ) throws IOException {
        long fileSize = Files.size(targetFile);
        if (fileSize == 0L) {
            return LogSlice.empty(0L);
        }

        long safeChunk = resolveChunkBytesLong(chunkBytes);
        long actualEnd = clampOffset(rewindBeforeOffset, fileSize);
        if (actualEnd <= 0L) {
            return new LogSlice("", 0L, 0L, 1L, fileSize);
        }

        long actualStart = Math.max(0L, actualEnd - safeChunk);

        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            long startLineNumber = resolveStartLineNumberFromOffset(cacheKey, snapshot, channel, actualStart);
            return decodeSliceRange(
                    channel, fileSize, actualStart, actualEnd, startLineNumber, DecodeBoundaryMode.LEADING_ONLY);
        }
    }

    public static LogSlice readNextSlice(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            long startPos,
            long chunkBytes
    ) throws IOException {
        long fileSize = Files.size(targetFile);
        if (fileSize == 0L) {
            return LogSlice.empty(0L);
        }

        long safeChunk = resolveChunkBytesLong(chunkBytes);
        long actualStart = clampOffset(startPos, fileSize);

        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            long startLineNumber = resolveStartLineNumberFromOffset(cacheKey, snapshot, channel, actualStart);
            if (actualStart >= fileSize) {
                return new LogSlice("", fileSize, fileSize, startLineNumber, fileSize);
            }

            long actualEnd = Math.min(fileSize, actualStart + safeChunk);
            return decodeSliceRange(
                    channel, fileSize, actualStart, actualEnd, startLineNumber, DecodeBoundaryMode.TRAILING_ONLY);
        }
    }

    public static LogSlice seekSlice(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            long startPos,
            long chunkBytes
    ) throws IOException {
        long fileSize = Files.size(targetFile);
        if (fileSize == 0L) {
            return LogSlice.empty(0L);
        }

        long safeChunk = resolveChunkBytesLong(chunkBytes);
        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            return readLineAlignedForwardSlice(
                    channel, fileSize, cacheKey, snapshot, startPos, safeChunk, DecodeBoundaryMode.BOTH);
        }
    }

    public static LogSlice seekLineSlice(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            long startLine,
            long chunkBytes
    ) throws IOException {
        long fileSize = Files.size(targetFile);
        if (fileSize == 0L || startLine < 1L) {
            throw new InvalidLineLookupException("Invalid startLine or empty file: " + startLine);
        }

        long safeChunk = resolveChunkBytesLong(chunkBytes);

        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            long lineStartOffset = LineCashManager.getOffsetFromLineNo(
                    cacheKey, snapshot, channel, fileSize, startLine);
            if (lineStartOffset < 0L) {
                throw new InvalidLineLookupException("Line not found or invalid: " + startLine);
            }
            return readLineAlignedForwardSlice(
                    channel, fileSize, cacheKey, snapshot, lineStartOffset, safeChunk, DecodeBoundaryMode.TRAILING_ONLY);
        }
    }

    private static LogSlice readLineAlignedForwardSlice(
            SeekableByteChannel channel,
            long fileSize,
            String cacheKey,
            FileSnapshot snapshot,
            long startPos,
            long chunkBytes,
            DecodeBoundaryMode boundaryMode
    ) throws IOException {
        long clampedStart = clampOffset(startPos, fileSize);
        long actualStart = alignStartToLineBoundary(channel, clampedStart);

        if (actualStart >= fileSize) {
            long endLine = resolveStartLineNumberFromOffset(cacheKey, snapshot, channel, fileSize);
            return new LogSlice("", fileSize, fileSize, endLine, fileSize);
        }

        long startLineNumber = resolveStartLineNumberFromOffset(cacheKey, snapshot, channel, actualStart);
 
        long actualEnd = Math.min(fileSize, actualStart + chunkBytes);;

        if (actualEnd <= actualStart) {
            actualEnd = fileSize;
        }

        return decodeSliceRange(channel, fileSize, actualStart, actualEnd, startLineNumber, boundaryMode);
    }

    private static LogSlice decodeSliceRange(
            SeekableByteChannel channel,
            long fileSize,
            long startOffset,
            long endOffset,
            long startLineNumber,
            DecodeBoundaryMode boundaryMode
    ) throws IOException {
        if (startOffset >= endOffset) {
            return new LogSlice("", startOffset, endOffset, startLineNumber, fileSize);
        }

        int len = (int) Math.min(Integer.MAX_VALUE - 8L, endOffset - startOffset);
        byte[] bytes = readExactRange(channel, startOffset, len);

        boolean atPhysicalStart = startOffset <= 0L;
        boolean atPhysicalEnd = endOffset >= fileSize;
        boolean hasTrailingIncomplete = findTrailingIncompleteStart(bytes) >= 0;
        boolean treatAsCompleteEnd = atPhysicalEnd && !hasTrailingIncomplete;

        DecodedChunk decoded = decodeCompleteUtf8(
                bytes,
                treatAsCompleteEnd,
                !atPhysicalStart,
                !atPhysicalEnd,
                boundaryMode
        );

        long actualStart = startOffset + decoded.leadingSkippedBytes;
        long finalEnd = startOffset + decoded.consumedBytes;
        return new LogSlice(decoded.text, actualStart, finalEnd, startLineNumber, fileSize);
    }

    private static long resolveStartLineNumberFromOffset(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long actualStartOffset
    ) throws IOException {
        if (actualStartOffset < 0L) {
            throw new InvalidLineLookupException("Negative start offset: " + actualStartOffset);
        }
        if (actualStartOffset == 0L) {
            return 1L;
        }
        long resolvedLineNumber = LineCashManager.getStartLineNumberFromOffset(
                cacheKey, snapshot, channel, actualStartOffset);
        if (resolvedLineNumber < 1L) {
            throw new InvalidLineLookupException("Failed to resolve line number for offset: " + actualStartOffset);
        }
        return resolvedLineNumber;
    }

    private static long clampOffset(long offset, long fileSize) {
        return Math.max(0L, Math.min(offset, fileSize));
    }

    private static long alignStartToLineBoundary(SeekableByteChannel channel, long pos) throws IOException {
        if (pos <= 0L) {
            return 0L;
        }

        ByteBuffer one = ByteBuffer.allocate(1);
        channel.position(pos - 1L);
        if (channel.read(one) == 1 && one.get(0) == (byte) '\n') {
            return pos;
        }

        long cursor = pos;
        byte[] buf = new byte[SCAN_BUFFER_BYTES];

        while (cursor > 0L) {
            int toRead = (int) Math.min(buf.length, cursor);
            long blockStart = cursor - toRead;
            channel.position(blockStart);

            ByteBuffer bb = ByteBuffer.wrap(buf, 0, toRead);
            while (bb.hasRemaining()) {
                if (channel.read(bb) <= 0) {
                    break;
                }
            }
            int totalRead = bb.position();

            for (int i = totalRead - 1; i >= 0; i--) {
                if (buf[i] == (byte) '\n') {
                    return blockStart + i + 1L;
                }
            }

            cursor = blockStart;
        }

        return 0L;
    }

    private static byte[] readExactRange(SeekableByteChannel channel, long startOffset, int length) throws IOException {
        channel.position(startOffset);
        byte[] data = new byte[length];
        ByteBuffer buf = ByteBuffer.wrap(data);
        while (buf.hasRemaining()) {
            int n = channel.read(buf);
            if (n <= 0) {
                break;
            }
        }
        if (buf.hasRemaining()) {
            int actualRead = data.length - buf.remaining();
            byte[] trimmed = new byte[actualRead];
            System.arraycopy(data, 0, trimmed, 0, actualRead);
            return trimmed;
        }
        return data;
    }

    private static DecodedChunk decodeCompleteUtf8(
            byte[] bytes,
            boolean endOfInput,
            boolean hasLeadingContext,
            boolean hasTrailingContext,
            DecodeBoundaryMode mode
    ) {
        if (bytes.length == 0) {
            return new DecodedChunk("", 0, 0);
        }

        DecodeBoundaryMode effectiveMode = (mode != null) ? mode : DecodeBoundaryMode.NONE;

        int safeStart = 0;
        if (effectiveMode.checkLeading() && hasLeadingContext) {
            safeStart = findLeadingOrphanedContinuationEnd(bytes);
        }

        int safeEnd = bytes.length;
        if (effectiveMode.checkTrailing() && hasTrailingContext && !endOfInput) {
            int incompleteIdx = findTrailingIncompleteStart(bytes);
            if (incompleteIdx >= safeStart) {
                safeEnd = incompleteIdx;
            }
        }

        if (safeStart >= safeEnd) {
            return new DecodedChunk("", safeStart, safeStart);
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        ByteBuffer in = ByteBuffer.wrap(bytes, safeStart, safeEnd - safeStart);
        CharBuffer out = CharBuffer.allocate((safeEnd - safeStart) + 8);
        StringBuilder sb = new StringBuilder();

        while (true) {
            CoderResult res = decoder.decode(in, out, endOfInput);
            out.flip();
            sb.append(out);
            out.clear();
            if (!res.isOverflow()) {
                break;
            }
        }

        if (endOfInput) {
            while (true) {
                CoderResult flushRes = decoder.flush(out);
                out.flip();
                sb.append(out);
                out.clear();
                if (!flushRes.isOverflow()) {
                    break;
                }
            }
        }

        return new DecodedChunk(sb.toString(), safeStart, in.position());
    }

    private static int findLeadingOrphanedContinuationEnd(byte[] bytes) {
        int limit = Math.min(bytes.length, 3);
        int idx = 0;
        while (idx < limit && isContinuationByte(bytes[idx] & 0xFF)) {
            idx++;
        }
        return idx;
    }

    private static int findTrailingIncompleteStart(byte[] bytes) {
        int len = bytes.length;
        int minIdx = Math.max(0, len - 3);
        for (int i = len - 1; i >= minIdx; i--) {
            int b = bytes[i] & 0xFF;
            if (isContinuationByte(b)) {
                continue;
            }
            int expected = utf8CharLength(b);
            if (expected > 1 && (len - i) < expected) {
                boolean onlyContinuationsAfter = true;
                for (int j = i + 1; j < len; j++) {
                    if (!isContinuationByte(bytes[j] & 0xFF)) {
                        onlyContinuationsAfter = false;
                        break;
                    }
                }
                if (onlyContinuationsAfter) {
                    return i;
                }
            }
            break;
        }
        return -1;
    }

    private static boolean isContinuationByte(int b) {
        return (b & 0xC0) == 0x80;
    }

    private static int utf8CharLength(int lead) {
        if ((lead & 0x80) == 0x00) return 1;
        if ((lead & 0xE0) == 0xC0) return 2;
        if ((lead & 0xF0) == 0xE0) return 3;
        if ((lead & 0xF8) == 0xF0) return 4;
        return -1;
    }
}