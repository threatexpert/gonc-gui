package cn.threatexpert.gonc;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class GoncCrashReporter {
    private static final String DIAGNOSTICS_FILE = "gonc_diagnostics.log";
    private static final String LAST_CRASH_FILE = "gonc_last_crash.txt";
    private static final String LAST_STAGE_FILE = "gonc_last_stage.txt";
    private static final int MAX_DIAGNOSTICS_CHARS = 24000;
    private static final int MAX_DIAGNOSTICS_LINES = 240;
    private static final int MAX_DIAGNOSTICS_DISK_BYTES = MAX_DIAGNOSTICS_CHARS * 4;
    private static final int COMPACT_RETRY_BYTES = 8 * 1024;
    private static final int MAX_ACTIVITY_LOG_LINES_IN_REPORT = 120;
    private static final int MAX_EXIT_REASONS = 5;
    private static final long MAX_DIAGNOSTICS_AGE_MS = 24L * 60L * 60L * 1000L;

    private static final Object LOCK = new Object();
    private static boolean installed;
    private static Context appContext;
    private static File diagnosticsFileRef;
    private static FileOutputStream diagnosticsOut;
    private static long diagnosticsDiskBytes;
    private static long compactAboveBytes = MAX_DIAGNOSTICS_DISK_BYTES;
    private static RandomAccessFile crashStore;
    private static RandomAccessFile stageStore;
    private static String lastCrash = "";
    private static String lastStage = "";
    private static final List<String> diagnostics = new ArrayList<>();

    private GoncCrashReporter() {
    }

    static void install(Context context) {
        Context application = context.getApplicationContext();
        synchronized (LOCK) {
            appContext = application;
            if (installed) {
                if (diagnosticsOut == null || crashStore == null || stageStore == null) {
                    prepareStoresLocked(application);
                }
                return;
            }
            prepareStoresLocked(application);
            installed = true;
        }
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            recordCrash(application, thread, error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    static void stage(Context context, String stage) {
        ensureReady(context);
        synchronized (LOCK) {
            lastStage = stage == null ? "" : stage;
            writeRandomLocked(stageStore, lastStage);
        }
        appendLog(context, "stage", stage);
    }

    static void appendLog(Context context, String level, String message) {
        if (message == null || message.trim().isEmpty()) {
            return;
        }
        ensureReady(context);
        String line = System.currentTimeMillis()
                + " "
                + (level == null ? "info" : level)
                + " "
                + message
                + "\n";
        synchronized (LOCK) {
            diagnostics.add(line.substring(0, line.length() - 1));
            trimDiagnosticsListLocked();
            if (diagnosticsOut != null) {
                try {
                    byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
                    diagnosticsOut.write(bytes);
                    diagnosticsOut.flush();
                    diagnosticsDiskBytes += bytes.length;
                    if (diagnosticsDiskBytes > compactAboveBytes && diagnosticsFileRef != null) {
                        compactDiagnosticsFileLocked();
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    static void recordNonFatal(Context context, String message, Throwable error) {
        ensureReady(context);
        StringBuilder builder = new StringBuilder();
        builder.append("Non-fatal VPN error");
        if (message != null && !message.trim().isEmpty()) {
            builder.append(": ").append(message.trim());
        }
        builder.append('\n').append("Stage: ").append(lastStage(context)).append('\n');
        if (error != null) {
            builder.append(stackTrace(error));
        }
        synchronized (LOCK) {
            lastCrash = builder.toString();
            writeRandomLocked(crashStore, lastCrash);
        }
        appendLog(context, "error", builder.toString());
    }

    static String lastCrash(Context context) {
        ensureReady(context);
        synchronized (LOCK) {
            return lastCrash == null ? "" : lastCrash;
        }
    }

    static void clearLastCrash(Context context) {
        ensureReady(context);
        synchronized (LOCK) {
            lastCrash = "";
            writeRandomLocked(crashStore, "");
        }
    }

    static void clearDiagnostics(Context context) {
        ensureReady(context);
        synchronized (LOCK) {
            diagnostics.clear();
            lastStage = "";
            writeRandomLocked(stageStore, "");
            if (diagnosticsOut != null) {
                try {
                    diagnosticsOut.getChannel().truncate(0);
                    diagnosticsOut.flush();
                    diagnosticsDiskBytes = 0L;
                    compactAboveBytes = MAX_DIAGNOSTICS_DISK_BYTES;
                } catch (IOException ignored) {
                }
            }
        }
    }

    static String diagnostics(Context context, List<String> activityLogs) {
        ensureReady(context);
        String stage;
        String crash;
        List<String> persistent;
        synchronized (LOCK) {
            stage = lastStage == null ? "" : lastStage;
            crash = lastCrash == null ? "" : lastCrash;
            persistent = new ArrayList<>(diagnostics);
        }

        StringBuilder builder = new StringBuilder();
        builder.append("Gonc Android diagnostics\n");
        builder.append("Stage: ").append(stage).append('\n');
        builder.append("Last crash:\n");
        builder.append(crash.trim().isEmpty() ? "-" : crash).append('\n');
        String exitSummary = recentExitSummary(context);
        if (!exitSummary.isEmpty()) {
            builder.append("\nRecent process exits:\n");
            builder.append(exitSummary);
        }
        builder.append("\nPersistent diagnostics:\n");
        if (persistent.isEmpty()) {
            builder.append("-");
        } else {
            for (String line : persistent) {
                builder.append(line).append('\n');
            }
        }
        builder.append('\n');
        builder.append("\nCurrent activity log:\n");
        if (activityLogs == null || activityLogs.isEmpty()) {
            builder.append("-");
        } else {
            int start = Math.max(0, activityLogs.size() - MAX_ACTIVITY_LOG_LINES_IN_REPORT);
            for (int i = start; i < activityLogs.size(); i++) {
                String line = activityLogs.get(i);
                builder.append(line).append('\n');
            }
        }
        return builder.toString();
    }

    private static void ensureReady(Context context) {
        synchronized (LOCK) {
            if (appContext == null && context != null) {
                appContext = context.getApplicationContext();
            }
            if (appContext != null && diagnosticsOut == null) {
                prepareStoresLocked(appContext);
            }
        }
    }

    private static void prepareStoresLocked(Context context) {
        openStoresLocked(context.getFilesDir());
    }

    /** Opens the stores that are not open yet. Open ones are kept, so a retry leaks nothing. */
    static void openStoresLocked(File dir) {
        if (diagnosticsOut == null) {
            openDiagnosticsLocked(new File(dir, DIAGNOSTICS_FILE));
        }
        if (crashStore == null) {
            File crashFile = new File(dir, LAST_CRASH_FILE);
            try {
                // The thread, stage and exception come first, so keep the start of a long report.
                lastCrash = readHeadUtf8(crashFile, MAX_DIAGNOSTICS_CHARS * 2);
                crashStore = new RandomAccessFile(crashFile, "rw");
            } catch (IOException ignored) {
            }
        }
        if (stageStore == null) {
            File stageFile = new File(dir, LAST_STAGE_FILE);
            try {
                lastStage = readTailUtf8(stageFile, MAX_DIAGNOSTICS_CHARS).trim();
                stageStore = new RandomAccessFile(stageFile, "rw");
            } catch (IOException ignored) {
            }
        }
    }

    private static void openDiagnosticsLocked(File file) {
        diagnosticsFileRef = file;
        try {
            String trimmed = trimDiagnostics(readTailUtf8(file, MAX_DIAGNOSTICS_CHARS * 2));
            try {
                replaceText(file, trimmed);
            } catch (IOException ignored) {
                // Keep appending to the untrimmed log rather than losing it.
            }
            diagnosticsDiskBytes = file.length();
            compactAboveBytes = MAX_DIAGNOSTICS_DISK_BYTES;
            diagnostics.clear();
            for (String line : trimmed.split("\n")) {
                if (!line.trim().isEmpty()) {
                    diagnostics.add(line);
                }
            }
            diagnosticsOut = new FileOutputStream(file, true);
        } catch (IOException ignored) {
        }
    }

    private static void compactDiagnosticsFileLocked() {
        String compact = joinTrimmed(diagnostics);
        try {
            replaceText(diagnosticsFileRef, compact);
        } catch (IOException ignored) {
            // The old log and its open stream are untouched. Let the log grow a little
            // before trying again, so full storage does not cost an attempt per line.
            compactAboveBytes = diagnosticsDiskBytes + COMPACT_RETRY_BYTES;
            return;
        }
        compactAboveBytes = MAX_DIAGNOSTICS_DISK_BYTES;
        diagnosticsDiskBytes = compact.getBytes(StandardCharsets.UTF_8).length;
        FileOutputStream previous = diagnosticsOut;
        // Stays null if reopening fails, so ensureReady() opens the log again.
        diagnosticsOut = null;
        try {
            previous.close();
        } catch (IOException ignored) {
        }
        try {
            diagnosticsOut = new FileOutputStream(diagnosticsFileRef, true);
        } catch (IOException ignored) {
        }
    }

    /** Replaces the file in one step, leaving the original intact if writing fails. */
    static void replaceText(File file, String value) throws IOException {
        File temp = new File(file.getPath() + ".tmp");
        try {
            writeText(temp, value);
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            temp.delete();
            throw error;
        }
    }

    private static String recentExitSummary(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "";
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return "";
            }
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(
                    context.getPackageName(), 0, MAX_EXIT_REASONS);
            if (exits == null || exits.isEmpty()) {
                return "";
            }
            StringBuilder out = new StringBuilder();
            for (ApplicationExitInfo info : exits) {
                out.append(info.getTimestamp())
                        .append(" ")
                        .append(exitReasonLabel(info.getReason()))
                        .append(" status=").append(info.getStatus())
                        .append(" pss=").append(info.getPss() / 1024).append("MB")
                        .append(" rss=").append(info.getRss() / 1024).append("MB");
                String desc = info.getDescription();
                if (desc != null && !desc.trim().isEmpty()) {
                    out.append(" desc=").append(desc.trim().replace('\n', ' '));
                }
                out.append('\n');
            }
            return out.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String exitReasonLabel(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF:
                return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED:
                return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY:
                return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH:
                return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
                return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR:
                return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "INIT_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE:
                return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "EXCESSIVE_RESOURCE";
            case ApplicationExitInfo.REASON_USER_REQUESTED:
                return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED:
                return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED:
                return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER:
                return "OTHER";
            default:
                return String.format(Locale.ROOT, "REASON_%d", reason);
        }
    }

    private static String trimDiagnostics(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String[] lines = raw.split("\n");
        long cutoff = System.currentTimeMillis() - MAX_DIAGNOSTICS_AGE_MS;
        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            if (kept.size() >= MAX_DIAGNOSTICS_LINES) {
                kept.remove(0);
            }
            long timestamp = parseTimestamp(line);
            if (timestamp <= 0 || timestamp >= cutoff) {
                kept.add(line);
            }
        }
        return joinTrimmed(kept);
    }

    private static void trimDiagnosticsListLocked() {
        long cutoff = System.currentTimeMillis() - MAX_DIAGNOSTICS_AGE_MS;
        for (int i = diagnostics.size() - 1; i >= 0; i--) {
            long timestamp = parseTimestamp(diagnostics.get(i));
            if (timestamp > 0 && timestamp < cutoff) {
                diagnostics.remove(i);
            }
        }
        while (diagnostics.size() > MAX_DIAGNOSTICS_LINES) {
            diagnostics.remove(0);
        }
        while (joinTrimmed(diagnostics).length() > MAX_DIAGNOSTICS_CHARS && diagnostics.size() > 1) {
            diagnostics.remove(0);
        }
    }

    private static String joinTrimmed(List<String> lines) {
        StringBuilder builder = new StringBuilder();
        int start = 0;
        while (start < lines.size()) {
            builder.setLength(0);
            for (int i = start; i < lines.size(); i++) {
                builder.append(lines.get(i)).append('\n');
            }
            if (builder.length() <= MAX_DIAGNOSTICS_CHARS || start == lines.size() - 1) {
                return builder.length() <= MAX_DIAGNOSTICS_CHARS
                        ? builder.toString()
                        : builder.substring(builder.length() - MAX_DIAGNOSTICS_CHARS);
            }
            start++;
        }
        return "";
    }

    private static long parseTimestamp(String line) {
        int space = line.indexOf(' ');
        if (space <= 0) {
            return -1L;
        }
        try {
            return Long.parseLong(line.substring(0, space));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static void recordCrash(Context context, Thread thread, Throwable error) {
        ensureReady(context);
        StringBuilder builder = new StringBuilder();
        builder.append("Thread: ").append(thread == null ? "-" : thread.getName()).append('\n');
        builder.append("Stage: ").append(lastStage(context)).append('\n');
        builder.append(stackTrace(error));
        synchronized (LOCK) {
            lastCrash = builder.toString();
            writeRandomLocked(crashStore, lastCrash);
        }
        appendLog(context, "fatal", builder.toString());
    }

    private static String lastStage(Context context) {
        ensureReady(context);
        synchronized (LOCK) {
            return lastStage == null ? "" : lastStage;
        }
    }

    private static String stackTrace(Throwable error) {
        if (error == null) {
            return "";
        }
        StringWriter out = new StringWriter();
        error.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    static String readHeadUtf8(File file, int maxBytes) throws IOException {
        if (file == null || !file.exists() || maxBytes <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            return readUtf8(raf, 0L, (int) Math.min(raf.length(), maxBytes));
        }
    }

    static String readTailUtf8(File file, int maxBytes) throws IOException {
        if (file == null || !file.exists() || maxBytes <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long offset = Math.max(0L, length - maxBytes);
            String text = readUtf8(raf, offset, (int) (length - offset));
            if (offset > 0) {
                int newline = text.indexOf('\n');
                if (newline >= 0 && newline + 1 < text.length()) {
                    return text.substring(newline + 1);
                }
            }
            return text;
        }
    }

    private static String readUtf8(RandomAccessFile raf, long offset, int toRead) throws IOException {
        byte[] data = new byte[toRead];
        raf.seek(offset);
        int total = 0;
        while (total < toRead) {
            int n = raf.read(data, total, toRead - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return new String(data, 0, total, StandardCharsets.UTF_8);
    }

    private static void writeText(File file, String value) throws IOException {
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void writeRandomLocked(RandomAccessFile file, String value) {
        if (file == null) {
            return;
        }
        try {
            file.seek(0);
            file.setLength(0);
            file.write((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }
}
