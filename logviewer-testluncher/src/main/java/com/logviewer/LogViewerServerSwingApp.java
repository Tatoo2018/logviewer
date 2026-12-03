package com.logviewer;

import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.table.DefaultTableModel;
import org.apache.catalina.Context;
import org.apache.catalina.servlets.DefaultServlet;
import org.apache.catalina.startup.Tomcat;

public class LogViewerServerSwingApp extends JFrame {

    private static final String INDEX_HTML_RESOURCE = "/com/logviewer/webapp/index.html";
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final long TARGET_THREE_MB = 3L * 1024L * 1024L;
    private static final int NORMAL_INITIAL_LINES = 400;
    private static final int APPEND_TEST_TOTAL_BYTES = 1024 * 1024; // 1MB分をゆっくり追記
    private static final long SLOW_APPEND_PERIOD_MS = 120L; // 1バイト追記間隔(ms)
    private static final Path TOMCAT_WORK_BASE_DIR = Path.of("tomcatworkdirbytestluncher");

    private final JTextField portField = new JTextField("8080", 8);
    private final JTextField targetIdField = new JTextField("", 12);
    private final JTextField targetPathField = new JTextField("", 28);
    private final JButton browseBtn = new JButton("ファイル選択...");
    private final JButton addTargetBtn = new JButton("追加");
    private final JButton removeTargetBtn = new JButton("選択削除");
    private final JButton createSampleLogsBtn = new JButton("テスト用ログ作成");
    private final JButton appendTestBtn = new JButton("追記テスト");
    private final JButton stopAppendBtn = new JButton("追記ストップ");
    private final JButton resetAppendBtn = new JButton("追記リセット");

    private final DefaultTableModel targetTableModel = new DefaultTableModel(
            new Object[]{"ID", "ファイルパス"}, 0
    ) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable targetTable = new JTable(targetTableModel);

    private final JButton startBtn = new JButton("サーバ起動");
    private final JButton stopBtn = new JButton("サーバ停止");
    private final JButton openBrowserBtn = new JButton("ブラウザで開く");
    private final JLabel statusLabel = new JLabel("停止中");
    private final JTextArea logArea = new JTextArea(10, 60);

