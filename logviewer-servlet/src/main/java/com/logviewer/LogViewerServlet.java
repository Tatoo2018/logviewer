package com.logviewer;

import com.logviewer.LogSliceReader.InitOrigin;
import com.logviewer.LogSliceReader.InvalidLineLookupException;
import com.logviewer.LogSliceReader.LogSlice;
import com.logviewer.LogSliceReader.SliceResponseData;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@WebServlet("/api/log")
public class LogViewerServlet extends HttpServlet {

    public static final String PARAM_LOG_TARGETS = "logviewer.targets";
    public static final long ONE_MB = 1024L * 1024L;
    public static final long DEFAULT_CHUNK_BYTES = ONE_MB;
    public static final long MIN_CHUNK_BYTES = 1L;
    public static final long MAX_CHUNK_BYTES = 2L * ONE_MB;

    private static volatile Map<String, Path> configuredTargets = Collections.emptyMap();
    private volatile Map<String, Path> logTargets = Collections.emptyMap();

    public LogViewerServlet() {
    }

    public LogViewerServlet(Map<String, Path> targets) {
        this.logTargets = copyTargets(targets);
    }

    public static void setConfiguredTargets(Map<String, Path> targets) {
        configuredTargets = copyTargets(targets);
    }

    public static void clearConfiguredTargets() {
        configuredTargets = Collections.emptyMap();
    }

    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        if (!this.logTargets.isEmpty()) {
            return;
        }

        String rawInitParam = (config != null) ? config.getInitParameter(PARAM_LOG_TARGETS) : null;
        if (rawInitParam != null && !rawInitParam.isBlank()) {
            this.logTargets = parseTargets(rawInitParam);
            return;
        }

        if (!configuredTargets.isEmpty()) {
            this.logTargets = configuredTargets;
            return;
        }

