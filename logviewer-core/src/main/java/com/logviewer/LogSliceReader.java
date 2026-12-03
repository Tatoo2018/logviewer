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
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 巨大ログファイルから指定サイズ（最大 {@value #MAX_CHUNK_BYTES} バイト）のチャンクを切り出し、
 * UTF-8 文字列としてデコードして返すユーティリティクラスです。
 *
 * <p>呼び出し元から渡されるオフセットや行番号はあくまで目安として扱われ、
 * 改行（{@code \n}）直後への行頭揃えや、マルチバイト UTF-8 文字の途中切断を避けるための
 * 境界調整により、実際に読み込まれる範囲（{@link LogSlice#startOffset()} ～ {@link LogSlice#endOffset()}）は
 * 要求値と異なる場合があります。
 */
public final class LogSliceReader {

    /** 1MB のバイト数。 */
    public static final long ONE_MB = 1024L * 1024L;
    /** チャンクサイズの下限バイト数。 */
    public static final long MIN_CHUNK_BYTES = 1L;
    /** 1リクエストあたりのチャンクサイズ上限（2MB）。 */
    public static final long MAX_CHUNK_BYTES = 2L * ONE_MB;
    /** 行頭探索時に後方へスキャンするバッファサイズ（1MB）。 */
    private static final int SCAN_BUFFER_BYTES = 1024 * 1024;

    private LogSliceReader() {}

    /** 1行あたりの正規表現検索対象バイト数上限（1MB）。 */
    private static final int MAX_LINE_SEARCH_BYTES = 1024 * 1024;
    /** プレビュー文字列の最大文字数。 */
    private static final int PREVIEW_MAX_CHARS = 20;

    /**
     * 行単位の正規表現検索マッチ結果を表すレコードです。
     *
     * @param lineNumber マッチした行番号（1始まり）
     * @param truncatedForSearch 1行が上限（1MB）を超えて先頭1MBに切り詰めて検索した場合は {@code true}
     * @param preview 行頭から最大 {@value #PREVIEW_MAX_CHARS} 文字のプレビュー（切り詰め時は末尾に {@code "..."} を付与）
     */
    public record LineMatchResult(
            long lineNumber,
            boolean truncatedForSearch,
            String preview
    ) {}

    /**
     * 初期読み込み時の基準位置を表す列挙型です。
     */
    public enum InitOrigin {
        /** ファイル先頭（オフセット {@code 0}）を基準に読み込みます。 */
        HEAD,
        /** ファイル末尾（{@code fileSize}）を基準に後方へ読み込みます。 */
        TAIL;

        /**
         * 文字列から {@link InitOrigin} を解決します。
         *
         * @param raw 変換元の文字列（{@code null} や空白、未知の値は {@link #TAIL} 扱い）
         * @return 解決された {@link InitOrigin}
         */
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

    /**
     * デコード時に先頭・末尾の UTF-8 文字境界チェックをどの側へ適用するかを指定する列挙型です。
     */
    public enum DecodeBoundaryMode {
        /** 先頭・末尾ともに境界調整を行いません。 */
        NONE,
        /** 先頭側のみ、孤立した UTF-8 継続バイトのスキップ調整を行います。末尾側は分断されない前提として扱います。 */
        LEADING_ONLY,
        /** 末尾側のみ、終端未満の読み取り時に不完全な UTF-8 バイト列の手前まで切り詰めます。先頭側は境界が揃っている前提として扱います。 */
        TRAILING_ONLY,
        /** 先頭・末尾の両方で境界調整を行います。 */
        BOTH;

        /**
         * 先頭側の境界チェックを行うかを返します。
         *
         * @return 先頭側をチェックする場合は {@code true}
         */
        public boolean checkLeading() {
            return this == LEADING_ONLY || this == BOTH;
        }

        /**
         * 末尾側の境界チェックを行うかを返します。
         *
         * @return 末尾側をチェックする場合は {@code true}
         */
        public boolean checkTrailing() {
            return this == TRAILING_ONLY || this == BOTH;
        }
    }

    /**
     * 純粋なファイルスライス結果（先頭ハッシュ情報を含まない）を表すレコードです。
     * 実際にデコード・確定したバイト範囲（{@code startOffset} ～ {@code endOffset}）と
     * 開始行番号（1始まり）を保持します。
     *
     * @param content デコード済みの文字列
     * @param startOffset 実際に読み取りを開始したバイトオフセット（境界調整後）
     * @param endOffset 実際に読み取りを終了したバイトオフセット（境界調整後）
     * @param startLineNumber {@code startOffset} 位置の開始行番号（1始まり）
     * @param totalBytes 読み込み時点の対象ファイル総バイト数
     */
    public record LogSlice(
            String content,
            long startOffset,
            long endOffset,
            long startLineNumber,
            long totalBytes
    ) {
        /**
         * 空ファイル等に対応する空の {@link LogSlice} を生成します。
         *
         * @param totalBytes ファイル総バイト数
         * @return 空の {@link LogSlice}
         */
        public static LogSlice empty(long totalBytes) {
            return new LogSlice("", 0L, 0L, 1L, totalBytes);
        }
    }

    /**
     * レスポンス出力用に {@link LogSlice} と {@link FileSnapshot} を束ねるデータレコードです。
     *
     * @param slice スライス結果
     * @param snapshot ファイル同一性検証用のスナップショット
     */
    public record SliceResponseData(
            LogSlice slice,
            FileSnapshot snapshot
    ) {}

    /**
     * デコード結果と先頭スキップバイト数・消費バイト数を保持する内部レコードです。
     */
    private record DecodedChunk(String text, int leadingSkippedBytes, int consumedBytes) {}

    /**
     * 行番号またはオフセットの解決に失敗した際にスローされる例外です。
     */
    public static final class InvalidLineLookupException extends IOException {
        /**
         * 指定されたメッセージで例外を生成します。
         *
         * @param message エラーメッセージ
         */
        public InvalidLineLookupException(String message) {
            super(message);
        }
    }

    /**
     * 要求されたチャンクサイズを {@value #MIN_CHUNK_BYTES} ～ {@value #MAX_CHUNK_BYTES} の範囲にクランプします。
     *
     * @param parsed 要求チャンクサイズ（バイト）
     * @return 補正後のチャンクサイズ（バイト）
     */
    public static long resolveChunkBytesLong(long parsed) {
        return Math.max(MIN_CHUNK_BYTES, Math.min(parsed, MAX_CHUNK_BYTES));
    }

    /**
     * ファイルの先頭（{@link InitOrigin#HEAD}）または末尾（{@link InitOrigin#TAIL}）を基準に、
     * 最大 {@code chunkBytes}（上限 {@value #MAX_CHUNK_BYTES}）の初期スライスを読み込みます。
     *
     * <p><b>オフセットと境界の扱い:</b>
     * <ul>
     *   <li>{@link InitOrigin#HEAD} の場合: オフセット {@code 0}（ファイル先頭）から開始します。
     *       末尾は {@code 0 + chunkBytes} 付近の目安位置で切り出され、後続チャンクへつながる前提で
     *       末尾に不完全な UTF-8 バイト列が残る場合は手前までに調整されます（ファイル終端に達し、
     *       かつ末尾が不完全バイト列でない場合は終端までデコードします）。</li>
     *   <li>{@link InitOrigin#TAIL} の場合: {@code fileSize - chunkBytes} を目安開始位置とし、
     *       ファイル先頭以外であれば直前の改行（{@code \n}）の直後へ行頭揃え（{@code actualStart}）します。
     *       先頭側には孤立した UTF-8 継続バイトのスキップ調整が働き、末尾側はファイル終端まで読み込みます。</li>
     * </ul>
     *
     * @param targetFile 読み込み対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param origin 初期読み込みの基準位置（{@code null} の場合は {@link InitOrigin#TAIL}）
     * @param chunkBytes 要求チャンクサイズ（バイト。{@link #resolveChunkBytesLong(long)} で上限・下限補正されます）
     * @return 読み込んだ {@link LogSlice}
     * @throws IOException ファイルサイズ取得やチャネル読み込みに失敗した場合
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

    /**
     * 指定したオフセット（{@code rewindBeforeOffset}）の直前へ向かって、
     * 最大 {@code chunkBytes}（上限 {@value #MAX_CHUNK_BYTES}）の範囲を遡って読み込みます。
     *
     * <p><b>オフセットと境界の扱い:</b>
     * <ul>
     *   <li>{@code rewindBeforeOffset} は取得範囲の終了側目安（クランプ後を {@code actualEnd}）として扱い、
     *       開始目安は {@code actualEnd - chunkBytes}（最小 {@code 0}）とします。</li>
     *   <li>このメソッド自体では {@link #alignStartToLineBoundary} による改行探索は行いません。
     *       {@code actualStart > 0} の場合は前方（より小さいオフセット側）に継続データがある前提で、
     *       先頭にある孤立した UTF-8 継続バイトをスキップして {@link LogSlice#startOffset()} を進めます。</li>
     *   <li>末尾側（{@code actualEnd}）は「ここを区切りとして逆方向へ戻ってきた境界」として扱うため、
     *       {@code actualEnd < fileSize} の場合でも末尾のバイト列分断を抑止する前提（{@link DecodeBoundaryMode#LEADING_ONLY}）でデコードします。</li>
     * </ul>
     *
     * @param targetFile 読み込み対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param rewindBeforeOffset 遡り読み込みの終了側目安オフセット
     * @param chunkBytes 要求チャンクサイズ（バイト。{@link #resolveChunkBytesLong(long)} で上限・下限補正されます）
     * @return 読み込んだ {@link LogSlice}
     * @throws IOException ファイルサイズ取得やチャネル読み込みに失敗した場合
     */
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

    /**
     * 指定した開始オフセット（{@code startPos}）から順方向へ、
     * 最大 {@code chunkBytes}（上限 {@value #MAX_CHUNK_BYTES}）の範囲を読み込みます。
     *
     * <p><b>オフセットと境界の扱い:</b>
     * <ul>
     *   <li>{@code startPos} はファイルサイズ内にクランプされた開始目安（{@code actualStart}）として扱われ、
     *       {@link #seekSlice} と異なり先頭を改行位置へ引き戻す処理は行いません。
     *       呼び出し元で前回の {@link LogSlice#endOffset()} 等、文字／バイト境界が揃った位置を渡すことを想定しています。</li>
     *   <li>先頭側には {@link DecodeBoundaryMode#TRAILING_ONLY} が適用されるため、先頭バイト列の境界調整は行いません。</li>
     *   <li>終了目安は {@code min(fileSize, actualStart + chunkBytes)} とし、ファイル終端に達していない場合は
     *       末尾の途切れた UTF-8 マルチバイト列の手前までに {@link LogSlice#endOffset()} を調整します。</li>
     * </ul>
     *
     * @param targetFile 読み込み対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param startPos 開始目安オフセット
     * @param chunkBytes 要求チャンクサイズ（バイト。{@link #resolveChunkBytesLong(long)} で上限・下限補正されます）
     * @return 読み込んだ {@link LogSlice}
     * @throws IOException ファイルサイズ取得やチャネル読み込みに失敗した場合
     */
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

    /**
     * 指定したバイトオフセット（{@code startPos}）を目安としてシークし、
     * 行頭に揃えた開始位置から順方向へ最大 {@code chunkBytes} を読み込みます。
     *
     * <p><b>オフセットと境界の扱い:</b>
     * <ul>
     *   <li>{@code startPos} はあくまでシーク先の目安であり、{@code startPos > 0} の場合は直前の改行
     *       （{@code \n}）の直後へ {@code actualStart} が揃えられます（{@link LogSlice#startOffset()} は目安より前へ戻り得ます）。</li>
     *   <li>先頭・末尾の両方で境界チェック（{@link DecodeBoundaryMode#BOTH}）を行うため、
     *       {@code actualStart > 0} 時の先頭継続バイト調整と、ファイル終端未満時の末尾不完全 UTF-8 バイト列の手前切り詰めが適用されます。</li>
     * </ul>
     *
     * @param targetFile 読み込み対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param startPos シーク先の目安バイトオフセット
     * @param chunkBytes 要求チャンクサイズ（バイト。{@link #resolveChunkBytesLong(long)} で上限・下限補正されます）
     * @return 読み込んだ {@link LogSlice}
     * @throws IOException ファイルサイズ取得やチャネル読み込みに失敗した場合
     */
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

    /**
     * 指定した開始行番号（1始まり）の先頭オフセットを解決し、その行頭から順方向へ
     * 最大 {@code chunkBytes} を読み込みます。
     *
     * <p><b>オフセットと境界の扱い:</b>
     * <ul>
     *   <li>{@link LineCashManager#getOffsetFromLineNo} で求めた行頭オフセットを基準に、
     *       {@link #readLineAlignedForwardSlice}（{@link DecodeBoundaryMode#TRAILING_ONLY}）で読み込みます。</li>
     *   <li>行頭オフセットから開始するため先頭側の境界スキップは不要とし、終了目安（{@code lineStartOffset + chunkBytes} 付近）が
     *       ファイル終端未満の場合は末尾の不完全な UTF-8 バイト列の手前までに {@link LogSlice#endOffset()} を調整します。</li>
     * </ul>
     *
     * @param targetFile 読み込み対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param startLine 開始行番号（1以上）
     * @param chunkBytes 要求チャンクサイズ（バイト。{@link #resolveChunkBytesLong(long)} で上限・下限補正されます）
     * @return 読み込んだ {@link LogSlice}
     * @throws InvalidLineLookupException ファイルが空、{@code startLine < 1}、または行オフセットを解決できない場合
     * @throws IOException ファイルサイズ取得やチャネル読み込みに失敗した場合
     */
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

    /**
     * 目安開始オフセット（{@code startPos}）を行頭へ揃え、そこから順方向へ最大 {@code chunkBytes} を読み込みます。
     * 先頭は行頭（{@code \n} 直後または先頭）へ調整され、末尾は {@code min(fileSize, actualStart + chunkBytes)} を目安として
     * {@code boundaryMode} に従ってデコードされます。
     */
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
        long actualEnd = Math.min(fileSize, actualStart + chunkBytes);

        if (actualEnd <= actualStart) {
            actualEnd = fileSize;
        }

        return decodeSliceRange(channel, fileSize, actualStart, actualEnd, startLineNumber, boundaryMode);
    }

    /**
     * 指定されたバイト範囲（{@code startOffset} ～ {@code endOffset}）を読み込み、
     * 先頭・末尾の物理位置と {@code boundaryMode} に基づいて UTF-8 デコードとオフセット調整を行います。
     */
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

    /**
     * 確定した開始オフセット（{@code actualStartOffset}）に対応する1始まりの行番号を解決します。
     */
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

    /**
     * オフセットを {@code 0} ～ {@code fileSize} の範囲に収めます。
     */
    private static long clampOffset(long offset, long fileSize) {
        return Math.max(0L, Math.min(offset, fileSize));
    }

    /**
     * {@code pos} 以前から直近の改行（{@code \n}）を探し、その直後のオフセットを返します。
     * {@code pos} の直前バイトが {@code \n} なら {@code pos} をそのまま返し、見つからない場合は {@code 0L} を返します。
     */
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

    /**
     * チャネルの {@code startOffset} から最大 {@code length} バイトを読み込みます。
     * EOF 等で要求バイト数に満たない場合は実際に読めた長さの配列にトリムして返します。
     */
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

    /**
     * バイト配列を UTF-8 としてデコードします。
     * {@code mode} と前後コンテキスト・終端フラグに応じて、先頭の孤立継続バイトのスキップや
     * 末尾の不完全マルチバイト列の手前切り詰めを行います。
     */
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

    /**
     * 配列先頭に並んでいる孤立した UTF-8 継続バイト（{@code 10xxxxxx}）の直後のインデックスを返します。
     */
    private static int findLeadingOrphanedContinuationEnd(byte[] bytes) {
        int limit = Math.min(bytes.length, 3);
        int idx = 0;
        while (idx < limit && isContinuationByte(bytes[idx] & 0xFF)) {
            idx++;
        }
        return idx;
    }

    /**
     * 配列末尾にマルチバイト UTF-8 文字の途中までしか含まれていない場合、
     * その不完全な文字の先頭バイトインデックスを返します。完全または対象外の場合は {@code -1} を返します。
     */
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



    /**
     * 指定された開始行番号（1始まり）以降から、正規表現に一致する行を検索します。
     * {@link LineCashManager} から起点オフセットを取得し、呼び出し側で行頭揃えと開始行番号を確定します。
     *
     * @param targetFile 検索対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param pattern コンパイル済みの正規表現パターン
     * @param fromLineNumber 検索を開始する行番号（1以上）
     * @return マッチ結果のリスト
     * @throws InvalidLineLookupException {@code fromLineNumber < 1} または行番号解決に失敗した場合
     * @throws IOException チャネル読み込みに失敗した場合
     */
    public static List<LineMatchResult> searchLinesFrom(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            Pattern pattern,
            long fromLineNumber
    ) throws IOException {
        return searchLinesFrom(
                targetFile, cacheKey, snapshot, pattern, fromLineNumber, Long.MAX_VALUE, () -> false);
    }

    /**
     * 開始行番号・上限件数・中断判定を指定して、行単位の正規表現検索を行います。
     * 1行あたり最大 {@value #MAX_LINE_SEARCH_BYTES} バイトまでを対象とし、
     * マッチした行の行番号・1MB切り詰め有無・先頭プレビューを返します。
     *
     * @param targetFile 検索対象ファイルのパス
     * @param cacheKey 行番号インデックスキャッシュのキー
     * @param snapshot ファイル同一性検証用のスナップショット
     * @param pattern コンパイル済みの正規表現パターン
     * @param fromLineNumber 検索を開始する行番号（1以上）
     * @param maxMatches 取得する最大マッチ件数（0 以下の場合は空リストを返します）
     * @param cancelled 検索中断を判定するサプライヤ（{@code true} を返すと途中終了します）
     * @return マッチ結果のリスト
     * @throws InvalidLineLookupException {@code fromLineNumber < 1} または行番号解決に失敗した場合
     * @throws IOException チャネル読み込みに失敗した場合
     */
    public static List<LineMatchResult> searchLinesFrom(
            Path targetFile,
            String cacheKey,
            FileSnapshot snapshot,
            Pattern pattern,
            long fromLineNumber,
            long maxMatches,
            BooleanSupplier cancelled
    ) throws IOException {
        if (fromLineNumber < 1L) {
            throw new InvalidLineLookupException("fromLineNumber must be >= 1: " + fromLineNumber);
        }

        List<LineMatchResult> results = new ArrayList<>();
        if (pattern == null || maxMatches <= 0L) {
            return results;
        }

        long fileSize = Files.size(targetFile);
        if (fileSize == 0L) {
            return results;
        }

        BooleanSupplier cancelCheck = (cancelled != null) ? cancelled : () -> false;

        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            long cursorOffset;
            long currentLineNumber;

            if (fromLineNumber == 1L) {
                cursorOffset = 0L;
                currentLineNumber = 1L;
            } else {
                long candidateOffset = LineCashManager.getOffsetFromLineNo(
                        cacheKey, snapshot, channel, fileSize, fromLineNumber);
                if (candidateOffset < 0L || candidateOffset >= fileSize) {
                    return results;
                }
                cursorOffset = (candidateOffset == 0L)
                        ? 0L
                        : alignStartToLineBoundary(channel, candidateOffset);
                currentLineNumber = resolveStartLineNumberFromOffset(
                        cacheKey, snapshot, channel, cursorOffset);
            }

            while (cursorOffset < fileSize && results.size() < maxMatches) {
                if (cancelCheck.getAsBoolean()) {
                    break;
                }

                long lineEndOffset = findLineEndOffset(channel, cursorOffset, fileSize);
                long rawLineBytes = Math.max(0L, lineEndOffset - cursorOffset);
                boolean truncated = rawLineBytes > MAX_LINE_SEARCH_BYTES;
                int readBytesCount = (int) Math.min(rawLineBytes, MAX_LINE_SEARCH_BYTES);

                byte[] lineBytes = (readBytesCount > 0)
                        ? readExactRange(channel, cursorOffset, readBytesCount)
                        : new byte[0];

                String lineText = decodeLineBytes(lineBytes);
                if (pattern.matcher(lineText).find()) {
                    String preview = buildPreview(lineText, truncated);
                    results.add(new LineMatchResult(currentLineNumber, truncated, preview));
                }

                currentLineNumber++;
                cursorOffset = (lineEndOffset < fileSize) ? (lineEndOffset + 1L) : fileSize;
            }
        }

        return results;
    }

    /**
     * {@code lineStartOffset} から順方向にスキャンし、改行（{@code \n}）のバイトオフセットを返します。
     * 改行が見つからない場合は {@code fileSize} を返します。
     */
    private static long findLineEndOffset(
            SeekableByteChannel channel,
            long lineStartOffset,
            long fileSize
    ) throws IOException {
        long pos = lineStartOffset;
        byte[] buf = new byte[SCAN_BUFFER_BYTES];

        while (pos < fileSize) {
            channel.position(pos);
            ByteBuffer bb = ByteBuffer.wrap(buf);
            while (bb.hasRemaining()) {
                int n = channel.read(bb);
                if (n <= 0) {
                    break;
                }
            }
            int totalRead = bb.position();
            if (totalRead <= 0) {
                break;
            }

            for (int i = 0; i < totalRead; i++) {
                if (buf[i] == (byte) '\n') {
                    return pos + i;
                }
            }
            pos += totalRead;
        }

        return fileSize;
    }

    /**
     * 1行分のバイト列（末尾 {@code \r} 除去済み）を既存の {@link #decodeCompleteUtf8} で文字列化します。
     */
    private static String decodeLineBytes(byte[] bytes) {
        int end = bytes.length;
        if (end > 0 && bytes[end - 1] == (byte) '\r') {
            end--;
        }
        if (end <= 0) {
            return "";
        }

        byte[] target = (end == bytes.length) ? bytes : java.util.Arrays.copyOf(bytes, end);
        DecodedChunk decoded = decodeCompleteUtf8(
                target,
                true,
                false,
                false,
                DecodeBoundaryMode.NONE
        );
        return decoded.text();
    }

    /**
     * 検索対象文字列の先頭から最大 {@value #PREVIEW_MAX_CHARS} 文字を切り出し、
     * 文字切り詰めまたはバイト切り詰めが発生した場合は末尾に {@code "..."} を付与します。
     */
    private static String buildPreview(String lineText, boolean truncatedForSearch) {
        if (lineText == null || lineText.isEmpty()) {
            return truncatedForSearch ? "..." : "";
        }
        if (lineText.length() > PREVIEW_MAX_CHARS) {
            return lineText.substring(0, PREVIEW_MAX_CHARS) + "...";
        }
        if (truncatedForSearch) {
            return lineText + "...";
        }
        return lineText;
    }

    /**
     * 指定バイトが UTF-8 継続バイト（{@code 0x80..0xBF}）であるかを判定します。
     */
    private static boolean isContinuationByte(int b) {
        return (b & 0xC0) == 0x80;
    }

    /**
     * UTF-8 先頭バイトから期待される文字バイト長（1～4）を返します。不正な先頭バイトの場合は {@code -1} を返します。
     */
    private static int utf8CharLength(int lead) {
        if ((lead & 0x80) == 0x00) return 1;
        if ((lead & 0xE0) == 0xC0) return 2;
        if ((lead & 0xF0) == 0xE0) return 3;
        if ((lead & 0xF8) == 0xF0) return 4;
        return -1;
    }
}