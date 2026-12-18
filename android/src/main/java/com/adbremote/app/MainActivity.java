package com.adbremote.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.OpenableColumns;
import androidx.webkit.JavaScriptReplyProxy;
import android.os.Bundle;
import android.webkit.*;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import com.tananaev.adblib.*;
import org.json.*;

import java.io.*;
import java.net.*;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class MainActivity extends Activity {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private WebView web;
    private final ExecutorService tvWorker = Executors.newSingleThreadExecutor();
    private final TvSocket tv = new TvSocket();
    private Socket socket;
    private AdbStream shell;
    private AdbConnection connection;
    private String serial;
    private AdbCrypto crypto;
    private volatile Mirror mirror;
    private AdbTask console, installer;
    private final java.util.Map<String, Uri> selected = new java.util.HashMap<>();
    private volatile CompletableFuture<Intent> picker;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            android.widget.TextView message = new android.widget.TextView(this);
            message.setText("Update Android System WebView to use ADB Remote.");
            setContentView(message);
            return;
        }
        web = new WebView(this);
        setContentView(web);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
            .addPathHandler("/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                android.net.Uri uri = request.getUrl();
                if (uri.toString().equals("https://api.github.com/repos/istvikoo/adb-remote/releases")) return null;
                if (uri.toString().equals(ORIGIN + "/")) uri = uri.buildUpon().path("/index.html").build();
                WebResourceResponse resource = assets.shouldInterceptRequest(uri);
                return resource != null ? resource : new WebResourceResponse("text/plain", "UTF-8", null);
            }
        });
        WebViewCompat.addWebMessageListener(web, "AndroidRemote", Collections.singleton(ORIGIN),
            (view, message, origin, mainFrame, reply) -> {
                if (!mainFrame) return;
                String data = message.getData();
                if (data == null) return;
                JSONObject request;
                try {
                    request = new JSONObject(data);
                } catch (JSONException invalid) {
                    return;
                }
                ExecutorService executor = "tv".equals(request.optString("action")) ? tvWorker : worker;
                executor.execute(() -> {
                    String result = handle(request, reply);
                    if (result != null) post(reply, result);
                });
            });
        web.loadUrl(ORIGIN + "/");
    }

    private String handle(JSONObject request, JavaScriptReplyProxy reply) {
        JSONObject response = new JSONObject();
        try {
            response.put("id", request.getInt("id"));
            String action = request.getString("action");
            if (action.equals("tv")) {
                try { response.put("value", tv.execute(request)); }
                catch (Exception e) { fail(response, e.toString()); }
                return response.toString();
            }
            if (action.equals("cancel_shell")) {
                if (console != null) console.stop("Stopped");
            } else if (action.equals("run_shell") || action.equals("install_apk") || action.equals("pick_apk")) {
                if (serial == null || !serial.equals(request.getString("serial")))
                    throw new IllegalArgumentException("Device disconnected");
                if (action.equals("pick_apk")) pickApk(response, reply);
                else startTask(action, request, response, reply);
                return null;
            } else {
                response.put("value", execute(request, reply));
            }
        } catch (Exception e) {
            if (!(e instanceof IllegalArgumentException)) disconnect();
            fail(response, e.getMessage());
        }
        return response.toString();
    }

    private void post(JavaScriptReplyProxy reply, String result) {
        runOnUiThread(() -> {
            if (web != null) reply.postMessage(result);
        });
    }

    private void fail(JSONObject response, String message) {
        try { response.put("error", message == null ? "Operation failed" : message); }
        catch (JSONException impossible) { throw new AssertionError(impossible); }
    }

    private void pickApk(JSONObject response, JavaScriptReplyProxy reply) {
        if (picker != null) throw new IllegalArgumentException("File picker already open");
        selected.clear();
        picker = new CompletableFuture<>();
        picker.whenCompleteAsync((data, error) -> {
            try {
                if (error != null) throw new IOException("File picker unavailable");
                JSONArray paths = new JSONArray();
                if (data != null) {
                    android.content.ClipData clip = data.getClipData();
                    for (int i = 0; i < (clip == null ? 1 : clip.getItemCount()); i++) {
                        Uri uri = clip == null ? data.getData() : clip.getItemAt(i).getUri();
                        if (uri == null || !"content".equals(uri.getScheme())) continue;
                        try (android.database.Cursor cursor = getContentResolver().query(uri,
                                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                            if (cursor == null || !cursor.moveToFirst()) continue;
                            String name = cursor.getString(0);
                            if (name == null || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) continue;
                            String path = i + "/" + name;
                            selected.put(path, uri);
                            paths.put(path);
                        }
                    }
                    if (paths.length() == 0) throw new IOException("Choose an APK file");
                }
                response.put("value", paths);
            } catch (Exception e) {
                fail(response, e.getMessage());
            }
            post(reply, response.toString());
        }, worker);
        runOnUiThread(() -> {
            try {
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/vnd.android.package-archive")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1);
            } catch (android.content.ActivityNotFoundException e) {
                picker.completeExceptionally(e);
                picker = null;
            }
        });
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == 1 && picker != null) {
            picker.complete(result == RESULT_OK ? data : null);
            picker = null;
        }
    }

    private void startTask(String action, JSONObject request, JSONObject response, JavaScriptReplyProxy reply)
            throws JSONException {
        boolean apk = action.equals("install_apk");
        AdbTask active = apk ? installer : console;
        if (active != null && active.isRunning())
            throw new IllegalArgumentException(apk ? "Installation already running" : "Command already running");
        Uri uri = apk ? selected.remove(request.getString("path")) : null;
        if (apk && uri == null) throw new IllegalArgumentException("Select the APK again");
        int id = request.getInt("id");
        SocketAddress address = socket.getRemoteSocketAddress();
        AdbCrypto key = crypto;
        AdbTask task = new AdbTask();
        if (apk) installer = task;
        else console = task;
        int seconds = apk ? 300 : 15;
        ScheduledFuture<?> deadline = timer.schedule(() -> task.stop("Timed out after " + seconds + " s"),
            seconds, TimeUnit.SECONDS);
        new Thread(() -> {
            try {
                AdbConnection adb = task.connect(address, key);
                if (apk) {
                    task.install(adb, getContentResolver(), uri, (sent, total) ->
                        post(reply, "{\"id\":" + id + ",\"progress\":[" + sent + "," + total + "]}"));
                } else {
                    response.put("value", task.shell(adb, request.getString("command")));
                }
            } catch (Exception e) {
                fail(response, task.error(e));
            } finally {
                deadline.cancel(false);
                task.stop("Finished");
            }
            post(reply, response.toString());
        }, action).start();
    }

    private Object execute(JSONObject request, JavaScriptReplyProxy reply) throws Exception {
        String command = request.getString("action");
        if (command.equals("android_version"))
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        if (command.equals("open_release")) {
            String tag = request.getString("tag");
            if (!tag.matches("(?:android-)?v?[0-9]+\\.[0-9]+(?:\\.[0-9]+)?"))
                throw new IllegalArgumentException("Invalid release");
            android.net.Uri uri = android.net.Uri.parse("https://github.com/istvikoo/adb-remote/releases/tag/" + tag);
            try {
                startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, uri));
            } catch (android.content.ActivityNotFoundException e) {
                throw new IllegalArgumentException("Browser unavailable");
            }
            return null;
        }
        if (command.equals("list_devices")) {
            JSONArray devices = new JSONArray();
            if (shell != null && !shell.isClosed())
                devices.put(new JSONObject().put("serial", serial).put("state", "device"));
            return devices;
        }
        if (command.equals("connect")) {
            String address = request.getString("address").trim();
            if (!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}(:[0-9]{1,5})?"))
                throw new IllegalArgumentException("Enter IPv4 or IPv4:port");
            String[] parts = address.split(":");
            int port = parts.length == 2 ? Integer.parseInt(parts[1]) : 5555;
            if (port < 1 || port > 65535 || !android.util.Patterns.IP_ADDRESS.matcher(parts[0]).matches())
                throw new IllegalArgumentException("Invalid address or port");
            disconnect();
            File privateKey = new File(getNoBackupFilesDir(), "adbkey");
            File publicKey = new File(getNoBackupFilesDir(), "adbkey.pub");
            AdbBase64 encoder = Base64.getEncoder()::encodeToString;
            if (privateKey.exists() && publicKey.exists()) {
                crypto = AdbCrypto.loadAdbKeyPair(encoder, privateKey, publicKey);
            } else {
                crypto = AdbCrypto.generateAdbKeyPair(encoder);
                crypto.saveAdbKeyPair(privateKey, publicKey);
            }
            socket = new Socket();
            socket.connect(new InetSocketAddress(parts[0], port), 5000);
            connection = AdbConnection.create(socket, crypto);
            if (!connection.connect(45, TimeUnit.SECONDS, false))
                throw new IOException("Confirm debugging on the TV and retry");
            ScheduledFuture<?> deadline = timeout(socket);
            try {
                shell = connection.open("shell:sh");
            } finally {
                deadline.cancel(false);
            }
            serial = parts[0] + ":" + port;
            return serial;
        }
        if (command.equals("stop_mirror")) {
            stopMirror();
            return null;
        }
        if (serial == null || !serial.equals(request.getString("serial")))
            throw new IllegalArgumentException("Device disconnected");
        if (command.equals("disconnect")) {
            disconnect();
            return null;
        }
        if (command.equals("start_mirror")) {
            stopMirror();
            int run = request.getInt("run");
            Mirror current = new Mirror();
            mirror = current;
            SocketAddress address = socket.getRemoteSocketAddress();
            AdbCrypto key = crypto;
            new Thread(() -> {
                java.util.function.Consumer<byte[]> send = bytes -> {
                    String packet = run + ":" + Base64.getEncoder().encodeToString(bytes);
                    runOnUiThread(() -> {
                        if (web != null && mirror == current) reply.postMessage(packet);
                    });
                };
                try {
                    current.stream(address, key, getAssets(), timer, send);
                } catch (Exception e) {
                    byte[] message = (" Video stopped: " + e.getMessage()).getBytes(UTF_8);
                    message[0] = (byte)255;
                    send.accept(message);
                }
            }, "scrcpy").start();
            return null;
        }
        if (command.equals("list_apps")) {
            String output = run("pm list packages" + (request.getBoolean("all") ? "" : " -3"));
            return new JSONArray(DeviceTools.packages(output));
        }
        if (command.equals("device_info")) return DeviceTools.info(run(DeviceTools.INFO), serial);
        if (command.equals("open_url")) {
            run(DeviceTools.viewUrl(request.getString("url")));
            return null;
        }
        if (command.equals("stop_app") || command.equals("launch_app")) {
            String pkg = request.getString("package");
            if (!DeviceTools.validPackage(pkg)) throw new IllegalArgumentException("Invalid package");
            if (command.equals("stop_app")) {
                run("am force-stop " + pkg);
            } else {
                String start = "am start -a android.intent.action.MAIN -p " + pkg + " -c android.intent.category.";
                try {
                    run(start + "LEANBACK_LAUNCHER");
                } catch (IllegalArgumentException noTvActivity) {
                    run(start + "LAUNCHER");
                }
            }
            return null;
        }
        if (command.equals("reboot_device")) {
            ScheduledFuture<?> deadline = timeout(socket);
            try {
                connection.open("reboot:");
            } finally {
                deadline.cancel(false);
                disconnect();
            }
            return null;
        }
        String input;
        if (command.equals("send_key")) {
            int key = request.getInt("keycode");
            if (key < 0 || key > 300) throw new IllegalArgumentException("Invalid key");
            input = "input keyevent " + key;
        } else if (command.equals("send_text")) {
            input = Input.text(request.getString("text"));
        } else {
            throw new IllegalArgumentException("Unknown command");
        }
        run(input);
        return null;
    }

    private String run(String command) throws Exception {
        ScheduledFuture<?> deadline = timeout(socket);
        try {
            // Some TVs echo the command. Only printf emits the actual delimiters.
            byte[] data = ("printf '\\035'; " + command + "; printf '\\036%d\\037' $?\n").getBytes(UTF_8);
            if (data.length > 4096) throw new IllegalArgumentException("Command too long");
            shell.write(data);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (bytes.size() < 1024 * 1024) {
                byte[] chunk = shell.read();
                bytes.write(chunk);
                for (byte value : chunk) {
                    if (value != 31) continue;
                    String raw = new String(bytes.toByteArray(), UTF_8);
                    int start = raw.indexOf(29), end = raw.indexOf(30);
                    if (start < 0 || end <= start) throw new IOException("Invalid shell response");
                    String output = raw.substring(start + 1, end).replace("\r", "");
                    if (!raw.startsWith("\0360\037", end) || output.startsWith("Error:")
                            || output.contains("\nError:") || output.contains("SecurityException:"))
                        throw new IllegalArgumentException(output.trim().isEmpty() ? "Android rejected command" : output.trim());
                    return output;
                }
            }
            throw new IOException("Shell response too large");
        } finally {
            deadline.cancel(false);
        }
    }

    private ScheduledFuture<?> timeout(Socket target) {
        return timer.schedule(() -> {
            try { target.close(); } catch (IOException ignored) {}
        }, 10, TimeUnit.SECONDS);
    }

    private void stopMirror() {
        Mirror current = mirror;
        mirror = null;
        if (current != null) current.close();
    }

    private void disconnect() {
        stopMirror();
        if (console != null) console.stop("Disconnected");
        if (installer != null) installer.stop("Disconnected");
        console = installer = null;
        selected.clear();
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        socket = null;
        shell = null;
        connection = null;
        serial = null;
    }

    @Override public void onDestroy() {
        worker.execute(() -> {
            disconnect();
            timer.shutdown();
        });
        tvWorker.execute(tv::close);
        tvWorker.shutdown();
        worker.shutdown();
        if (web != null) web.destroy();
        web = null;
        super.onDestroy();
    }
}
