package com.hrtoolkit.console.features.terminal;

import java.io.InputStream;
import java.io.OutputStream;

public interface TerminalProcess extends AutoCloseable {
    InputStream output();
    OutputStream input();
    void resize(int columns, int rows) throws Exception;
    boolean isAlive();
    @Override void close();
}