        this.logTargets = Collections.emptyMap();
    }

    public static Map<String, Path> parseTargets(String rawTargets) {
        if (rawTargets == null || rawTargets.isBlank()) {
            return Collections.emptyMap();
        }
        LinkedHashMap<String, Path> resolved = new LinkedHashMap<>();
        for (String entry : rawTargets.split("[,;]")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int sepIdx = trimmed.indexOf('=');
            if (sepIdx < 0) {
                sepIdx = trimmed.indexOf(':');
            }
            if (sepIdx <= 0 || sepIdx >= trimmed.length() - 1) {
                throw new IllegalArgumentException(
                        "Invalid target entry (expected id=path): " + trimmed
                );
            }
            String id = trimmed.substring(0, sepIdx).trim();
            String pathStr = trimmed.substring(sepIdx + 1).trim();
            if (id.isEmpty() || pathStr.isEmpty()) {
                throw new IllegalArgumentException(
                        "Empty target id or path: " + trimmed
                );
            }
            resolved.put(id, Path.of(pathStr));
        }
        return Collections.unmodifiableMap(resolved);
    }

    private static Map<String, Path> copyTargets(Map<String, Path> targets) {
        if (targets == null || targets.isEmpty()) {
            return Collections.emptyMap();
        }
        LinkedHashMap<String, Path> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Path> entry : targets.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                copy.put(entry.getKey().trim(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    public enum RequestMode {
        LIST,      // 監視対象一覧
        INIT,      // 初期化
        PREV,      // 前方読み込み
        NEXT,      // 後方読み込み
        SEEK,      // 指定オフセット範囲読み込み
        SEEK_LINE, // 指定開始行からの範囲読み込み
        SIZE       // サイズ監視
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("application/json; charset=UTF-8");

        try {
            RequestMode mode = resolveMode(req);
            if (mode == null) {
                throw new IllegalArgumentException("Invalid mode. Use list, init, prev, next, seek, seekLine, or size");
            }

            switch (mode) {
                case LIST -> handleListMode(resp);
                case INIT -> handleInitMode(req, resp);
                case PREV -> handlePrevMode(req, resp);
                case NEXT -> handleNextMode(req, resp);
                case SEEK -> handleSeekMode(req, resp);
                case SEEK_LINE -> handleSeekLineMode(req, resp);
                case SIZE -> handleSizeMode(req, resp);
            }
        } catch (IllegalArgumentException e) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            resp.getWriter().write("{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
        }
    }

    private void handleListMode(HttpServletResponse resp) throws IOException {
        resp.getWriter().write(buildTargetListJson(this.logTargets));
    }

    private void handleInitMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        InitOrigin origin = InitOrigin.fromString(req.getParameter("origin"));
        long chunkBytes = resolveChunkBytes(req.getParameter("chunkBytes"));

        long fileSize = Files.size(targetFile);
        FileSnapshot snapshot = FileSnapshot.capture(targetFile);
        try {
            LogSlice slice = LogSliceReader.initSlice(targetFile, targetId, snapshot, origin, chunkBytes);
            resp.getWriter().write(toSliceJson(new SliceResponseData(slice, snapshot), fileSize));
        } catch (InvalidLineLookupException e) {
            LineCashManager.clearCacheForKey(targetId);
            writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, snapshot);
        }
    }

    private void handlePrevMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        long chunkBytes = resolveChunkBytes(req.getParameter("chunkBytes"));
        long rewindBeforeOffset = parseStrictLong(req.getParameter("endOffset"), "endOffset");
        if (rewindBeforeOffset < 0L) {
            throw new IllegalArgumentException("endOffset must be >= 0");
        }
        FileSnapshot memorizedSnapshot = parseMemorizedSnapshot(req);

        long fileSize = Files.size(targetFile);
        if (handleIfFileReplaced(resp, targetId, targetFile, fileSize, memorizedSnapshot)) {
            return;
        }

        FileSnapshot snapshot = memorizedSnapshot.withRefreshedHead(targetFile);

        try {
            LogSlice slice = LogSliceReader.readPrevSlice(
                    targetFile, targetId, snapshot, rewindBeforeOffset, chunkBytes);
            resp.getWriter().write(toSliceJson(new SliceResponseData(slice, snapshot), fileSize));
        } catch (InvalidLineLookupException e) {
            LineCashManager.clearCacheForKey(targetId);
            FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
            writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, freshSnapshot);
        }
    }

    private void handleNextMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        long chunkBytes = resolveChunkBytes(req.getParameter("chunkBytes"));
        long startPos = parseStrictLong(req.getParameter("startOffset"), "startOffset");
        if (startPos < 0L) {
            throw new IllegalArgumentException("startOffset must be >= 0");
        }
        FileSnapshot memorizedSnapshot = parseMemorizedSnapshot(req);

        long fileSize = Files.size(targetFile);
        if (handleIfFileReplaced(resp, targetId, targetFile, fileSize, memorizedSnapshot)) {
            return;
        }

        FileSnapshot snapshot = memorizedSnapshot.withRefreshedHead(targetFile);

        try {
            LogSlice slice = LogSliceReader.readNextSlice(
                    targetFile, targetId, snapshot, startPos, chunkBytes);
            resp.getWriter().write(toSliceJson(new SliceResponseData(slice, snapshot), fileSize));
        } catch (InvalidLineLookupException e) {
            LineCashManager.clearCacheForKey(targetId);
            FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
            writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, freshSnapshot);
        }
    }

    private void handleSeekMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        long chunkBytes = resolveChunkBytes(req.getParameter("chunkBytes"));
        long startPos = Math.max(0L, parseLongOrDefault(req.getParameter("startOffset"), 0L));
        FileSnapshot memorizedSnapshot = parseMemorizedSnapshot(req);

        long fileSize = Files.size(targetFile);
        if (handleIfFileReplaced(resp, targetId, targetFile, fileSize, memorizedSnapshot)) {
            return;
        }

        FileSnapshot snapshot = memorizedSnapshot.withRefreshedHead(targetFile);

        try {
            LogSlice slice = LogSliceReader.seekSlice(
                    targetFile, targetId, snapshot, startPos, chunkBytes);
            resp.getWriter().write(toSliceJson(new SliceResponseData(slice, snapshot), fileSize));
        } catch (InvalidLineLookupException e) {
            LineCashManager.clearCacheForKey(targetId);
            FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
            writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, freshSnapshot);
        }
    }

    private void handleSeekLineMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        long chunkBytes = resolveChunkBytes(req.getParameter("chunkBytes"));
        long targetLine = parseLongOrDefault(req.getParameter("startLine"), -1L);
        FileSnapshot memorizedSnapshot = parseMemorizedSnapshot(req);

        long fileSize = Files.size(targetFile);
        if (handleIfFileReplaced(resp, targetId, targetFile, fileSize, memorizedSnapshot)) {
            return;
        }

        FileSnapshot snapshot = memorizedSnapshot.withRefreshedHead(targetFile);

        try {
            LogSlice slice = LogSliceReader.seekLineSlice(
                    targetFile, targetId, snapshot, targetLine, chunkBytes);
            resp.getWriter().write(toSliceJson(new SliceResponseData(slice, snapshot), fileSize));
        } catch (InvalidLineLookupException e) {
            try {
                LogSlice fallbackSlice = LogSliceReader.seekSlice(
                        targetFile, targetId, snapshot, fileSize, chunkBytes);
                resp.getWriter().write(toSliceJson(new SliceResponseData(fallbackSlice, snapshot), fileSize));
            } catch (InvalidLineLookupException seekErr) {
                LineCashManager.clearCacheForKey(targetId);
                FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
                writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, freshSnapshot);
            }
        }
    }

    private void handleSizeMode(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String targetId = requireTargetId(req);
        Path targetFile = requireRegularFile(targetId);

        FileSnapshot memorizedSnapshot = parseMemorizedSnapshot(req);

        long fileSize = Files.size(targetFile);
        if (handleIfFileReplaced(resp, targetId, targetFile, fileSize, memorizedSnapshot)) {
            return;
        }

        FileSnapshot snapshot = memorizedSnapshot.withRefreshedHead(targetFile);
        try {
            long totalLines = resolveTotalLinesForPolling(targetId, targetFile, snapshot, fileSize);
            resp.getWriter().write(buildSizeJson(targetId, fileSize, snapshot, totalLines));
        } catch (InvalidLineLookupException e) {
            LineCashManager.clearCacheForKey(targetId);
            FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
            writeReplacedResponse(resp, targetId, "line_lookup_failed", fileSize, freshSnapshot);
        }
    }

    private static long resolveTotalLinesForPolling(
            String targetId,
            Path targetFile,
            FileSnapshot snapshot,
            long fileSize
    ) throws IOException {
        if (fileSize <= 0L) {
            return 0L;
        }
        try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
            long lines = LineCashManager.getTotalLineCount(targetId, snapshot, channel, fileSize);
            if (lines < 0L) {
                throw new InvalidLineLookupException("Failed to resolve total lines for: " + targetId);
            }
            return lines;
        }
    }

    static String buildSizeJson(
            String targetId,
            long currentFileSize,
            FileSnapshot snapshot,
            long totalLines
    ) {
        FileSnapshot snap = (snapshot != null) ? snapshot : FileSnapshot.empty();
        String snapHash = (snap.hash() != null) ? snap.hash() : "";
        int snapBytes = (snap.byteLengthWhenMemorized() != null) ? snap.byteLengthWhenMemorized() : 0;
        long snapSize = (snap.fileSizeWhenMemorized() != null) ? snap.fileSizeWhenMemorized() : 0L;
        return "{"
                + "\"replaced\":false,"
                + "\"target\":\"" + escapeJson(targetId) + "\","
                + "\"exists\":true,"
                + "\"fileSize\":" + currentFileSize + ","
                + "\"totalLines\":" + totalLines + ","
                + "\"snapshotSize\":" + snapSize + ","
                + "\"snapshotHash\":\"" + escapeJson(snapHash) + "\","
                + "\"snapshotHashBytes\":" + snapBytes
                + "}";
    }

    private String requireTargetId(HttpServletRequest req) {
        String targetId = resolveTargetId(req.getParameter("target"), this.logTargets);
        if (targetId == null) {
            throw new IllegalArgumentException("Unknown target");
        }
        return targetId;
    }

    private Path requireRegularFile(String targetId) {
        Path targetFile = this.logTargets.get(targetId);
        if (targetFile == null || !Files.isRegularFile(targetFile)) {
            throw new IllegalArgumentException("File not found: " + targetId);
        }
        return targetFile;
    }

    private static RequestMode resolveMode(HttpServletRequest req) {
        String listParam = req.getParameter("list");
        if ("1".equals(listParam) || "true".equalsIgnoreCase(listParam)) {
            return RequestMode.LIST;
        }
        return resolveMode(req.getParameter("mode"));
    }

    public static String resolveTargetId(String requestedTarget, Map<String, Path> targets) {
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        String targetId;
        if (requestedTarget == null || requestedTarget.isBlank()) {
            targetId = targets.keySet().stream().findFirst().orElse(null);
        } else {
            targetId = requestedTarget.trim();
        }
        if (targetId == null || !targets.containsKey(targetId)) {
            return null;
        }
        return targetId;
    }

    public static RequestMode resolveMode(String rawMode) {
        if (rawMode == null) {
            return null;
        }
        String normalized = rawMode.trim().toLowerCase();
        return switch (normalized) {
            case "list" -> RequestMode.LIST;
            case "init" -> RequestMode.INIT;
            case "prev" -> RequestMode.PREV;
            case "next" -> RequestMode.NEXT;
            case "seek" -> RequestMode.SEEK;
            case "seekline" -> RequestMode.SEEK_LINE;
            case "size" -> RequestMode.SIZE;
            default -> null;
        };
    }

    public static long resolveChunkBytesLong(long parsed) {
        return Math.max(MIN_CHUNK_BYTES, Math.min(parsed, MAX_CHUNK_BYTES));
    }

    private static long resolveChunkBytes(String raw) {
        long parsed = parseLongOrDefault(raw, DEFAULT_CHUNK_BYTES);
        return resolveChunkBytesLong(parsed);
    }

    private static long parseStrictLong(String raw, String paramName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Missing parameter: " + paramName);
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid long parameter: " + paramName, e);
        }
    }

    private static long parseLongOrDefault(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static FileSnapshot parseMemorizedSnapshot(HttpServletRequest req) {
        Long fileSizeWhenMemorized = parseLongOrNull(req.getParameter("snapshotSize"));
        String rawSnapshotHash = req.getParameter("snapshotHash");
        String hash = (rawSnapshotHash != null && !rawSnapshotHash.isBlank())
                ? rawSnapshotHash.trim()
                : null;
        Integer byteLengthWhenMemorized = parseIntOrNull(req.getParameter("snapshotHashBytes"));
        return FileSnapshot.from(fileSizeWhenMemorized, hash, byteLengthWhenMemorized);
    }

    private static boolean handleIfFileReplaced(
            HttpServletResponse resp,
            String targetId,
            Path targetFile,
            long currentFileSize,
            FileSnapshot memorizedSnapshot
    ) throws IOException {
        if (memorizedSnapshot == null || !memorizedSnapshot.isReplaced(targetFile)) {
            return false;
        }
        LineCashManager.clearCacheForKey(targetId);
        FileSnapshot freshSnapshot = FileSnapshot.capture(targetFile);
        writeReplacedResponse(resp, targetId, "file_replaced", currentFileSize, freshSnapshot);
        return true;
    }

    private static void writeReplacedResponse(
            HttpServletResponse resp,
            String targetId,
            String reason,
            long currentFileSize,
            FileSnapshot freshSnapshot
    ) throws IOException {
        resp.setStatus(HttpServletResponse.SC_CONFLICT);
        resp.getWriter().write(buildReplacedJson(targetId, reason, currentFileSize, freshSnapshot));
    }

    static String buildReplacedJson(
            String targetId,
            String reason,
            long currentFileSize,
            FileSnapshot freshSnapshot
    ) {
        FileSnapshot snap = (freshSnapshot != null) ? freshSnapshot : FileSnapshot.empty();
        String snapHash = (snap.hash() != null) ? snap.hash() : "";
        int snapBytes = (snap.byteLengthWhenMemorized() != null) ? snap.byteLengthWhenMemorized() : 0;
        long snapSize = (snap.fileSizeWhenMemorized() != null) ? snap.fileSizeWhenMemorized() : 0L;
        return "{"
                + "\"replaced\":true,"
                + "\"reason\":\"" + escapeJson(reason) + "\","
                + "\"target\":\"" + escapeJson(targetId) + "\","
                + "\"fileSize\":" + currentFileSize + ","
                + "\"snapshotSize\":" + snapSize + ","
                + "\"snapshotHash\":\"" + escapeJson(snapHash) + "\","
                + "\"snapshotHashBytes\":" + snapBytes
                + "}";
    }

    private static String buildTargetListJson(Map<String, Path> targets) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"targets\":[");
        boolean first = true;
        for (Map.Entry<String, Path> entry : targets.entrySet()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            String id = entry.getKey();
            Path path = entry.getValue();
            boolean exists = Files.isRegularFile(path);
            long size = 0L;
            if (exists) {
                size = Files.size(path);
            }
            sb.append("{")
                    .append("\"id\":\"").append(escapeJson(id)).append("\",")
                    .append("\"label\":\"").append(escapeJson(id)).append("\",")
                    .append("\"exists\":").append(exists).append(",")
                    .append("\"sizeBytes\":").append(size)
                    .append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String toSliceJson(SliceResponseData data, long currentFileSize) {
        LogSlice slice = data.slice();
        FileSnapshot snap = (data.snapshot() != null) ? data.snapshot() : FileSnapshot.empty();
        String snapHash = (snap.hash() != null) ? snap.hash() : "";
        int snapBytes = (snap.byteLengthWhenMemorized() != null) ? snap.byteLengthWhenMemorized() : 0;
        long snapSize = (snap.fileSizeWhenMemorized() != null) ? snap.fileSizeWhenMemorized() : 0L;
        return "{"
                + "\"replaced\":false,"
                + "\"content\":\"" + escapeJson(slice.content()) + "\","
                + "\"startOffset\":" + slice.startOffset() + ","
                + "\"endOffset\":" + slice.endOffset() + ","
                + "\"startLineNumber\":" + slice.startLineNumber() + ","
                + "\"fileSize\":" + currentFileSize + ","
                + "\"snapshotSize\":" + snapSize + ","
                + "\"snapshotHash\":\"" + escapeJson(snapHash) + "\","
                + "\"snapshotHashBytes\":" + snapBytes
                + "}";
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}