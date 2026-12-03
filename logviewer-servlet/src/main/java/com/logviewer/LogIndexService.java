package com.logviewer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.ja.JapaneseAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;

/**
 * 行番号付きLuceneインデックスの非同期作成・進捗保持・更新・破棄を担うサービス。
 */
public final class LogIndexService {

    private static final Logger LOGGER = Logger.getLogger(LogIndexService.class.getName());

    private static final String FIELD_LINE = "line";
    private static final String FIELD_BODY = "body";
    private static final String PROGRESS_FILE_NAME = "progress.properties";

    // 前回処理した最終行の番号と開始バイトオフセット（次回はこの行からやり直す）
    private static final String KEY_LAST_LINE_NUMBER = "lastLineNumber";
    private static final String KEY_LAST_LINE_START_OFFSET = "lastLineStartOffset";
    private static final String KEY_SNAPSHOT_SIZE = "snapshotSize";
    private static final String KEY_SNAPSHOT_HASH = "snapshotHash";

    private static final int MAX_LINE_BYTES = 1024 * 1024; // 1行あたりの読み込み上限: 1MB
    private static final int READ_BUFFER_BYTES = 64 * 1024;

    private static final Path BASE_INDEX_DIR = Path.of("luceneworkdir", "lucene-index");

    private static final ConcurrentHashMap<String, Boolean> RUNNING_TARGETS = new ConcurrentHashMap<>();

    private static final ExecutorService INDEX_EXECUTOR = Executors.newFixedThreadPool(
            2,
            new NamedDaemonThreadFactory("logviewer-lucene-indexer")
    );

    private LogIndexService() {
    }

    public static boolean kickIndexing(
            String targetId,
            Path targetFile,
            FileSnapshot snapshot,
            long maxLines
    ) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Objects.requireNonNull(targetFile, "targetFile must not be null");
        if (maxLines < 1L) {
            throw new IllegalArgumentException("maxLines must be >= 1");
        }

        if (RUNNING_TARGETS.putIfAbsent(targetId, Boolean.TRUE) != null) {
            if (LOGGER.isLoggable(Level.INFO)) {
                LOGGER.info("[INDEX] skipped (already running): target=" + targetId);
            }
            return false;
        }