    private final ScheduledExecutorService appendExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sample4-slow-append");
        t.setDaemon(true);
        return t;
    });

    private Tomcat tomcat;
    private Path currentDocBase;
    private Path currentTomcatBaseDir;
    private int runningPort = -1;
    private Path sample4Path;
    private byte[] appendSourceBytes;
    private final AtomicInteger appendedByteCount = new AtomicInteger(0);
    private ScheduledFuture<?> appendFuture;

    public LogViewerServerSwingApp() {
        super("Log Viewer Server Control (Test)");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout(8, 8));

        buildUi();
        bindEvents();
        updateAppendButtonsState();

        pack();
        setMinimumSize(new Dimension(820, 540));
        setLocationRelativeTo(null);
    }

    private void buildUi() {
        JPanel topPanel = new JPanel(new BorderLayout(6, 6));
        topPanel.setBorder(BorderFactory.createEmptyBorder(10, 10, 0, 10));

        JPanel serverRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        serverRow.add(new JLabel("ポート:"));
        serverRow.add(portField);
        serverRow.add(startBtn);
        serverRow.add(stopBtn);
        serverRow.add(openBrowserBtn);
        serverRow.add(new JLabel("状態:"));
        serverRow.add(statusLabel);

        stopBtn.setEnabled(false);
        openBrowserBtn.setEnabled(false);

        JPanel targetInputRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        targetInputRow.add(new JLabel("ID:"));
        targetInputRow.add(targetIdField);
        targetInputRow.add(new JLabel("パス:"));
        targetInputRow.add(targetPathField);
        targetInputRow.add(browseBtn);
        targetInputRow.add(addTargetBtn);
        targetInputRow.add(removeTargetBtn);

        JPanel sampleActionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        sampleActionRow.add(createSampleLogsBtn);
        sampleActionRow.add(appendTestBtn);
        sampleActionRow.add(stopAppendBtn);
        sampleActionRow.add(resetAppendBtn);

        JPanel northStack = new JPanel(new BorderLayout(4, 4));
        northStack.add(targetInputRow, BorderLayout.NORTH);
        northStack.add(sampleActionRow, BorderLayout.CENTER);

        topPanel.add(serverRow, BorderLayout.NORTH);
        topPanel.add(northStack, BorderLayout.CENTER);
        add(topPanel, BorderLayout.NORTH);

        JPanel centerPanel = new JPanel(new BorderLayout(6, 6));
        centerPanel.setBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10));
        targetTable.setFillsViewportHeight(true);
        JScrollPane tableScroll = new JScrollPane(targetTable);
        tableScroll.setPreferredSize(new Dimension(780, 160));
        tableScroll.setBorder(BorderFactory.createTitledBorder("監視対象一覧（起動時にサーブレットへ反映）"));

        logArea.setEditable(false);
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(BorderFactory.createTitledBorder("サーバログ"));

        centerPanel.add(tableScroll, BorderLayout.NORTH);
        centerPanel.add(logScroll, BorderLayout.CENTER);
        add(centerPanel, BorderLayout.CENTER);
    }

    private void bindEvents() {
        browseBtn.addActionListener(e -> chooseFile());
        addTargetBtn.addActionListener(e -> addTargetFromInput());
        removeTargetBtn.addActionListener(e -> removeSelectedTarget());
        createSampleLogsBtn.addActionListener(e -> createSampleTempLogs());
        appendTestBtn.addActionListener(e -> startSlowAppendToSample4());
        stopAppendBtn.addActionListener(e -> stopSlowAppend("追記ストップしました"));
        resetAppendBtn.addActionListener(e -> resetSample4());
        startBtn.addActionListener(e -> startTomcatAsync());
        stopBtn.addActionListener(e -> stopTomcatAsync());
        openBrowserBtn.addActionListener(e -> openInBrowser());

        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                stopAppendQuietly();
                stopTomcatQuietly();
                appendExecutor.shutdownNow();
            }
        });
    }

    private void updateAppendButtonsState() {
        boolean isAppending = appendFuture != null && !appendFuture.isDone();
        appendTestBtn.setEnabled(!isAppending);
        stopAppendBtn.setEnabled(isAppending);
        resetAppendBtn.setEnabled(sample4Path != null || isAppending);
    }

    private void createSampleTempLogs() {
        stopAppendQuietly();
        appendedByteCount.set(0);
        appendSourceBytes = null;

        try {
            // 1. 末尾が半端なバイトで終わっている約3MBファイル
            Path trailingBrokenFile = Files.createTempFile("logviewer-trailing-broken-", ".log");
            byte[] trailingBrokenBytes = buildTrailingBrokenBytes("sample1", TARGET_THREE_MB);
            Files.write(trailingBrokenFile, trailingBrokenBytes);
            upsertTargetRow("sample1", trailingBrokenFile.toAbsolutePath().toString());
            appendLog("作成[末尾半端 3MB]: sample1 -> " + trailingBrokenFile.toAbsolutePath() + " (" + trailingBrokenBytes.length + " bytes)");

            // 2. 途中に半端なバイトが入っているファイル
            Path midBrokenFile = Files.createTempFile("logviewer-mid-broken-", ".log");
            byte[] midBrokenBytes = buildMidBrokenBytes("sample2", 250);
            Files.write(midBrokenFile, midBrokenBytes);
            upsertTargetRow("sample2", midBrokenFile.toAbsolutePath().toString());
            appendLog("作成[途中半端]: sample2 -> " + midBrokenFile.toAbsolutePath() + " (" + midBrokenBytes.length + " bytes)");

            // 3. 先頭が半端なバイトで始まっている約3MBファイル
            Path leadingBrokenFile = Files.createTempFile("logviewer-leading-broken-", ".log");
            byte[] leadingBrokenBytes = buildLeadingBrokenBytes("sample3", TARGET_THREE_MB);
            Files.write(leadingBrokenFile, leadingBrokenBytes);
            upsertTargetRow("sample3", leadingBrokenFile.toAbsolutePath().toString());
            appendLog("作成[先頭半端 3MB]: sample3 -> " + leadingBrokenFile.toAbsolutePath() + " (" + leadingBrokenBytes.length + " bytes)");

            // 4. 普通のログファイル
            Path normalFile = Files.createTempFile("logviewer-normal-", ".log");
            byte[] normalBytes = buildNormalLogBytes("sample4", NORMAL_INITIAL_LINES);
            Files.write(normalFile, normalBytes);
            sample4Path = normalFile;
            upsertTargetRow("sample4", normalFile.toAbsolutePath().toString());
            appendLog("作成[通常ログ]: sample4 -> " + normalFile.toAbsolutePath() + " (" + normalBytes.length + " bytes)");
        } catch (IOException ex) {
            appendLog("テスト用ログ作成エラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(
                    this,
                    "テスト用ログファイルの作成に失敗しました:\n" + ex.getMessage(),
                    "作成エラー",
                    JOptionPane.ERROR_MESSAGE
            );
        } finally {
            updateAppendButtonsState();
        }
    }

    private Path ensureSample4Exists() throws IOException {
        Path tablePath = findTargetPathById("sample4");
        if (tablePath != null) {
            sample4Path = tablePath;
        }
        if (sample4Path == null || !Files.exists(sample4Path)) {
            Path created = Files.createTempFile("logviewer-normal-", ".log");
            byte[] normalBytes = buildNormalLogBytes("sample4", NORMAL_INITIAL_LINES);
            Files.write(created, normalBytes);
            sample4Path = created;
            upsertTargetRow("sample4", created.toAbsolutePath().toString());
            appendLog("sample4 を新規作成しました: " + created.toAbsolutePath() + " (" + normalBytes.length + " bytes)");
        }
        return sample4Path;
    }

    private void startSlowAppendToSample4() {
        if (appendFuture != null && !appendFuture.isDone()) {
            return;
        }
        try {
            Path targetFile = ensureSample4Exists();
            if (appendSourceBytes == null) {
                appendSourceBytes = buildAppendPayloadBytes("sample4", APPEND_TEST_TOTAL_BYTES);
                appendedByteCount.set(0);
            }
            if (appendedByteCount.get() >= appendSourceBytes.length) {
                appendLog("sample4 への追記テストデータはすでに上限 (" + appendSourceBytes.length + " bytes) まで書き込まれています。リセットしてから再実行してください。");
                updateAppendButtonsState();
                return;
            }

            appendFuture = appendExecutor.scheduleAtFixedRate(() -> {
                int idx = appendedByteCount.get();
                if (idx >= appendSourceBytes.length) {
                    finishAppendTask("sample4 への1バイトずつ追記テスト完了 (" + appendSourceBytes.length + " bytes)");
                    return;
                }
                try {
                    Files.write(
                            targetFile,
                            new byte[]{appendSourceBytes[idx]},
                            StandardOpenOption.WRITE,
                            StandardOpenOption.APPEND
                    );
                    int next = appendedByteCount.incrementAndGet();
                    if (next % 100 == 0 || next == appendSourceBytes.length) {
                        appendLog("sample4 追記中: +" + next + " / " + appendSourceBytes.length + " bytes");
                    }
                } catch (IOException ex) {
                    finishAppendTask("sample4 追記エラー: " + ex.getMessage());
                }
            }, 0L, SLOW_APPEND_PERIOD_MS, TimeUnit.MILLISECONDS);

            appendLog("sample4 への1バイトずつゆっくり追記を開始 (" + SLOW_APPEND_PERIOD_MS + "ms/byte)");
            updateAppendButtonsState();
        } catch (IOException ex) {
            appendLog("追記テスト開始エラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(
                    this,
                    "追記テストの開始に失敗しました:\n" + ex.getMessage(),
                    "追記エラー",
                    JOptionPane.ERROR_MESSAGE
            );
        }
    }

    private void finishAppendTask(String message) {
        ScheduledFuture<?> current = appendFuture;
        appendFuture = null;
        if (current != null) {
            current.cancel(false);
        }
        appendLog(message);
        SwingUtilities.invokeLater(this::updateAppendButtonsState);
    }

    private void stopSlowAppend(String logMessage) {
        stopAppendQuietly();
        appendLog(logMessage + " (累計追記: " + appendedByteCount.get() + " bytes)");
        updateAppendButtonsState();
    }

    private void resetSample4() {
        stopAppendQuietly();
        appendedByteCount.set(0);
        appendSourceBytes = null;

        try {
            Path targetFile = ensureSample4Exists();
            byte[] normalBytes = buildNormalLogBytes("sample4", NORMAL_INITIAL_LINES);
            Files.write(targetFile, normalBytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            appendLog("sample4 を初期状態 (" + normalBytes.length + " bytes / " + NORMAL_INITIAL_LINES + "行) にリセットしました");
        } catch (IOException ex) {
            appendLog("sample4 リセットエラー: " + ex.getMessage());
            JOptionPane.showMessageDialog(
                    this,
                    "sample4 のリセットに失敗しました:\n" + ex.getMessage(),
                    "リセットエラー",
                    JOptionPane.ERROR_MESSAGE
            );
        } finally {
            updateAppendButtonsState();
        }
    }

    private void stopAppendQuietly() {
        ScheduledFuture<?> current = appendFuture;
        appendFuture = null;
        if (current != null) {
            current.cancel(true);
        }
    }

    private Path findTargetPathById(String targetId) {
        for (int row = 0; row < targetTableModel.getRowCount(); row++) {
            if (targetId.equals(String.valueOf(targetTableModel.getValueAt(row, 0)).trim())) {
                String p = String.valueOf(targetTableModel.getValueAt(row, 1)).trim();
                if (!p.isEmpty()) {
                    return Path.of(p);
                }
            }
        }
        return null;
    }

    private static byte[] buildAppendPayloadBytes(String targetId, int exactBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(exactBytes);
        LocalDateTime base = LocalDateTime.now();
        long lineNo = NORMAL_INITIAL_LINES + 1L;
        while (out.size() < exactBytes) {
            byte[] line = formatLogLine(targetId, lineNo++, base, "ゆっくり追記テスト").getBytes(StandardCharsets.UTF_8);
            int remaining = exactBytes - out.size();
            if (line.length <= remaining) {
                out.write(line, 0, line.length);
            } else {
                out.write(line, 0, remaining);
            }
        }
        return out.toByteArray();
    }

    private static byte[] buildTrailingBrokenBytes(String targetId, long approxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LocalDateTime base = LocalDateTime.now().minusMinutes(10);
        long lineNo = 1L;
        long reserveTail = 2L;

        while (out.size() < approxBytes - reserveTail) {
            byte[] line = formatLogLine(targetId, lineNo++, base, "正常行").getBytes(StandardCharsets.UTF_8);
            if (out.size() + line.length > approxBytes - reserveTail) {
                break;
            }
            out.write(line);
        }
        // 「漢」(E6 BC A2) の先頭2バイトだけ末尾に付与
        out.write(new byte[]{(byte) 0xE6, (byte) 0xBC});
        return out.toByteArray();
    }

    private static byte[] buildMidBrokenBytes(String targetId, int lines) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LocalDateTime base = LocalDateTime.now().minusMinutes(5);

        for (int i = 1; i <= lines; i++) {
            if (i % 45 == 0) {
                out.write(formatLogPrefix(targetId, i, base).getBytes(StandardCharsets.UTF_8));
                out.write(new byte[]{(byte) 0xE3, (byte) 0x81}); // 途中半端なUTF-8バイト列
                out.write(" 途中半端バイト混入 ".getBytes(StandardCharsets.UTF_8));
                out.write(new byte[]{(byte) 0x80}); // 孤立した継続バイト
                out.write('\n');
            } else {
                out.write(formatLogLine(targetId, i, base, "通常ログ").getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toByteArray();
    }

    private static byte[] buildLeadingBrokenBytes(String targetId, long approxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 先頭に半端なバイト列（継続バイトと不完全マルチバイト）を配置
        out.write(new byte[]{(byte) 0x80, (byte) 0xE6, (byte) 0xBC});

        LocalDateTime base = LocalDateTime.now().minusMinutes(10);
        long lineNo = 1L;
        while (out.size() < approxBytes) {
            byte[] line = formatLogLine(targetId, lineNo++, base, "先頭半端テスト").getBytes(StandardCharsets.UTF_8);
            if (out.size() + line.length > approxBytes) {
                break;
            }
            out.write(line);
        }
        return out.toByteArray();
    }

    private static byte[] buildNormalLogBytes(String targetId, int lines) {
        StringBuilder sb = new StringBuilder();
        LocalDateTime base = LocalDateTime.now().minusMinutes(5);
        for (int i = 1; i <= lines; i++) {
            sb.append(formatLogLine(targetId, i, base, "正常ログ"));
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String formatLogPrefix(String targetId, long lineNo, LocalDateTime base) {
        String[] levels = {"INFO", "WARN", "ERROR"};
        String ts = base.plusSeconds(lineNo).format(TS_FORMAT);
        String level = levels[(int) ((lineNo - 1) % levels.length)];
        return "[" + ts + "] #" + String.format("%06d", lineNo) + " [" + level + "] (" + targetId + ") ";
    }

    private static String formatLogLine(String targetId, long lineNo, LocalDateTime base, String note) {
        return formatLogPrefix(targetId, lineNo, base) + note + " 行=" + lineNo + "\n";
    }

    private void upsertTargetRow(String id, String path) {
        for (int row = 0; row < targetTableModel.getRowCount(); row++) {
            if (id.equals(targetTableModel.getValueAt(row, 0))) {
                targetTableModel.setValueAt(path, row, 1);
                return;
            }
        }
        targetTableModel.addRow(new Object[]{id, path});
    }

    private void chooseFile() {
        JFileChooser chooser = new JFileChooser();
        String current = targetPathField.getText().trim();
        if (!current.isEmpty()) {
            File f = new File(current);
            chooser.setCurrentDirectory(f.isDirectory() ? f : f.getParentFile());
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            File selected = chooser.getSelectedFile();
            targetPathField.setText(selected.getAbsolutePath());
            if (targetIdField.getText().trim().isEmpty()) {
                targetIdField.setText(selected.getName());
            }
        }
    }

    private void addTargetFromInput() {
        String id = targetIdField.getText().trim();
        String path = targetPathField.getText().trim();
        if (id.isEmpty() || path.isEmpty()) {
            JOptionPane.showMessageDialog(this, "ID とファイルパスを入力してください。", "入力エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }
        upsertTargetRow(id, path);
        appendLog("対象を追加/更新しました: " + id + " -> " + path);
    }

    private void removeSelectedTarget() {
        int selectedRow = targetTable.getSelectedRow();
        if (selectedRow >= 0) {
            Object id = targetTableModel.getValueAt(selectedRow, 0);
            targetTableModel.removeRow(selectedRow);
            appendLog("対象を削除しました: " + id);
        }
    }

    private Map<String, Path> collectTargetsFromTable() {
        Map<String, Path> map = new LinkedHashMap<>();
        for (int row = 0; row < targetTableModel.getRowCount(); row++) {
            String id = String.valueOf(targetTableModel.getValueAt(row, 0)).trim();
            String pathStr = String.valueOf(targetTableModel.getValueAt(row, 1)).trim();
            if (!id.isEmpty() && !pathStr.isEmpty()) {
                map.put(id, Path.of(pathStr));
            }
        }
        return map;
    }

    private void startTomcatAsync() {
        if (tomcat != null) {
            return;
        }
        final int port;
        try {
            port = Integer.parseInt(portField.getText().trim());
            if (port < 1 || port > 65535) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "ポート番号は 1〜65535 の整数で指定してください。", "入力エラー", JOptionPane.WARNING_MESSAGE);
            return;
        }

        Map<String, Path> targets = collectTargetsFromTable();
        LogViewerServlet.setConfiguredTargets(targets);

        setControlsEnabledWhileTransition(false);
        statusLabel.setText("起動中...");

        new SwingWorker<Integer, Void>() {
            @Override
            protected Integer doInBackground() throws Exception {
                Path docBase = prepareTempWebApp();
                Path tomcatBaseDir = TOMCAT_WORK_BASE_DIR.resolve("tomcat." + port).toAbsolutePath().normalize();
                Files.createDirectories(tomcatBaseDir);
                try {
                    Tomcat server = new Tomcat();
                    server.setBaseDir(tomcatBaseDir.toString());
                    server.setPort(port);
                    server.getConnector();

                    Context ctx = server.addContext("", docBase.toFile().getAbsolutePath());
                    ctx.addWelcomeFile("index.html");
                    Tomcat.addServlet(ctx, "default", new DefaultServlet());
                    ctx.addServletMappingDecoded("/", "default");

                    Tomcat.addServlet(ctx, "LogViewerServlet", new LogViewerServlet());
                    ctx.addServletMappingDecoded("/api/log", "LogViewerServlet");

                    server.start();
                    tomcat = server;
                    currentDocBase = docBase;
                    currentTomcatBaseDir = tomcatBaseDir;
                    return server.getConnector().getLocalPort();
                } catch (Exception ex) {
                    deleteDirectoryQuietly(tomcatBaseDir);
                    deleteDirectoryQuietly(docBase);
                    throw ex;
                }
            }

            @Override
            protected void done() {
                try {
                    runningPort = get();
                    statusLabel.setText("稼働中 (port=" + runningPort + ")");
                    stopBtn.setEnabled(true);
                    openBrowserBtn.setEnabled(true);
                    appendLog("Tomcat 起動完了: http://localhost:" + runningPort + "/ (baseDir=" + currentTomcatBaseDir + ", targets=" + targets.keySet() + ")");
                } catch (Exception ex) {
                    tomcat = null;
                    currentDocBase = null;
                    currentTomcatBaseDir = null;
                    runningPort = -1;
                    LogViewerServlet.clearConfiguredTargets();
                    statusLabel.setText("起動失敗");
                    startBtn.setEnabled(true);
                    setTargetEditingEnabled(true);
                    appendLog("Tomcat 起動エラー: " + ex.getMessage());
                    JOptionPane.showMessageDialog(
                            LogViewerServerSwingApp.this,
                            "サーバ起動に失敗しました:\n" + ex.getMessage(),
                            "起動エラー",
                            JOptionPane.ERROR_MESSAGE
                    );
                }
            }
        }.execute();
    }

    private static Path prepareTempWebApp() throws IOException {
        Path docBase = Files.createTempDirectory("tomcat-webapp-");
        try (InputStream in = LogViewerServerSwingApp.class.getResourceAsStream(INDEX_HTML_RESOURCE)) {
            if (in == null) {
                throw new IOException("Classpath resource not found: " + INDEX_HTML_RESOURCE);
            }
            Files.copy(in, docBase.resolve("index.html"), StandardCopyOption.REPLACE_EXISTING);
            return docBase;
        } catch (IOException ex) {
            deleteDirectoryQuietly(docBase);
            throw ex;
        }
    }

    private void stopTomcatAsync() {
        if (tomcat == null) {
            return;
        }
        setControlsEnabledWhileTransition(false);
        statusLabel.setText("停止中...");

        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                stopTomcatQuietly();
                return null;
            }

            @Override
            protected void done() {
                runningPort = -1;
                statusLabel.setText("停止中");
                startBtn.setEnabled(true);
                stopBtn.setEnabled(false);
                openBrowserBtn.setEnabled(false);
                setTargetEditingEnabled(true);
                appendLog("Tomcat を停止しました。");
            }
        }.execute();
    }

    private void stopTomcatQuietly() {
        Tomcat current = tomcat;
        Path docBase = currentDocBase;
        Path tomcatBaseDir = currentTomcatBaseDir;
        tomcat = null;
        currentDocBase = null;
        currentTomcatBaseDir = null;
        LogViewerServlet.clearConfiguredTargets();
        if (current != null) {
            try {
                current.stop();
                current.destroy();
            } catch (Exception ex) {
                appendLog("停止処理中の警告: " + ex.getMessage());
            }
        }
        deleteDirectoryQuietly(tomcatBaseDir);
        deleteDirectoryQuietly(docBase);
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private void openInBrowser() {
        if (runningPort <= 0) {
            return;
        }
        String url = "http://localhost:" + runningPort + "/";
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
            } else {
                appendLog("ブラウザ自動起動非対応環境です。URL: " + url);
            }
        } catch (IOException ex) {
            appendLog("ブラウザ起動エラー: " + ex.getMessage());
        }
    }

    private void setControlsEnabledWhileTransition(boolean enabled) {
        startBtn.setEnabled(enabled);
        stopBtn.setEnabled(enabled);
        openBrowserBtn.setEnabled(enabled);
        setTargetEditingEnabled(enabled);
    }

    private void setTargetEditingEnabled(boolean enabled) {
        portField.setEnabled(enabled);
        targetIdField.setEnabled(enabled);
        targetPathField.setEnabled(enabled);
        browseBtn.setEnabled(enabled);
        addTargetBtn.setEnabled(enabled);
        removeTargetBtn.setEnabled(enabled);
        createSampleLogsBtn.setEnabled(enabled);
        targetTable.setEnabled(enabled);
        updateAppendButtonsState();
    }

    private void appendLog(String msg) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> appendLog(msg));
            return;
        }
        logArea.append(msg + "\n");
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new LogViewerServerSwingApp().setVisible(true));
    }
}