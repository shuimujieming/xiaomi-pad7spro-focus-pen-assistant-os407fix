package com.dsh.styluslogger;

import android.content.Context;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Creates one self-contained directory per run. JSONL is written by a dedicated
 * thread so disk I/O does not sit in the stylus event dispatch path.
 */
final class SessionRecorder {
    static final String APP_VERSION = "1.6.5";
    private static final String END = "\u0000__STYLUS_LOGGER_END__";

    final File dir;
    final File eventsFile;
    final File rawFile;
    final File rootInfoFile;
    final File inputDevicesFile;
    final String id;

    private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(500000);
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final CountDownLatch done = new CountDownLatch(1);
    private final Thread writer;
    private volatile boolean closing = false;
    private volatile String ioError = "";

    SessionRecorder(Context context) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File base = context.getExternalFilesDir("sessions");
        if (base == null) base = new File(context.getFilesDir(), "sessions");
        String baseId = "session_" + stamp;
        String candidateId = baseId;
        File candidateDir = new File(base, candidateId);
        int suffix = 2;
        // Even two recordings started within the same wall-clock second must
        // get separate folders/files. Never append to or overwrite a previous run.
        while (candidateDir.exists()) {
            candidateId = baseId + "_" + suffix++;
            candidateDir = new File(base, candidateId);
        }
        id = candidateId;
        dir = candidateDir;
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建记录目录: " + dir);
        }
        eventsFile = new File(dir, "session.jsonl");
        rawFile = new File(dir, "raw_getevent.txt");
        rootInfoFile = new File(dir, "root_info.txt");
        inputDevicesFile = new File(dir, "input_devices.txt");
        writer = new Thread(this::writeLoop, "stylus-session-writer");
        writer.setDaemon(true);
        writer.start();
    }

    void log(String jsonLine) {
        if (closing || jsonLine == null) return;
        if (!queue.offer(jsonLine)) {
            dropped.incrementAndGet();
        } else {
            enqueued.incrementAndGet();
        }
    }

    long droppedCount() {
        return dropped.get();
    }

    long writtenCount() {
        return written.get();
    }

    String ioError() {
        return ioError;
    }

    void close() {
        if (closing) return;
        closing = true;
        queue.offer(END);
        try {
            if (!done.await(15, TimeUnit.SECONDS)) {
                ioError = "writer close timeout";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ioError = "writer close interrupted";
        }
    }

    private void writeLoop() {
        try (BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(eventsFile, true), StandardCharsets.UTF_8),
                128 * 1024)) {
            while (true) {
                String line = queue.take();
                if (line == END) break;
                out.write(line);
                out.newLine();
                long count = written.incrementAndGet();
                if ((count & 63L) == 0) out.flush();
            }
            out.flush();
        } catch (Throwable t) {
            ioError = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
        } finally {
            done.countDown();
        }
    }
}
