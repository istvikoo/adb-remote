package com.adbremote.app;

import com.tananaev.adblib.AdbStream;
import org.junit.Test;
import java.io.*;
import java.util.ArrayList;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class MirrorTest {
    private final ByteArrayOutputStream data = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(data);
    private final ArrayList<byte[]> messages = new ArrayList<>();

    private void read() throws IOException {
        Mirror.readFrames(new DataInputStream(new ByteArrayInputStream(data.toByteArray())), messages::add);
    }

    @Test public void readsAcrossAdbPacketsWithoutFetchingForEmptyRead() throws IOException {
        AdbStream stream = new AdbStream(null, 0) {
            private final byte[][] packets = {{(byte) 0xff}, {}, {1, 2, 3}, {4, 5}};
            private int index;

            @Override public byte[] read() throws IOException {
                if (index == packets.length) throw new EOFException();
                return packets[index++];
            }
        };
        DataInputStream in = Mirror.input(stream);
        assertEquals(0, in.read(new byte[0]));
        assertEquals(255, in.read());
        assertEquals(0x01020304, in.readInt());
        assertEquals(5, in.read());
        assertEquals(0, in.read(new byte[0]));
        assertThrows(EOFException.class, in::read);
    }

    @Test public void attachesConfigOnlyToFirstFrame() throws IOException {
        out.writeLong(Long.MIN_VALUE | 960);
        out.writeInt(540);
        byte[] sps = {0, 0, 0, 1, 103, 100, 0, 31};
        out.writeLong(1L << 62);
        out.writeInt(sps.length);
        out.write(sps);
        out.writeLong((1L << 61) | 42);
        out.writeInt(1);
        out.writeByte(5);
        out.writeLong(43);
        out.writeInt(1);
        out.writeByte(6);
        assertThrows(EOFException.class, this::read);
        assertEquals(3, messages.size());
        assertEquals("\001avc1.64001f", new String(messages.get(0), UTF_8));
        assertArrayEquals(new byte[]{2,0,0,0,0,0,0,0,42,0,0,0,1,103,100,0,31,5}, messages.get(1));
        assertArrayEquals(new byte[]{3,0,0,0,0,0,0,0,43,6}, messages.get(2));
    }

    @Test public void rejectsOversizeFrame() throws IOException {
        out.writeLong(0);
        out.writeInt(Integer.MAX_VALUE);
        assertEquals("Invalid video packet", assertThrows(IOException.class, this::read).getMessage());
    }
}
