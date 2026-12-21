package com.hrtoolkit.console.features.logs;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;

/** UTF-8 history scans keep byte offsets even when an exceptional line must be shortened. */
final class BoundedLogReader implements Closeable {
    private static final int LIMIT = 1024 * 1024;
    private final RandomAccessFile input;
    private final long end;
    private final byte[] block = new byte[32768];
    private byte[] line = new byte[4096];
    private int index;
    private int available;
    private long offset;

    BoundedLogReader(Path file) throws IOException {
        input = new RandomAccessFile(file.toFile(), "r");
        end = input.length();
    }

    long getFilePointer() { return offset; }
    long length() { return end; }

    void seek(long position) throws IOException {
        if (position >= offset - index && position <= offset + available - index) {
            index += (int) (position - offset);
        } else {
            input.seek(position);
            index = available = 0;
        }
        offset = position;
    }

    private boolean hasByte() throws IOException {
        if (index < available) return true;
        if (offset >= end) return false;
        index = 0;
        available = input.read(block, 0, (int) Math.min(block.length, end - offset));
        if (available > 0) return true;
        available = 0;
        return false;
    }

    String readLine() throws IOException {
        if (!hasByte()) return null;
        int size = 0;
        boolean truncated = false;
        while (hasByte()) {
            int start = index;
            while (index < available && block[index] != '\n' && block[index] != '\r') index++;
            int count = index - start;
            offset += count;
            int keep = Math.min(count, LIMIT - size);
            if (keep != count) truncated = true;
            if (size + keep > line.length) line = Arrays.copyOf(line, Math.min(LIMIT, Math.max(size + keep, line.length * 2)));
            System.arraycopy(block, start, line, size, keep);
            size += keep;
            if (index < available) {
                byte delimiter = block[index++];
                offset++;
                if (delimiter == '\r' && hasByte() && block[index] == '\n') { index++; offset++; }
                break;
            }
        }
        String text = new String(line, 0, size, StandardCharsets.UTF_8);
        return truncated ? text + " …[单行超过 1 MiB，显示已截断]" : text;
    }

    @Override public void close() throws IOException { input.close(); }
}
