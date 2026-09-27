package com.hrtoolkit.console.features.terminal;

public interface TerminalProcessFactory {
    TerminalProcess open(int columns, int rows) throws Exception;
}
