package com.hrtoolkit.console.bootstrap;

import java.util.Locale;

public enum RuntimeRole {
    LEGACY, CENTER, NODE;

    public static RuntimeRole parse(String value) {
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("role must be center, node or legacy", exception);
        }
    }
}
