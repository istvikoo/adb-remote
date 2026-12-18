package com.adbremote.app;

import org.json.*;
import java.util.*;
import java.util.regex.*;

final class DeviceTools {
    static final String INFO = "getprop ro.product.model; getprop ro.product.manufacturer; "
        + "getprop ro.build.version.release; getprop ro.build.version.sdk; "
        + "wm size 2>/dev/null; df -k /data 2>/dev/null || true";

    static JSONObject info(String output, String serial) throws JSONException {
        String[] fields = output.split("\n", 5);
        if (fields.length < 5) throw new IllegalArgumentException("Incomplete device information");
        JSONObject info = new JSONObject().put("model", fields[0]).put("manufacturer", fields[1])
            .put("android", fields[2]).put("sdk", fields[3]).put("ip", serial.split(":")[0]);
        Matcher size = Pattern.compile("size: (\\d+x\\d+)").matcher(fields[4]);
        while (size.find()) info.put("resolution", size.group(1));
        Matcher storage = Pattern.compile("(\\d+) +\\d+ +(\\d+) +\\d+% +/").matcher(fields[4]);
        if (storage.find()) {
            info.put("storage_total_kb", Long.parseLong(storage.group(1)));
            info.put("storage_free_kb", Long.parseLong(storage.group(2)));
        }
        return info;
    }

    static boolean validPackage(String pkg) {
        return pkg.matches("[a-zA-Z0-9_.]{1,255}");
    }

    static Set<String> packages(String output) {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String line : output.split("\n")) {
            if (line.startsWith("package:") && validPackage(line.substring(8))) names.add(line.substring(8));
        }
        return names;
    }

    static String viewUrl(String value) {
        String url = value.trim();
        if (url.isEmpty() || url.length() > 1500 || url.matches("(?s).*[\\s\\p{Cntrl}].*"))
            throw new IllegalArgumentException("Invalid link");
        if (!url.contains("://")) url = "https://" + url;
        if (!url.matches("[A-Za-z][A-Za-z0-9+.-]*://.+")) throw new IllegalArgumentException("Invalid link");
        return "am start -a android.intent.action.VIEW -d '" + url.replace("'", "'\\''") + "'";
    }
}
