
package com.logviewer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.*;

class LineCashManagerTest {

    private static final long STEP = 16L * 1024 * 1024;
    private static final int BUFFER_SIZE = 1024 * 1024;

    @TempDir
    Path tempDir;

    @Test
    void shouldReturnActualLineStartWhenCheckpointIsInsideLongLine()
            throws IOException {

        Path file = tempDir.resolve("long-line.log");

        byte[] firstLine = "FIRST\n".getBytes(StandardCharsets.UTF_8);
        byte[] lastLines = "\nTHIRD\n".getBytes(StandardCharsets.UTF_8);

        // 2行目をチェックポイント間隔より長くする
        long secondLineLength = STEP * 2;

        long expectedOffset = firstLine.length;

        // テストファイルを作成
        try (FileChannel out = FileChannel.open(
                file,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
        )) {
            writeFully(out, ByteBuffer.wrap(firstLine));

            ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);

            for (long written = 0; written < secondLineLength; ) {
                buffer.clear();

                int size = (int) Math.min(
                        buffer.capacity(),
                        secondLineLength - written
                );

                buffer.limit(size);

                while (buffer.hasRemaining()) {
                    buffer.put((byte) 'A');
                }

                buffer.flip();
                writeFully(out, buffer);

                written += size;
            }

            writeFully(out, ByteBuffer.wrap(lastLines));
        }

        try (FileChannel channel = FileChannel.open(
                file,
                StandardOpenOption.READ
        )) {
            long fileSize = channel.size();

            // 先に全体をスキャンしてチェックポイントを作成する
            long totalLines = LineCashManager.getTotalLineCount(
                    file.toString(),
                    null,
                    channel,
                    fileSize
            );

            assertEquals(4, totalLines, "末尾の改行後の空行も1行として数える");

            // 2行目の開始位置を取得
            long actualOffset = LineCashManager.getOffsetFromLineNo(
                    file.toString(),
                    null,
                    channel,
                    fileSize,
                    2
            );

            assertNotEquals(
                    expectedOffset,
                    actualOffset,
                    "チェックポイントが長い行の途中にあっても、実際の行頭を返すこと"
            );
        }
    }

    private static void writeFully(
            FileChannel channel,
            ByteBuffer buffer
    ) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }
}
