package com.logviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

public class LineCashManager {

    private static final long CHECKPOINT_STEP = 16L * 1024L * 1024L; // 16MBごと
    private static final int SCAN_BUFFER_BYTES = 1024 * 1024; // 1MB
    private static final ConcurrentHashMap<String, LineIndex> LINE_CACHE = new ConcurrentHashMap<>();

    @FunctionalInterface
    private interface ByteStepHandler {
        boolean onByte(long offset, byte value, long lineCount);
    }

    private record ScanResult(long finalOffset, long lineCount, boolean stoppedEarly) {}

    private static final class LineIndex {
        // offset -> その地点までの累積改行数
        private final NavigableMap<Long, Long> checkpoints = new TreeMap<>();
        private final String snapshotHash;
        private long nextCheckpointOffset = CHECKPOINT_STEP;

        LineIndex(FileSnapshot snapshot) {
            this.snapshotHash = extractHash(snapshot);
            checkpoints.put(0L, 0L);
        }

        public static String extractHash(FileSnapshot snapshot) {
            if (snapshot == null || snapshot.hash() == null) {
                return "";
            }
            return snapshot.hash();
        }

        Map.Entry<Long, Long> floorCheckpointFromOffset(long targetOffset) {
            return checkpoints.floorEntry(targetOffset);
        }

        Map.Entry<Long, Long> floorCheckpointFromLineNo(long targetLineNumber) {
            long targetNewlinesBefore = Math.max(0L, targetLineNumber - 1L);
            Map.Entry<Long, Long> checkpoint = Map.entry(0L, 0L);

            for (Map.Entry<Long, Long> entry : checkpoints.entrySet()) {
                if (entry.getValue() <= targetNewlinesBefore) {
                    checkpoint = entry;
                } else {
                    break;
                }
            }
            return checkpoint;
        }

        void recordIfNeeded(long offset, long count) {
            if (offset >= nextCheckpointOffset) {
                checkpoints.putIfAbsent(offset, count);
                while (nextCheckpointOffset <= offset) {
                    nextCheckpointOffset += CHECKPOINT_STEP;
                }
            }
        }

        private ScanResult scanFrom(
                SeekableByteChannel channel,
                long startOffset,
                long startLineCount,
                long maxBytesToScan,
                ByteStepHandler handler
        ) throws IOException {
            long cursor = startOffset;
            long lineCount = startLineCount;
            long remaining = maxBytesToScan;

            if (remaining <= 0L) {
                return new ScanResult(cursor, lineCount, false);
            }

            long savedPos = channel.position();
            try {
                channel.position(cursor);
                byte[] buffArray = new byte[SCAN_BUFFER_BYTES];

                while (remaining > 0L) {
                    ByteBuffer buf = ByteBuffer.wrap(buffArray);
                    while (buf.hasRemaining()) {
                        if (channel.read(buf) <= 0) {
                            break;
                        }
                    }

                    int n = buf.position();
                    if (n <= 0) {
                        break;
                    }

                    int stepLen = (int) Math.min((long) n, remaining);
                    for (int i = 0; i < stepLen; i++) {
                        long currentOffset = cursor + i;
                        byte b = buffArray[i];
                        if (b == (byte) '\n') {
                            lineCount++;
                            recordIfNeeded(currentOffset + 1L, lineCount);
                        } else {
                            recordIfNeeded(currentOffset, lineCount);
                        }

                        if (!handler.onByte(currentOffset, b, lineCount)) {
                            return new ScanResult(currentOffset + 1L, lineCount, true);
                        }
                    }

                    cursor += stepLen;
                    remaining -= stepLen;
                }
            } finally {
                channel.position(savedPos);
            }

            return new ScanResult(cursor, lineCount, false);
        }

        synchronized long getStartLineNumber(long targetOffset, SeekableByteChannel channel) throws IOException {
            if (channel == null || targetOffset < 0L) {
                return -1L;
            }
            if (targetOffset == 0L) {
                return 1L;
            }
            long newlines = countNewlinesBefore(targetOffset, channel);
            return (newlines < 0L) ? -1L : newlines + 1L;
        }

        synchronized long countNewlinesBefore(long targetOffset, SeekableByteChannel channel) throws IOException {
            if (channel == null || targetOffset < 0L) {
                return -1L;
            }
            if (targetOffset == 0L) {
                return 0L;
            }

            Map.Entry<Long, Long> cash = floorCheckpointFromOffset(targetOffset);
            long startOffset = cash.getKey();
            long startLineCount = cash.getValue();

            if (startOffset == targetOffset) {
                return startLineCount;
            }

            ScanResult result = scanFrom(
                    channel,
                    startOffset,
                    startLineCount,
                    targetOffset - startOffset,
                    (offset, b, lineCount) -> true
            );
            return result.lineCount();
        }

        synchronized long getOffsetFromLineNo(
                SeekableByteChannel channel,
                long fileSize,
                long targetLineNo
        ) throws IOException {
            if (channel == null || fileSize < 0L || targetLineNo < 1L) {
                return -1L;
            }
            if (fileSize == 0L) {
                return -1L;
            }
            if (targetLineNo == 1L) {
                return 0L;
            }

            long targetNewlinesBefore = targetLineNo - 1L;
            Map.Entry<Long, Long> cash = floorCheckpointFromLineNo(targetLineNo);
            long startOffset = cash.getKey();
            long startLineCount = cash.getValue();

            if (startLineCount == targetNewlinesBefore) {
                return (startOffset < fileSize) ? startOffset : -1L;
            }

            final long[] matchedOffset = { -1L };
            ScanResult result = scanFrom(
                    channel,
                    startOffset,
                    startLineCount,
                    fileSize - startOffset,
                    (offset, b, lineCount) -> {
                        if (b == (byte) '\n' && lineCount == targetNewlinesBefore) {
                            long candidate = offset + 1L;
                            if (candidate < fileSize) {
                                matchedOffset[0] = candidate;
                            }
                            return false;
                        }
                        return true;
                    }
            );

            return result.stoppedEarly() ? matchedOffset[0] : -1L;
        }

        synchronized long getTotalLineCount(SeekableByteChannel channel, long fileSize) throws IOException {
            if (channel == null || fileSize < 0L) {
                return -1L;
            }
            if (fileSize == 0L) {
                return 0L;
            }

            long limitBytes = Math.min(fileSize, channel.size());
            if (limitBytes <= 0L) {
                return 0L;
            }

            long newlines = countNewlinesBefore(limitBytes, channel);
            return (newlines < 0L) ? -1L : newlines + 1L;
        }
    }

    private static LineIndex getOrCreateIndex(
            String cacheKey,
            FileSnapshot snapshot
    ) {
        Objects.requireNonNull(cacheKey, "cacheKey");

        String targetHash = LineIndex.extractHash(snapshot);

        return LINE_CACHE.compute(cacheKey, (key, current) -> {
            if (current != null
                    && Objects.equals(current.snapshotHash, targetHash)) {
                return current;
            }

            return new LineIndex(snapshot);
        });
    }

    public static long getStartLineNumberFromOffset(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long targetOffset
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getStartLineNumber(targetOffset, channel);
    }

    public static long getOffsetFromLineNo(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long fileSize,
            long targetLineNo
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getOffsetFromLineNo(channel, fileSize, targetLineNo);
    }

    public static long getTotalLineCount(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long fileSize
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getTotalLineCount(channel, fileSize);
    }

    public static void clearCacheForKey(String cacheKey) {
        if (cacheKey != null) {
            LINE_CACHE.remove(cacheKey);
        }
    }
}