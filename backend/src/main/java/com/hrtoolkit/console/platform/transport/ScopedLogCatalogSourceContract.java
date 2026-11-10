package com.hrtoolkit.console.platform.transport;

/** Public log-source fields that can be represented by the center and browser. */
public final class ScopedLogCatalogSourceContract {
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    private ScopedLogCatalogSourceContract() { }

    public static boolean validDisplayName(String value) {
        if (value == null || value.isEmpty() || value.length() > 4096) return false;
        boolean visible = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1f || c == 0x7f) return false;
            visible |= !trimmedInBrowser(c);
        }
        if (!visible) return false;
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }

    public static boolean validUnsignedInteger(long value) {
        return value >= 0 && value <= MAX_SAFE_INTEGER;
    }

    // ECMAScript String.trim whitespace after the control characters excluded above.
    private static boolean trimmedInBrowser(char c) {
        return c == ' ' || c == 0x00a0 || c == 0x1680 || (c >= 0x2000 && c <= 0x200a)
                || c == 0x2028 || c == 0x2029 || c == 0x202f || c == 0x205f || c == 0x3000 || c == 0xfeff;
    }
}
