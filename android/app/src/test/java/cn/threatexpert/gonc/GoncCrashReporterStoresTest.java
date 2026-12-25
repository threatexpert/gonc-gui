package cn.threatexpert.gonc;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** A null context keeps the reporter on the stores opened from the test folder. */
public class GoncCrashReporterStoresTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private File log;
    private File temp;

    @Before
    public void setUp() throws Exception {
        closeStores();
        log = new File(folder.getRoot(), "gonc_diagnostics.log");
        temp = new File(folder.getRoot(), "gonc_diagnostics.log.tmp");
    }

    @After
    public void tearDown() throws Exception {
        closeStores();
    }

    @Test
    public void startupKeepsTheOldLogWhenItCannotBeRewritten() throws Exception {
        write(log, System.currentTimeMillis() + " info before restart\n");
        assertTrue(temp.mkdir());

        GoncCrashReporter.openStoresLocked(folder.getRoot());
        GoncCrashReporter.appendLog(null, "info", "after restart");

        String text = read(log);
        assertTrue(text.contains("info before restart\n"));
        assertTrue(text.contains("info after restart\n"));
    }

    @Test
    public void reopeningTheLogReusesTheOtherOpenFiles() throws Exception {
        GoncCrashReporter.openStoresLocked(folder.getRoot());
        GoncCrashReporter.recordNonFatal(null, "first", null);
        Object crashStore = field("crashStore").get(null);
        Object stageStore = field("stageStore").get(null);
        Closeable out = (Closeable) field("diagnosticsOut").get(null);
        assertNotNull(crashStore);
        assertNotNull(stageStore);

        out.close();
        field("diagnosticsOut").set(null, null);
        GoncCrashReporter.openStoresLocked(folder.getRoot());

        assertSame(crashStore, field("crashStore").get(null));
        assertSame(stageStore, field("stageStore").get(null));
        assertNotNull(field("diagnosticsOut").get(null));
        assertNotSame(out, field("diagnosticsOut").get(null));
        assertTrue(GoncCrashReporter.lastCrash(null).contains("first"));
    }

    @Test
    public void failedCompactionWaitsForTheLogToGrowBeforeTryingAgain() throws Exception {
        GoncCrashReporter.openStoresLocked(folder.getRoot());
        // An empty folder at the temporary path fails the attempt, which then removes it.
        assertTrue(temp.mkdir());
        String line = repeat('x', 1000);
        for (int i = 0; i < 200 && temp.exists(); i++) {
            GoncCrashReporter.appendLog(null, "info", line);
        }
        assertFalse("the full log must have been compacted at some point", temp.exists());
        long sizeAtFailure = log.length();
        assertTrue(sizeAtFailure > 96000);

        assertTrue(temp.mkdir());
        GoncCrashReporter.appendLog(null, "info", "short line");
        assertTrue("one more line must not start another attempt", temp.exists());

        for (int i = 0; i < 20 && temp.exists(); i++) {
            GoncCrashReporter.appendLog(null, "info", line);
        }
        assertFalse("it must try again once the log has grown", temp.exists());
        assertTrue(log.length() > sizeAtFailure + 8 * 1024);
        assertEquals("no line may be lost by failed attempts",
                1, count(read(log), "info short line\n"));
    }

    private static void closeStores() throws Exception {
        List<String> names = Arrays.asList("diagnosticsOut", "crashStore", "stageStore");
        for (String name : names) {
            Closeable open = (Closeable) field(name).get(null);
            if (open != null) {
                open.close();
            }
            field(name).set(null, null);
        }
    }

    private static Field field(String name) throws Exception {
        Field field = GoncCrashReporter.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static int count(String text, String part) {
        int found = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
            found++;
        }
        return found;
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void write(File file, String content) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
