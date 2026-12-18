package com.adbremote.app;

import org.junit.Test;
import static org.junit.Assert.*;

public class InputTest {
    @Test public void preservesSpacesQuotesAndLiteralPercentS() {
        assertEquals("input text 'a b'\\'';$x%' && input text 's'", Input.text("a b';$x%s"));
    }

    @Test public void rejectsUnsupportedInput() {
        for (String value : new String[]{"", "a\nb", "текст"})
            assertThrows(IllegalArgumentException.class, () -> Input.text(value));
    }
}