        try {
            INDEX_EXECUTOR.submit(() -> {
                try {
                    runIndexingTask(targetId, targetFile, snapshot, maxLines);
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "[INDEX] failed: target=" + targetId, e);
                } finally {
                    RUNNING_TARGETS.remove(targetId);
                }
            });
            return true;
        } catch (RuntimeException e) {
            RUNNING_TARGETS.remove(targetId);
            throw e;
        }
    }

    private static void runIndexingTask(
            String targetId,
            Path targetFile,
            FileSnapshot snapshot,
            long maxLines
    ) throws IOException {
        if (!Files.isRegularFile(targetFile)) {
            LOGGER.warning("[INDEX] target file not found: target=" + targetId + ", file=" + targetFile);
            return;
        }

        Path targetDir = resolveTargetIndexDir(targetId);
        Path progressFile = targetDir.resolve(PROGRESS_FILE_NAME);
        Files.createDirectories(targetDir);

        FileSnapshot effectiveSnapshot = (snapshot != null) ? snapshot : FileSnapshot.capture(targetFile);
        ProgressState progress = loadProgress(progressFile);

        if ((progress.lastLineNumber() > 0L || progress.lastLineStartOffset() > 0L)
                && isStaleProgress(progress, effectiveSnapshot, targetFile)) {
            LOGGER.info("[INDEX] stale progress detected, resetting index: target=" + targetId);
            deleteDirectoryContents(targetDir);
            Files.createDirectories(targetDir);
            progress = new ProgressState(0L, 0L, "", "");
        }

        long fileSize = Files.size(targetFile);
        long startByteOffset;
        long previousLineNumber;
        boolean reindexLastLine;

        if (progress.lastLineNumber() > 0L && progress.lastLineStartOffset() <= fileSize) {
            // 前回の最終行を含めてやり直すため、その行の直前（line - 1）と開始オフセットから再開
            reindexLastLine = true;
            previousLineNumber = progress.lastLineNumber() - 1L;
            startByteOffset = progress.lastLineStartOffset();
        } else {
            reindexLastLine = false;
            previousLineNumber = 0L;
            startByteOffset = 0L;
        }

        long currentLineNumber = previousLineNumber;
        long processedLines = 0L;
        long newLastLineNumber = progress.lastLineNumber();
        long newLastLineStartOffset = progress.lastLineStartOffset();
        boolean wroteAnyDoc = false;

        Analyzer analyzer = new JapaneseAnalyzer();
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);

        try (Directory directory = FSDirectory.open(targetDir);
             IndexWriter writer = new IndexWriter(directory, config);
             SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {

            if (reindexLastLine && progress.lastLineNumber() > 0L) {
                writer.deleteDocuments(LongPoint.newRangeQuery(FIELD_LINE, progress.lastLineNumber(), Long.MAX_VALUE));
                wroteAnyDoc = true;
            }

            channel.position(startByteOffset);
            ByteBuffer ioBuf = ByteBuffer.allocate(READ_BUFFER_BYTES);
            ByteArrayOutputStream lineBytes = new ByteArrayOutputStream(4096);
            boolean skippingOversizedLine = false;
            long currentLineStartOffset = startByteOffset;
            long scanByteOffset = startByteOffset;

            while (processedLines < maxLines) {
                ioBuf.clear();
                int bytesRead = channel.read(ioBuf);
                if (bytesRead <= 0) {
                    break;
                }
                ioBuf.flip();

                while (ioBuf.hasRemaining() && processedLines < maxLines) {
                    byte b = ioBuf.get();
                    long bytePosBeforeRead = scanByteOffset;
                    scanByteOffset++;

                    if (b == (byte) '\n') {
                        if (!skippingOversizedLine) {
                            currentLineNumber++;
                            addLineDocument(writer, currentLineNumber, lineBytes.toByteArray());
                            processedLines++;
                            newLastLineNumber = currentLineNumber;
                            newLastLineStartOffset = currentLineStartOffset;
                            wroteAnyDoc = true;
                        }
                        lineBytes.reset();
                        skippingOversizedLine = false;
                        currentLineStartOffset = scanByteOffset;
                    } else if (!skippingOversizedLine) {
                        if (lineBytes.size() == 0) {
                            currentLineStartOffset = bytePosBeforeRead;
                        }
                        if (lineBytes.size() < MAX_LINE_BYTES) {
                            lineBytes.write(b);
                        } else {
                            // 1MB上限到達: ここまでを1行として登録し、同一行の改行まで読み飛ばす
                            currentLineNumber++;
                            addLineDocument(writer, currentLineNumber, lineBytes.toByteArray());
                            processedLines++;
                            newLastLineNumber = currentLineNumber;
                            newLastLineStartOffset = currentLineStartOffset;
                            wroteAnyDoc = true;

                            lineBytes.reset();
                            skippingOversizedLine = true;
                        }
                    }
                }
            }

            // 改行（\n）なしで終わっている最終行も対象に含める
            if (processedLines < maxLines && !skippingOversizedLine && lineBytes.size() > 0) {
                currentLineNumber++;
                addLineDocument(writer, currentLineNumber, lineBytes.toByteArray());
                processedLines++;
                newLastLineNumber = currentLineNumber;
                newLastLineStartOffset = currentLineStartOffset;
                wroteAnyDoc = true;
            }

            if (wroteAnyDoc) {
                writer.commit();
            }
        } finally {
            analyzer.close();
        }

        saveProgress(progressFile, new ProgressState(
                newLastLineNumber,
                newLastLineStartOffset,
                effectiveSnapshot.fileSizeWhenMemorized() != null
                        ? String.valueOf(effectiveSnapshot.fileSizeWhenMemorized())
                        : String.valueOf(Files.size(targetFile)),
                effectiveSnapshot.hash() != null ? effectiveSnapshot.hash() : ""
        ));

        if (LOGGER.isLoggable(Level.INFO)) {
            LOGGER.info("[INDEX] finished: target=" + targetId
                    + ", processedLines=" + processedLines
                    + ", lastLineNumber=" + newLastLineNumber
                    + ", lastLineStartOffset=" + newLastLineStartOffset);
        }
    }

    private static void addLineDocument(IndexWriter writer, long lineNumber, byte[] rawLineBytes) throws IOException {
        String lineText = decodeLineBytesTrimmingIncompleteUtf8(rawLineBytes);
        Document doc = new Document();
        doc.add(new LongPoint(FIELD_LINE, lineNumber));
        doc.add(new StoredField(FIELD_LINE, lineNumber));
        doc.add(new NumericDocValuesField(FIELD_LINE, lineNumber));
        doc.add(new TextField(FIELD_BODY, lineText, Field.Store.NO));
        writer.addDocument(doc);
    }

    private static String decodeLineBytesTrimmingIncompleteUtf8(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return "";
        }
        int len = rawBytes.length;
        if (len > 0 && rawBytes[len - 1] == (byte) '\r') {
            len--;
        }
        if (len <= 0) {
            return "";
        }

        int validEnd = trimTrailingIncompleteUtf8(rawBytes, len);
        if (validEnd <= 0) {
            return "";
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        ByteBuffer in = ByteBuffer.wrap(rawBytes, 0, validEnd);
        CharBuffer out = CharBuffer.allocate(validEnd);
        while (true) {
            CoderResult cr = decoder.decode(in, out, true);
            if (cr.isOverflow()) {
                CharBuffer grown = CharBuffer.allocate(out.capacity() * 2 + 16);
                out.flip();
                grown.put(out);
                out = grown;
                continue;
            }
            break;
        }
        decoder.flush(out);
        out.flip();
        return out.toString();
    }

    private static int trimTrailingIncompleteUtf8(byte[] buf, int len) {
        int checkStart = Math.max(0, len - 4);
        int i = len - 1;
        while (i >= checkStart && (buf[i] & 0b1100_0000) == 0b1000_0000) {
            i--;
        }
        if (i < 0) {
            return len;
        }
        int b = buf[i] & 0xFF;
        int expectedLen;
        if ((b & 0b1000_0000) == 0) {
            expectedLen = 1;
        } else if ((b & 0b1110_0000) == 0b1100_0000) {
            expectedLen = 2;
        } else if ((b & 0b1111_0000) == 0b1110_0000) {
            expectedLen = 3;
        } else if ((b & 0b1111_1000) == 0b1111_0000) {
            expectedLen = 4;
        } else {
            return len;
        }

        int actualLen = len - i;
        if (actualLen < expectedLen) {
            return i;
        }
        return len;
    }

    public static void clearIndex(String targetId) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Path targetDir = resolveTargetIndexDir(targetId);
        if (Files.exists(targetDir)) {
            deleteDirectoryContents(targetDir);
            Files.deleteIfExists(targetDir);
        }
    }

    public static long getIndexedLines(String targetId) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Path progressFile = resolveTargetIndexDir(targetId).resolve(PROGRESS_FILE_NAME);
        return loadProgress(progressFile).lastLineNumber();
    }

    public static boolean isRunning(String targetId) {
        return targetId != null && RUNNING_TARGETS.containsKey(targetId);
    }

    public static Path resolveTargetIndexDir(String targetId) {
        String safeName = targetId.replaceAll("[^a-zA-Z0-9._-]", "_");
        return BASE_INDEX_DIR.resolve(safeName);
    }

    private static boolean isStaleProgress(ProgressState progress, FileSnapshot snapshot, Path targetFile) throws IOException {
        if (snapshot != null && snapshot.isReplaced(targetFile)) {
            return true;
        }
        long currentSize = Files.size(targetFile);
        if (currentSize < progress.lastLineStartOffset()) {
            return true;
        }
        if (progress.snapshotSize() != null && !progress.snapshotSize().isBlank()) {
            try {
                long prevSize = Long.parseLong(progress.snapshotSize());
                if (currentSize < prevSize) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (snapshot != null && snapshot.hash() != null && !snapshot.hash().isBlank()
                && progress.snapshotHash() != null && !progress.snapshotHash().isBlank()
                && !progress.snapshotHash().equals(snapshot.hash())) {
            return true;
        }
        return false;
    }

    private static ProgressState loadProgress(Path progressFile) throws IOException {
        if (!Files.isRegularFile(progressFile)) {
            return new ProgressState(0L, 0L, "", "");
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(progressFile)) {
            props.load(in);
        }
        long lastLineNumber = 0L;
        try {
            lastLineNumber = Math.max(0L, Long.parseLong(props.getProperty(KEY_LAST_LINE_NUMBER, "0").trim()));
        } catch (NumberFormatException ignored) {
        }
        long lastLineStartOffset = 0L;
        try {
            lastLineStartOffset = Math.max(0L, Long.parseLong(props.getProperty(KEY_LAST_LINE_START_OFFSET, "0").trim()));
        } catch (NumberFormatException ignored) {
        }
        String snapSize = props.getProperty(KEY_SNAPSHOT_SIZE, "");
        String snapHash = props.getProperty(KEY_SNAPSHOT_HASH, "");
        return new ProgressState(lastLineNumber, lastLineStartOffset, snapSize, snapHash);
    }

    private static void saveProgress(Path progressFile, ProgressState state) throws IOException {
        Properties props = new Properties();
        props.setProperty(KEY_LAST_LINE_NUMBER, Long.toString(state.lastLineNumber()));
        props.setProperty(KEY_LAST_LINE_START_OFFSET, Long.toString(state.lastLineStartOffset()));
        props.setProperty(KEY_SNAPSHOT_SIZE, state.snapshotSize() != null ? state.snapshotSize() : "");
        props.setProperty(KEY_SNAPSHOT_HASH, state.snapshotHash() != null ? state.snapshotHash() : "");

        Path tmpFile = progressFile.resolveSibling(PROGRESS_FILE_NAME + ".tmp");
        try (OutputStream out = Files.newOutputStream(
                tmpFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            props.store(out, "LogViewer Lucene Index Progress");
        }
        Files.move(
                tmpFile,
                progressFile,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
        );
    }

    private static void deleteDirectoryContents(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                if (!p.equals(dir)) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    public static List<Long> searchLineNumbers(
            String targetId,
            String queryText,
            long fromLine,
            int maxMatches
    ) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        if (queryText == null || queryText.isBlank()) {
            return List.of();
        }
        long safeFromLine = Math.max(1L, fromLine);
        int safeMaxMatches = Math.max(1, maxMatches);

        Path targetDir = resolveTargetIndexDir(targetId);
        if (!Files.isDirectory(targetDir)) {
            return List.of();
        }

        try (Directory directory = FSDirectory.open(targetDir)) {
            if (!DirectoryReader.indexExists(directory)) {
                return List.of();
            }

            try (DirectoryReader reader = DirectoryReader.open(directory);
                 Analyzer analyzer = new JapaneseAnalyzer()) {
                IndexSearcher searcher = new IndexSearcher(reader);
                Query query = parseBodyQuery(analyzer, queryText);

                Sort lineSort = new Sort(new SortField(FIELD_LINE, SortField.Type.LONG, false));
                int fetchLimit = Math.min(10_000, Math.max(safeMaxMatches * 2, safeMaxMatches));
                TopDocs topDocs = searcher.search(query, fetchLimit, lineSort);

                List<Long> results = new ArrayList<>(safeMaxMatches);
                for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
                    Document doc = searcher.storedFields().document(scoreDoc.doc, Set.of(FIELD_LINE));
                    Number lineVal = doc.getField(FIELD_LINE).numericValue();
                    if (lineVal == null) {
                        continue;
                    }
                    long lineNo = lineVal.longValue();
                    if (lineNo < safeFromLine) {
                        continue;
                    }
                    results.add(lineNo);
                    if (results.size() >= safeMaxMatches) {
                        break;
                    }
                }
                return results;
            }
        }
    }

    private static Query parseBodyQuery(Analyzer analyzer, String queryText) {
        QueryParser parser = new QueryParser(FIELD_BODY, analyzer);
        try {
            return parser.parse(queryText);
        } catch (ParseException e) {
            try {
                return parser.parse(QueryParser.escape(queryText));
            } catch (ParseException ex) {
                return new TermQuery(new org.apache.lucene.index.Term(FIELD_BODY, queryText));
            }
        }
    }

    private static final int MAX_SEARCH_PREVIEW_CHARS = 300;
    private static final int MAX_SEARCH_LINE_SCAN_BYTES = 1024 * 1024;

    public static List<LogSliceReader.LineMatchResult> searchIndex(
            String targetId,
            Path targetFile,
            FileSnapshot snapshot,
            String queryText,
            long fromLine,
            int maxMatches
    ) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Objects.requireNonNull(targetFile, "targetFile must not be null");

        List<Long> hitLines = searchLineNumbers(targetId, queryText, fromLine, maxMatches);
        if (hitLines.isEmpty() || !Files.isRegularFile(targetFile)) {
            return List.of();
        }

        TreeSet<Long> sortedUniqueLines = new TreeSet<>(hitLines);
        long maxTargetLine = sortedUniqueLines.last();

        Map<Long, LogSliceReader.LineMatchResult> foundByLine = new LinkedHashMap<>();
        long currentLineNumber = 0L;

        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        Files.newInputStream(targetFile),
                        StandardCharsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPLACE)
                                .onUnmappableCharacter(CodingErrorAction.REPLACE)))) {
            String line;
            while ((line = reader.readLine()) != null) {
                currentLineNumber++;
                if (currentLineNumber > maxTargetLine) {
                    break;
                }
                if (!sortedUniqueLines.contains(currentLineNumber)) {
                    continue;
                }

                boolean truncatedForSearch = line.getBytes(StandardCharsets.UTF_8).length > MAX_SEARCH_LINE_SCAN_BYTES;
                String preview = line.length() > MAX_SEARCH_PREVIEW_CHARS
                        ? line.substring(0, MAX_SEARCH_PREVIEW_CHARS) + "..."
                        : line;
                foundByLine.put(currentLineNumber, new LogSliceReader.LineMatchResult(
                        currentLineNumber,
                        truncatedForSearch,
                        preview
                ));

                if (foundByLine.size() >= sortedUniqueLines.size()) {
                    break;
                }
            }
        }

        List<LogSliceReader.LineMatchResult> ordered = new ArrayList<>(hitLines.size());
        for (Long lineNo : hitLines) {
            LogSliceReader.LineMatchResult item = foundByLine.get(lineNo);
            if (item != null) {
                ordered.add(item);
            }
        }
        return ordered;
    }

    private record ProgressState(
            long lastLineNumber,
            long lastLineStartOffset,
            String snapshotSize,
            String snapshotHash
    ) {}

    public record IndexStartResponse(
            boolean replaced,
            String target,
            boolean accepted,
            long maxLines,
            long fileSize,
            long snapshotSize,
            String snapshotHash,
            int snapshotHashBytes
    ) {}

    private static final class NamedDaemonThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger seq = new AtomicInteger(1);

        private NamedDaemonThreadFactory(String prefix) {
            this.prefix = prefix;
        }




        

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    }
}