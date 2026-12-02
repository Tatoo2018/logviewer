package com.logviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 巨大ログファイルにおけるバイトオフセットと1始まり行番号の相互変換を高速化するため、
 * 一定間隔（{@value #CHECKPOINT_STEP} バイト＝16MB）ごとのチェックポイント（オフセットと累積改行数）を
 * キャッシュ・管理するユーティリティクラスです。
 *
 * <p>{@link FileSnapshot#hash()} が変化した場合は同一ファイルではないとみなしてインデックスを再作成します。
 * 改行文字（{@code \n}）を1行の区切りとしてカウントします。
 *
 * <p><b>オフセットと行頭の扱い:</b>
 * キャッシュされたチェックポイントや {@link #getOffsetFromLineNo} が返すオフセットは、
 * 常に厳密な行頭位置であることを保証するものではなく、1行分の読み込みや走査を開始するための
 * 起点・目安位置として扱われます。たとえば1行が16MBを超える極端に長い行が存在する場合、
 * チェックポイント到達時点でもまだ同一行の途中であり、オフセットが厳密な行頭とは一致しないことがあります。
 * 呼び出し元側（{@link LogSliceReader#seekLineSlice} 等）では、この値を起点としつつ
 * 必要に応じて行頭揃え（{@code \n} 直後への調整）を行う前提で利用してください。
 */
public class LineCashManager {

    /** チェックポイントを記録するオフセット間隔（16MB）。 */
    private static final long CHECKPOINT_STEP = 16L * 1024L * 1024L;
    /** チャネルから一括読み込みするスキャンバッファサイズ（1MB）。 */
    private static final int SCAN_BUFFER_BYTES = 1024 * 1024;
    /** キャッシュキーごとの行インデックス保持マップ。 */
    private static final ConcurrentHashMap<String, LineIndex> LINE_CACHE = new ConcurrentHashMap<>();

    /**
     * スキャン中の1バイトごとの処理コールバックです。
     */
    @FunctionalInterface
    private interface ByteStepHandler {
        /**
         * 1バイト読み取り時の処理を行います。
         *
         * @param offset 現在処理中のバイトオフセット
         * @param value 読み取ったバイト値
         * @param lineCount 現在までの累積改行数（{@code \n} の出現数）
         * @return スキャンを継続する場合は {@code true}、打ち切る場合は {@code false}
         */
        boolean onByte(long offset, byte value, long lineCount);
    }

    /**
     * スキャン結果を表す内部レコードです。
     *
     * @param finalOffset スキャン終了時のバイトオフセット
     * @param lineCount スキャン終了時点の累積改行数
     * @param stoppedEarly コールバックにより途中終了した場合は {@code true}
     */
    private record ScanResult(long finalOffset, long lineCount, boolean stoppedEarly) {}

    /**
     * 単一ファイル（スナップショット基準）向けのオフセット・改行数チェックポイントインデックスです。
     * 保持するチェックポイントは走査開始の目安・足場として機能し、必ずしも厳密な行頭位置を表すとは限りません。
     */
    private static final class LineIndex {
        /** チェックポイントマップ（キー: バイトオフセット、値: そのオフセット到達時点の累積改行数、読み込み・走査の目安起点）。 */
        private final NavigableMap<Long, Long> checkpoints = new TreeMap<>();
        /** インデックス生成時に紐づけたスナップショットのハッシュ値。 */
        private final String snapshotHash;
        /** 次にチェックポイント記録を検討するオフセットのしきい値。 */
        private long nextCheckpointOffset = CHECKPOINT_STEP;

        /**
         * 指定された {@link FileSnapshot} を基準に初期チェックポイント（オフセット {@code 0}、改行数 {@code 0}）を持つインデックスを生成します。
         *
         * @param snapshot 対象ファイルのスナップショット
         */
        LineIndex(FileSnapshot snapshot) {
            this.snapshotHash = extractHash(snapshot);
            checkpoints.put(0L, 0L);
        }

        /**
         * {@link FileSnapshot} からハッシュ文字列を取り出します（{@code null} の場合は空文字）。
         *
         * @param snapshot スナップショット
         * @return ハッシュ文字列
         */
        public static String extractHash(FileSnapshot snapshot) {
            if (snapshot == null || snapshot.hash() == null) {
                return "";
            }
            return snapshot.hash();
        }

        /**
         * {@code targetOffset} 以下の最大のチェックポイントエントリを返します。
         *
         * @param targetOffset 基準となるバイトオフセット
         * @return 該当するチェックポイントエントリ（存在しない場合は {@code null}）
         */
        Map.Entry<Long, Long> floorCheckpointFromOffset(long targetOffset) {
            return checkpoints.floorEntry(targetOffset);
        }

        /**
         * {@code targetLineNumber} の直前までに必要な改行数以下で、最大の累積改行数を持つチェックポイントを返します。
         * 返されるエントリのオフセットは探索・読み込み開始の目安であり、1行が長い場合などは厳密な行頭と一致しないことがあります。
         *
         * @param targetLineNumber 対象の行番号（1始まり）
         * @return 開始位置として利用できるチェックポイントエントリ
         */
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

        /**
         * 現在のオフセットが {@code nextCheckpointOffset} 以上の場合にチェックポイントを登録し、次のしきい値を進めます。
         * 1行が極端に長い場合は、改行（{@code \n}）に到達していない途中位置でもオフセット間隔ごとに記録されます。
         *
         * @param offset 現在のバイトオフセット
         * @param count 現在までの累積改行数
         */
        void recordIfNeeded(long offset, long count) {
            if (offset >= nextCheckpointOffset) {
                checkpoints.putIfAbsent(offset, count);
                while (nextCheckpointOffset <= offset) {
                    nextCheckpointOffset += CHECKPOINT_STEP;
                }
            }
        }

        /**
         * {@code startOffset} から最大 {@code maxBytesToScan} バイトを走査し、改行数の集計とチェックポイント登録を行います。
         * 呼び出し元のチャネル位置は {@code finally} で復元されます。
         *
         * @param channel 読み込み元チャネル
         * @param startOffset 走査開始オフセット（目安・起点）
         * @param startLineCount 開始時点の累積改行数
         * @param maxBytesToScan 最大走査バイト数
         * @param handler 1バイトごとのコールバック
         * @return 走査結果
         * @throws IOException チャネル読み込みに失敗した場合
         */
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

        /**
         * 指定オフセット位置が属する1始まりの行番号を返します。
         *
         * @param targetOffset 対象のバイトオフセット（{@code 0} 以上）
         * @param channel 読み込み元チャネル
         * @return 1始まりの行番号（不正な引数等の場合は {@code -1L}）
         * @throws IOException チャネル読み込みに失敗した場合
         */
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

        /**
         * {@code [0, targetOffset)} の範囲に含まれる改行（{@code \n}）の数を数えます。
         *
         * @param targetOffset 終了バイトオフセット（排他的）
         * @param channel 読み込み元チャネル
         * @return 改行数（不正な引数等の場合は {@code -1L}）
         * @throws IOException チャネル読み込みに失敗した場合
         */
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

        /**
         * 指定された1始まりの行番号（{@code targetLineNo}）に対応する開始オフセットを返します。
         *
         * <p>ここで返されるオフセットは1行分の読み込みを開始するための起点・目安位置として扱われ、
         * 常に厳密な行頭オフセットであることを保証するものではありません。たとえば1行が16MBを超えるような
         * 極端に長い行が存在する場合やキャッシュ上のチェックポイントを起点とする場合、返却値が厳密な行頭と
         * 一致しないケースがあるため、呼び出し元側で行頭揃え等を考慮する前提としてください。
         *
         * @param channel 読み込み元チャネル
         * @param fileSize 対象ファイルのサイズ（バイト）
         * @param targetLineNo 検索する行番号（1以上）
         * @return 対象行の開始オフセット（見つからない場合や範囲外・不正引数の場合は {@code -1L}）
         * @throws IOException チャネル読み込みに失敗した場合
         */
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

        /**
         * 指定されたファイルサイズ（チャネルサイズを上限）までの総行数を返します。
         *
         * @param channel 読み込み元チャネル
         * @param fileSize 対象ファイルのサイズ（バイト）
         * @return 総行数（空ファイルは {@code 0L}、不正引数の場合は {@code -1L}）
         * @throws IOException チャネルサイズ取得または読み込みに失敗した場合
         */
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

    /**
     * {@code cacheKey} と {@code snapshot.hash()} に対応する {@link LineIndex} を取得します。
     * ハッシュが一致しない場合は新しい {@link LineIndex} で置き換えます。
     *
     * @param cacheKey キャッシュキー（{@code null} 不可）
     * @param snapshot 現在のファイルスナップショット
     * @return 有効な {@link LineIndex}
     */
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

    /**
     * 指定オフセット位置の1始まり行番号を取得します。
     *
     * @param cacheKey キャッシュキー（{@code null} 不可）
     * @param snapshot 現在のファイルスナップショット
     * @param channel 読み込み元チャネル
     * @param targetOffset 対象のバイトオフセット
     * @return 1始まりの行番号（不正時等は {@code -1L}）
     * @throws IOException チャネル読み込みに失敗した場合
     */
    public static long getStartLineNumberFromOffset(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long targetOffset
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getStartLineNumber(targetOffset, channel);
    }

    /**
     * 指定された1始まり行番号に対応する開始オフセットを取得します。
     * 返される値は1行分の読み込み起点・目安オフセットであり、必ずしも厳密な行頭位置とは限りません。
     * 1行が16MBを超える長大な行がある場合やチェックポイントを起点とするケースでは、
     * 呼び出し元側で行頭揃え等を考慮する前提で利用してください。
     *
     * @param cacheKey キャッシュキー（{@code null} 不可）
     * @param snapshot 現在のファイルスナップショット
     * @param channel 読み込み元チャネル
     * @param fileSize 対象ファイルのサイズ（バイト）
     * @param targetLineNo 検索する行番号（1以上）
     * @return 対象行の開始オフセット（見つからない場合や範囲外・不正時は {@code -1L}）
     * @throws IOException チャネル読み込みに失敗した場合
     */
    public static long getOffsetFromLineNo(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long fileSize,
            long targetLineNo
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getOffsetFromLineNo(channel, fileSize, targetLineNo);
    }

    /**
     * 指定ファイルサイズの総行数を取得します。
     *
     * @param cacheKey キャッシュキー（{@code null} 不可）
     * @param snapshot 現在のファイルスナップショット
     * @param channel 読み込み元チャネル
     * @param fileSize 対象ファイルのサイズ（バイト）
     * @return 総行数（空ファイルは {@code 0L}、不正時は {@code -1L}）
     * @throws IOException チャネルサイズ取得または読み込みに失敗した場合
     */
    public static long getTotalLineCount(
            String cacheKey,
            FileSnapshot snapshot,
            SeekableByteChannel channel,
            long fileSize
    ) throws IOException {
        return getOrCreateIndex(cacheKey, snapshot).getTotalLineCount(channel, fileSize);
    }

    /**
     * 指定されたキャッシュキーのエントリをキャッシュから削除します。
     *
     * @param cacheKey 削除対象のキャッシュキー（{@code null} の場合は何もしません）
     */
    public static void clearCacheForKey(String cacheKey) {
        if (cacheKey != null) {
            LINE_CACHE.remove(cacheKey);
        }
    }
}