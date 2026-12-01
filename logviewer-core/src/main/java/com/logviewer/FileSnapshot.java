package com.logviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public record FileSnapshot(
        Long fileSizeWhenMemorized,
        String hash,
        Integer byteLengthWhenMemorized
) {
    private static final int HEAD_HASH_MAX_BYTES = 100 * 1024; // 先頭最大100KB

    public static FileSnapshot empty() {
        return new FileSnapshot(null, "", 0);
    }

    public static FileSnapshot from(Long fileSizeWhenMemorized, String hash, Integer byteLengthWhenMemorized) {
        String normalizedHash = (hash != null) ? hash.trim() : "";
        return new FileSnapshot(fileSizeWhenMemorized, normalizedHash, byteLengthWhenMemorized);
    }

    public static FileSnapshot capture(Path targetFile) throws IOException {
        if (targetFile == null) {
            return empty();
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

    public boolean hasBaseline() {
        return fileSizeWhenMemorized != null || (hash != null && !hash.isEmpty());
    }

    public boolean isReplaced(Path targetFile) throws IOException {
        if (!hasBaseline()) {
            return false;
        }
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

    public FileSnapshot withRefreshedHead(Path targetFile) throws IOException {
        if (targetFile == null) {
            return empty();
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
