package com.adbremote.app;

import org.junit.Test;
import java.util.Base64;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class AdbTaskTest {
    @Test public void keepsFirstStopReasonWhenCleanupRacesCancellation() {
        AdbTask task = new AdbTask();
        assertTrue(task.isRunning());
        task.stop("Stopped");
        task.stop("Finished");
        assertFalse(task.isRunning());
        assertEquals("Stopped", task.error(new java.io.IOException()));
    }

    @Test public void transportsShellTextWithoutReinterpretingIt() {
        String command = "echo 'Привіт' | wc -c";
        String service = AdbTask.service(command);
        assertEquals(service.length(), service.getBytes(UTF_8).length);
        String payload = service.substring(service.indexOf("echo ") + 5, service.indexOf(" |"));
        assertEquals(command, new String(Base64.getDecoder().decode(payload), UTF_8));
    }

    @Test public void rejectsInvalidCommandsBeforeOpeningStream() {
        for (String cmd : new String[]{"  ", "echo\0test", new String(new char[4096]).replace('\0', 'a')})
            assertThrows(IllegalArgumentException.class, () -> AdbTask.service(cmd));
    }
}
