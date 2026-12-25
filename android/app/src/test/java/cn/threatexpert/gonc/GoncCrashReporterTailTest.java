package cn.threatexpert.gonc;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class GoncCrashReporterTailTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void readTailUtf8RetainsNewestLinesAndDropsLeadingPartialLine() throws Exception {
        File file = folder.newFile("diagnostics.log");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            sb.append(1700000000000L + i).append(" info line-").append(i).append(" payload-xxxxxxxxxxxx\n");
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }

        String tail = GoncCrashReporter.readTailUtf8(file, 512);
        assertFalse("Oldest lines should be dropped", tail.contains("line-0 "));
        assertTrue("Newest line must be retained", tail.contains("line-499 payload-xxxxxxxxxxxx\n"));
        assertTrue("First retained line should start cleanly with timestamp",
                tail.startsWith("1700000000"));
    }

    @Test
    public void readTailUtf8ReturnsFullContentWhenFileWithinLimit() throws Exception {
        File file = folder.newFile("small.log");
        String content = "line1\nline2\n";
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(content, GoncCrashReporter.readTailUtf8(file, 512));
        assertEquals(content, GoncCrashReporter.readHeadUtf8(file, 512));
    }

    @Test
    public void readHeadUtf8KeepsTheExceptionOfALongCrashReport() throws Exception {
        File file = folder.newFile("crash.txt");
        StringBuilder sb = new StringBuilder("Thread: main\nStage: list\njava.lang.StackOverflowError: boom\n");
        for (int i = 0; i < 2000; i++) {
            sb.append("\tat cn.threatexpert.gonc.Example.recurse(Example.java:1)\n");
        }
        write(file, sb.toString());

        String head = GoncCrashReporter.readHeadUtf8(file, 48000);
        assertEquals(48000, head.length());
        assertTrue(head.startsWith("Thread: main\nStage: list\njava.lang.StackOverflowError: boom\n"));
    }

    @Test
    public void replaceTextSwapsTheContentAndLeavesNoTemporaryFile() throws Exception {
        File file = folder.newFile("diagnostics.log");
        write(file, "old\n");

        GoncCrashReporter.replaceText(file, "new\n");

        assertEquals("new\n", GoncCrashReporter.readTailUtf8(file, 512));
        assertFalse(new File(file.getPath() + ".tmp").exists());
    }

    @Test
    public void replaceTextKeepsTheOldContentWhenWritingFails() throws Exception {
        File file = folder.newFile("diagnostics.log");
        write(file, "old\n");
        // A folder at the temporary path makes the write fail, like full storage would.
        assertTrue(new File(file.getPath() + ".tmp").mkdir());

        try {
            GoncCrashReporter.replaceText(file, "new\n");
            fail("replaceText must report the failed write");
        } catch (IOException expected) {
            assertEquals("old\n", GoncCrashReporter.readTailUtf8(file, 512));
        }
    }

    private static void write(File file, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
