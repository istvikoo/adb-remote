package com.adbremote.app;

final class Input {
    static String text(String text) {
        // shortcut: Android's input text needs a separate IME for Unicode.
        if (!text.matches("[ -~]{1,512}"))
            throw new IllegalArgumentException("Use up to 512 printable ASCII characters");
        // Android interprets literal %s as a space, so split before the s.
        return "input text '" + text.replace("'", "'\\''").replace("%s", "%' && input text 's") + "'";
    }
}
