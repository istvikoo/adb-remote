package com.adbremote.app;

import android.content.res.AssetManager;
import com.tananaev.adblib.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;

// scrcpy 5.0.1 video only. Use a separate transport so closing it can't stop the remote.
final class Mirror implements Closeable {
    private final Socket socket = new Socket();
    private final String id = String.format(Locale.ROOT, "%08x", new Random().nextInt(Integer.MAX_VALUE));
    private final String path = "/data/local/tmp/adb-remote-" + id + ".jar";

    @Override public void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static void send(AdbStream sync, String command, byte[] data, int length) throws Exception {
        ByteBuffer packet = ByteBuffer.allocate(8 + length).order(ByteOrder.LITTLE_ENDIAN);
        packet.put(command.getBytes(UTF_8)).putInt(length).put(data, 0, length);
        sync.write(packet.array());
    }

    private void upload(AdbConnection adb, AssetManager assets) throws Exception {
        try (AdbStream sync = adb.open("sync:"); InputStream jar = assets.open("scrcpy-server")) {
            byte[] name = (path + ",33252").getBytes(UTF_8);
            send(sync, "SEND", name, name.length);
            byte[] chunk = new byte[4088];
            int count;
            while ((count = jar.read(chunk)) != -1) send(sync, "DATA", chunk, count);
            send(sync, "DONE", chunk, 0);
            if (input(sync).readInt() != 0x4f4b4159) throw new IOException("Cannot upload scrcpy server");
        }
    }

    // ADB messages may split a header or contain parts of several frames.
    static DataInputStream input(AdbStream stream) {
        return new DataInputStream(new InputStream() {
            byte[] data = new byte[0];
            int offset;

            private void ensureData() throws IOException {
                while (offset == data.length) {
                    try { data = stream.read(); }
                    catch (InterruptedException e) { throw new InterruptedIOException(); }
                    offset = 0;
                }
            }

            @Override public int read(byte[] b, int start, int length) throws IOException {
                if (length == 0) return 0;
                ensureData();
                int n = Math.min(length, data.length - offset);
                System.arraycopy(data, offset, b, start, n);
                offset += n;
                return n;
            }

            @Override public int read() throws IOException {
                ensureData();
                return data[offset++] & 255;
            }
        });
    }

    void stream(SocketAddress address, AdbCrypto crypto, AssetManager assets,
                ScheduledExecutorService timer, Consumer<byte[]> output) throws Exception {
        ScheduledFuture<?> deadline = timer.schedule(this::close, 30, TimeUnit.SECONDS);
        try {
            socket.connect(address, 5000);
            AdbConnection adb = AdbConnection.create(socket, crypto);
            if (!adb.connect(8, TimeUnit.SECONDS, false)) throw new IOException("Video connection rejected");
            upload(adb, assets);
            AdbStream server = adb.open("shell:chmod 444 " + path + " && CLASSPATH=" + path
                + " app_process / com.genymobile.scrcpy.Server 5.0.1 scid=" + id
                + " audio=false control=false tunnel_forward=true max_size=960 video_bit_rate=1500000 max_fps=20"
                + "; rm -f " + path);
            AdbStream video = null;
            for (int attempt = 0; attempt < 60 && !server.isClosed(); attempt++) {
                Thread.sleep(100);
                try {
                    video = adb.open("localabstract:scrcpy_" + id);
                    break;
                } catch (ConnectException waiting) {
                    // Android has not bound the scrcpy socket yet.
                }
            }
            if (video == null) throw new IOException("scrcpy server did not start");
            DataInputStream in = input(video);
            in.readFully(new byte[65]); // dummy byte and device name
            if (in.readInt() != 0x68323634) throw new IOException("H.264 capture unavailable");
            readFrames(in, frame -> {
                if (frame[0] == 2) deadline.cancel(false);
                output.accept(frame);
            });
        } finally {
            deadline.cancel(false);
            close();
        }
    }

    // Match the desktop decoder's config/key/delta messages.
    static void readFrames(DataInputStream in, Consumer<byte[]> output) throws IOException {
        byte[] config = new byte[0];
        while (true) {
            long flags = in.readLong();
            int size = in.readInt();
            if (flags < 0) continue; // session dimensions come from the decoded frame
            if (size <= 0 || size > 4194304) throw new IOException("Invalid video packet");
            if ((flags & (1L << 62)) != 0) {
                config = new byte[size];
                in.readFully(config);
                int i = 0;
                while (i + 6 < size && !(config[i] == 0 && config[i+1] == 0 && config[i+2] == 1
                        && (config[i+3] & 31) == 7)) i++;
                if (i + 6 >= size) throw new IOException("Missing H.264 parameters");
                output.accept(String.format(Locale.ROOT, "\001avc1.%02x%02x%02x",
                    config[i+4], config[i+5], config[i+6]).getBytes(UTF_8));
                continue;
            }
            byte[] frame = new byte[9 + config.length + size];
            ByteBuffer.wrap(frame).put((byte)((flags & (1L << 61)) != 0 ? 2 : 3))
                .putLong(flags & ((1L << 61) - 1)).put(config);
            in.readFully(frame, 9 + config.length, size);
            config = new byte[0];
            output.accept(frame);
        }
    }
}
