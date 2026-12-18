package com.adbremote.app;

import org.junit.Test;
import static org.junit.Assert.*;

public class DeviceToolsTest {
    @Test public void filtersAndSortsPackages() {
        String list = "package:org.tv\nwarning\npackage:com.example_1\npackage:org.tv\npackage:bad;cmd";
        assertArrayEquals(new String[]{"com.example_1", "org.tv"}, DeviceTools.packages(list).toArray());
        assertFalse(DeviceTools.validPackage("app\nreboot"));
        assertFalse(DeviceTools.validPackage("-p"));
    }

    @Test public void normalizesAndQuotesLinks() {
        assertEquals("am start -a android.intent.action.VIEW -d 'https://example.com/a'\\''b?x=1&y=2'",
            DeviceTools.viewUrl("example.com/a'b?x=1&y=2"));
        assertThrows(IllegalArgumentException.class, () -> DeviceTools.viewUrl("a\nb"));
        assertThrows(IllegalArgumentException.class, () -> DeviceTools.viewUrl(""));
    }
}
