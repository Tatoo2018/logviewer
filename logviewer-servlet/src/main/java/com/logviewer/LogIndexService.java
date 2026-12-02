package com.logviewer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
    private static final String KEY_INDEXED_LINES = "indexedLines";
    private static final String KEY_SNAPSHOT_SIZE = "snapshotSize";
    private static final String KEY_SNAPSHOT_HASH = "snapshotHash";

    private static final Path BASE_INDEX_DIR = Path.of("luceneworkdir", "lucene-index");

    private static final ConcurrentHashMap<String, Boolean> RUNNING_TARGETS = new ConcurrentHashMap<>();

    private static final ExecutorService INDEX_EXECUTOR = Executors.newFixedThreadPool(
            2,
            new NamedDaemonThreadFactory("logviewer-lucene-indexer")
    );

    private LogIndexService() {
    }

    /**
     * 指定行数までのインデックス作成・追記処理を非同期で開始する。
     */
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

    /**
     * 実際のLuceneインデックス作成・進捗更新ロジック。
     */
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

        // ファイル差し替えやサイズ縮小を検知したら破棄して先頭から作り直す
        if (progress.indexedLines() > 0L && isStaleProgress(progress, effectiveSnapshot, targetFile)) {
            LOGGER.info("[INDEX] stale progress detected, resetting index: target=" + targetId);
            deleteDirectoryContents(targetDir);
            Files.createDirectories(targetDir);
            progress = new ProgressState(0L, "", "");
        }

        long startAfterLine = progress.indexedLines();
        long currentLineNumber = 0L;
        long addedLines = 0L;

        Analyzer analyzer = new JapaneseAnalyzer();
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);

        try (Directory directory = FSDirectory.open(targetDir);
             IndexWriter writer = new IndexWriter(directory, config);
             BufferedReader reader = Files.newBufferedReader(targetFile, StandardCharsets.UTF_8)) {

            String line;
            while ((line = reader.readLine()) != null) {
                currentLineNumber++;
                if (currentLineNumber <= startAfterLine) {
                    continue;
                }
                if (addedLines >= maxLines) {
                    break;
                }

                Document doc = new Document();
                doc.add(new StoredField(FIELD_LINE, currentLineNumber));
                doc.add(new NumericDocValuesField(FIELD_LINE, currentLineNumber));
                doc.add(new TextField(FIELD_BODY, line, Field.Store.NO));
                writer.addDocument(doc);
                addedLines++;
            }

            if (addedLines > 0L) {
                writer.commit();
            }
        } finally {
            analyzer.close();
        }

        long newIndexedLines = startAfterLine + addedLines;
        saveProgress(progressFile, new ProgressState(
                newIndexedLines,
                effectiveSnapshot.fileSizeWhenMemorized() != null
                        ? String.valueOf(effectiveSnapshot.fileSizeWhenMemorized())
                        : String.valueOf(Files.size(targetFile)),
                effectiveSnapshot.hash() != null ? effectiveSnapshot.hash() : ""
        ));

        if (LOGGER.isLoggable(Level.INFO)) {
            LOGGER.info("[INDEX] finished: target=" + targetId
                    + ", addedLines=" + addedLines
                    + ", indexedLines=" + newIndexedLines);
        }
    }

    /**
     * 対象ターゲットのインデックスと進捗状態を破棄する。
     */
    public static void clearIndex(String targetId) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Path targetDir = resolveTargetIndexDir(targetId);
        if (Files.exists(targetDir)) {
            deleteDirectoryContents(targetDir);
            Files.deleteIfExists(targetDir);
        }
    }

    /**
     * 現在の処理済み行数を取得する（未作成時は 0）。
     */
    public static long getIndexedLines(String targetId) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        Path progressFile = resolveTargetIndexDir(targetId).resolve(PROGRESS_FILE_NAME);
        return loadProgress(progressFile).indexedLines();
    }

    /**
     * 同一ターゲットが現在インデックス作成中かどうかを確認する。
     */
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
            return new ProgressState(0L, "", "");
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(progressFile)) {
            props.load(in);
        }
        long indexedLines = 0L;
        String rawLines = props.getProperty(KEY_INDEXED_LINES, "0").trim();
        try {
            indexedLines = Math.max(0L, Long.parseLong(rawLines));
        } catch (NumberFormatException ignored) {
        }
        String snapSize = props.getProperty(KEY_SNAPSHOT_SIZE, "");
        String snapHash = props.getProperty(KEY_SNAPSHOT_HASH, "");
        return new ProgressState(indexedLines, snapSize, snapHash);
    }

    private static void saveProgress(Path progressFile, ProgressState state) throws IOException {
        Properties props = new Properties();
        props.setProperty(KEY_INDEXED_LINES, Long.toString(state.indexedLines()));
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

    /**
     * Luceneインデックスを検索し、指定開始行以降に一致した行番号（1始まり・昇順）を返す。
     *
     * @param targetId   対象ログID
     * @param queryText  検索キーワード・クエリ文字列
     * @param fromLine   この行番号以上の結果のみ返す（1以上）
     * @param maxMatches 最大取得件数（1以上）
     * @return ヒットした行番号のリスト
     */
    public static java.util.List<Long> searchLineNumbers(
            String targetId,
            String queryText,
            long fromLine,
            int maxMatches
    ) throws IOException {
        Objects.requireNonNull(targetId, "targetId must not be null");
        if (queryText == null || queryText.isBlank()) {
            return java.util.List.of();
        }
        long safeFromLine = Math.max(1L, fromLine);
        int safeMaxMatches = Math.max(1, maxMatches);

        Path targetDir = resolveTargetIndexDir(targetId);
        if (!Files.isDirectory(targetDir)) {
            return java.util.List.of();
        }

        try (Directory directory = FSDirectory.open(targetDir)) {
            if (!DirectoryReader.indexExists(directory)) {
                return java.util.List.of();
            }

            try (DirectoryReader reader = DirectoryReader.open(directory);
                 Analyzer analyzer = new JapaneseAnalyzer()) {
                IndexSearcher searcher = new IndexSearcher(reader);
                Query query = parseBodyQuery(analyzer, queryText);

                Sort lineSort = new Sort(new SortField(FIELD_LINE, SortField.Type.LONG, false));
                int fetchLimit = Math.min(10_000, Math.max(safeMaxMatches * 2, safeMaxMatches));
                TopDocs topDocs = searcher.search(query, fetchLimit, lineSort);

                java.util.List<Long> results = new java.util.ArrayList<>(safeMaxMatches);
                for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
                    Document doc = searcher.storedFields().document(scoreDoc.doc, java.util.Set.of(FIELD_LINE));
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
        } catch (org.apache.lucene.queryparser.classic.ParseException e) {
            try {
                return parser.parse(QueryParser.escape(queryText));
            } catch (ParseException ex) {
                return new TermQuery(new org.apache.lucene.index.Term(FIELD_BODY, queryText));
            }
        }
    }

    private static final int MAX_SEARCH_PREVIEW_CHARS = 300;
    private static final int MAX_SEARCH_LINE_SCAN_BYTES = 1024 * 1024;

    /**
     * Luceneインデックスを検索し、該当行のプレビュー（LineMatchResult）一覧を返す。
     */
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

        // 重複排除して昇順ソート
        java.util.TreeSet<Long> sortedUniqueLines = new java.util.TreeSet<>(hitLines);
        long maxTargetLine = sortedUniqueLines.last();

        Map<Long, LogSliceReader.LineMatchResult> foundByLine = new LinkedHashMap<>();
        long currentLineNumber = 0L;

        try (BufferedReader reader = Files.newBufferedReader(targetFile, StandardCharsets.UTF_8)) {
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

        // 元の hitLines の順序を保って返却
        List<LogSliceReader.LineMatchResult> ordered = new ArrayList<>(hitLines.size());
        for (Long lineNo : hitLines) {
            LogSliceReader.LineMatchResult item = foundByLine.get(lineNo);
            if (item != null) {
                ordered.add(item);
            }
        }
        return ordered;
    }

    private record ProgressState(long indexedLines, String snapshotSize, String snapshotHash) {}

    /**
     * 非同期インデックス開始リクエストに対してクライアントへ返す単純な結果。
     */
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