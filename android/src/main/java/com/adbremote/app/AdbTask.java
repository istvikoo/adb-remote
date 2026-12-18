package com.adbremote.app;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import com.tananaev.adblib.*;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import static java.nio.charset.StandardCharsets.UTF_8;

// Long operations get their own transport. Closing it cancels only this operation.
final class AdbTask {
    private final Socket socket = new Socket();
    private volatile String stopped;
    private static final int LIMIT = 256 * 1024;

    boolean isRunning() {
        return stopped == null;
    }

    synchronized void stop(String reason) {
        if (stopped != null) return;
        stopped = reason;
        try { socket.close(); } catch (IOException ignored) {}
    }

    AdbConnection connect(SocketAddress address, AdbCrypto crypto) throws Exception {
        socket.connect(address, 5000);
        AdbConnection adb = AdbConnection.create(socket, crypto);
        if (!adb.connect(8, TimeUnit.SECONDS, false)) throw new IOException("ADB connection rejected");
        return adb;
    }

    static String service(String command) {
        if (command.trim().isEmpty() || command.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid shell command");
        // adblib sizes OPEN by character count, so keep its destination ASCII.
        String encoded = Base64.getEncoder().encodeToString(command.getBytes(UTF_8));
        String destination = "shell:sh -c \"$(echo " + encoded + " | base64 -d)\"";
        if (destination.length() >= 4096) throw new IllegalArgumentException("Command too long");
        return destination;
    }

    private String read(AdbStream stream) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            while (!stream.isClosed() && stopped == null) {
                byte[] data = stream.read();
                int remaining = LIMIT - output.size();
                output.write(data, 0, Math.min(remaining, data.length));
                if (data.length > remaining) stop("Output truncated at 256 KB");
            }
        } catch (IOException e) {
            // adblib reports EOF as an exception if the reader was waiting.
            if (!stream.isClosed() && stopped == null) throw e;
        }
        return new String(output.toByteArray(), UTF_8).replace("\r\n", "\n");
    }

    JSONObject shell(AdbConnection adb, String command) throws Exception {
        String output = read(adb.open(service(command)));
        return new JSONObject().put("output", output).put("note", stopped == null ? JSONObject.NULL : stopped);
    }

    void install(AdbConnection adb, ContentResolver resolver, Uri uri, BiConsumer<Long,Long> progress) throws Exception {
        try (AssetFileDescriptor file = resolver.openAssetFileDescriptor(uri, "r")) {
            if (file == null || file.getLength() <= 0) throw new IOException("Choose a local APK with a known size");
            long total = file.getLength();
            try (InputStream input = file.createInputStream()) {
                AdbStream stream = adb.open("exec:cmd package install -r -S " + total);
                long sent = 0, last = 0;
                byte[] buffer = new byte[4096];
                while (sent < total) {
                    int n = input.read(buffer, 0, (int)Math.min(buffer.length, total - sent));
                    if (n < 0) throw new EOFException("Incomplete APK");
                    stream.write(n == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, n));
                    sent += n;
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - last >= 150 || sent == total) {
                        progress.accept(sent, total);
                        last = now;
                    }
                }
                String result = read(stream).trim();
                if (!result.equals("Success"))
                    throw new IOException(result.isEmpty() ? "No install confirmation" : result);
            }
        }
    }

    String error(Exception e) {
        return stopped != null ? stopped : e.getMessage() != null ? e.getMessage() : "ADB operation failed";
    }
}
