package com.logviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * ログファイルが追記ではなくローテーション（差し替え・切り詰め）されたかを検知するため、
 * {@link #capture(Path)} で取得した先頭最大100KBの SHA-256 ハッシュとファイルサイズを
 * スナップショットとして保持するレコードです。
 *
 * <p>初期読み込み時に基準値を保存し、以降の読み込み時に現在のファイルと比較して、
 * 追記のみか差し替え・切り詰められたかを判定します。先頭100KBのみを検査する簡易的な
 * 同一性判定のため、先頭100KBが同一でそれ以降の内容が変わった場合は検知できません。
 *
 * @param fileSizeWhenMemorized 記憶時点のファイルサイズ（バイト）。未設定の場合は {@code null}
 * @param hash 先頭データの SHA-256 16進文字列。未設定の場合は空文字
 * @param byteLengthWhenMemorized ハッシュ計算に使用した先頭バイト数
 */
public record FileSnapshot(
        Long fileSizeWhenMemorized,
        String hash,
        Integer byteLengthWhenMemorized
) {
    private static final int HEAD_HASH_MAX_BYTES = 100 * 1024; // 先頭最大100KB

    /**
     * 未初期化状態を表す空のスナップショットを生成します。
     *
     * @return サイズ {@code null}、空文字ハッシュ、バイト数 {@code 0} のスナップショット
     */
    public static FileSnapshot empty() {
        return new FileSnapshot(null, "", 0);
    }

    /**
     * 指定した値からスナップショットを復元します。
     * クライアント側に保持された各パラメータから復元し、クライアントが期待する
     * ファイルとサーバ上のファイルを比較する際に使用することを想定しています。
     *
     * @param fileSizeWhenMemorized 記憶時点のファイルサイズ（バイト）
     * @param hash 先頭データの SHA-256 16進文字列（前後空白は除去されます）
     * @param byteLengthWhenMemorized ハッシュ計算に使用した先頭バイト数
     * @return 復元された {@link FileSnapshot}
     */
    public static FileSnapshot from(Long fileSizeWhenMemorized, String hash, Integer byteLengthWhenMemorized) {
        String normalizedHash = (hash != null) ? hash.trim() : "";
        return new FileSnapshot(fileSizeWhenMemorized, normalizedHash, byteLengthWhenMemorized);
    }

    /**
     * 対象ファイルのスナップショットを作成します。
     *
     * @param targetFile 対象ファイルのパス
     * @return 作成した {@link FileSnapshot}
     * @throws IllegalArgumentException {@code targetFile} が {@code null} の場合
     * @throws IOException ファイルサイズの取得に失敗した場合
     */
    public static FileSnapshot capture(Path targetFile) throws IOException {
        if (targetFile == null) {
            throw new IllegalArgumentException("targetFile is null");
        }
        long fileSize = Files.size(targetFile);
        return captureWithByteLimit(targetFile, fileSize, HEAD_HASH_MAX_BYTES);
    }

    private static FileSnapshot captureWithByteLimit(Path targetFile, long fileSize, int byteLimit) {
        if (targetFile == null || fileSize < 0L || byteLimit < 0) {
            return empty();
        }
        int toRead = (int) Math.min(byteLimit, fileSize);
        try {
            byte[] data;
            int actualBytes;
            if (toRead == 0) {
                data = new byte[0];
                actualBytes = 0;
            } else {
                try (SeekableByteChannel channel = Files.newByteChannel(targetFile, StandardOpenOption.READ)) {
                    ByteBuffer buf = ByteBuffer.allocate(toRead);
                    while (buf.hasRemaining()) {
                        int n = channel.read(buf);
                        if (n <= 0) {
                            break;
                        }
                    }
                    actualBytes = buf.position();
                    data = new byte[actualBytes];
                    buf.flip();
                    buf.get(data);
                }
            }

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(data);
            StringBuilder hex = new StringBuilder(hashBytes.length * 2);
            for (byte b : hashBytes) {
                hex.append(String.format("%02x", b));
            }
            return new FileSnapshot(fileSize, hex.toString(), actualBytes);
        } catch (IOException | NoSuchAlgorithmException e) {
            return empty();
        }
    }

    /**
     * {@code targetFile} が置き換えられたか、またはスナップショットと同一と確認できないかを判定します。
     * サイズ減少、必要バイト数未満、ハッシュ不一致、および基準ハッシュ未設定の場合は {@code true} を返します。
     *
     * @param targetFile 比較対象ファイルのパス
     * @return 置き換えられた、または同一性を確認できない場合は {@code true}、それ以外は {@code false}
     * @throws IllegalArgumentException {@code targetFile} が {@code null} の場合
     * @throws IOException ファイルサイズの取得に失敗した場合
     */
    public boolean isReplaced(Path targetFile) throws IOException {

        if (targetFile == null) {
            throw new IllegalArgumentException("targetFile is null");
        }

        long currentFileSize = Files.size(targetFile);
        if (fileSizeWhenMemorized != null && fileSizeWhenMemorized >= 0L && currentFileSize < fileSizeWhenMemorized) {
            return true;
        }

        int targetBytes = (byteLengthWhenMemorized != null)
                ? Math.min(HEAD_HASH_MAX_BYTES, byteLengthWhenMemorized)
                : (int) Math.max(0L, Math.min(currentFileSize, HEAD_HASH_MAX_BYTES));

        if (currentFileSize < targetBytes) {
            return true;
        }

        FileSnapshot current = captureWithByteLimit(targetFile, currentFileSize, targetBytes);
        Integer actualBytes = current.byteLengthWhenMemorized();
        return actualBytes == null
                || actualBytes != targetBytes
                || hash == null
                || hash.isEmpty()
                || !hash.equalsIgnoreCase(current.hash());
    }

    /**
     * {@code targetFile} を元にスナップショットのハッシュとサイズを更新します。
     * 上限（100KB）以下のサイズで生成されたスナップショットを保持しているファイルが、
     * その後追記されてサイズが増えた場合などに、上限に達するまでハッシュを再計算するために使用します。
     * 呼び出し元でファイルの同一性確認を通過した前提で呼び出されることを想定しています。
     * （例：はじめ0バイトで初期化された場合など、そのままでは同一性確認に不足するケース）
     *
     * @param targetFile 更新対象ファイルのパス
     * @return 更新後の {@link FileSnapshot}
     * @throws IllegalArgumentException {@code targetFile} が {@code null} の場合
     * @throws IOException ファイルサイズの取得に失敗した場合
     */
    public FileSnapshot refresh(Path targetFile) throws IOException {

        if (targetFile == null) {
            throw new IllegalArgumentException("targetFile is null");
        }
        long currentFileSize = Files.size(targetFile);
        int currentCap = (int) Math.min(HEAD_HASH_MAX_BYTES, Math.max(0L, currentFileSize));
        int refreshTargetBytes = (byteLengthWhenMemorized != null && byteLengthWhenMemorized >= HEAD_HASH_MAX_BYTES)
                ? HEAD_HASH_MAX_BYTES
                : currentCap;

        FileSnapshot refreshed = captureWithByteLimit(targetFile, currentFileSize, refreshTargetBytes);

        long nextSize = (fileSizeWhenMemorized != null)
                ? Math.max(fileSizeWhenMemorized, currentFileSize)
                : currentFileSize;

        return new FileSnapshot(nextSize, refreshed.hash(), refreshed.byteLengthWhenMemorized());
    }
}