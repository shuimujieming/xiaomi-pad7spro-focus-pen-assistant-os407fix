package com.dsh.styluslogger;

import android.app.Activity;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort, root-only capture of the kernel input stream from the Novatek
 * pen node. The app-level MotionEvent recorder is fully independent of this.
 */
final class RawInputCapture {
    private static final Pattern ADD_DEVICE = Pattern.compile("/dev/input/event\\d+");
    static final String PID_FILE = "/data/local/tmp/stylusfix/raw_getevent.pid";

    private final Activity activity;
    private final SessionRecorder recorder;
    private volatile boolean stopRequested = false;
    private volatile Process captureProcess;
    private volatile Thread thread;
    private volatile String status = "not_started";
    private volatile long rawLines = 0L;

    RawInputCapture(Activity activity, SessionRecorder recorder) {
        this.activity = activity;
        this.recorder = recorder;
    }

    void start() {
        thread = new Thread(this::runCapture, "stylus-raw-input");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        stopRequested = true;
        killTrackedGetevent();
        Process process = captureProcess;
        if (process != null) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
        }
        Thread worker = thread;
        if (worker != null && worker != Thread.currentThread()) {
            try {
                worker.join(1800L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (process != null && process.isAlive()) {
                try {
                    process.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
        killTrackedGetevent();
    }

    static void killTrackedGetevent() {
        try {
            RootShell.run("if [ -f " + PID_FILE + " ]; then "
                    + "p=$(cat " + PID_FILE + " 2>/dev/null); "
                    + "if [ -n \"$p\" ] && [ \"$(cat /proc/$p/comm 2>/dev/null)\" = \"getevent\" ]; then "
                    + "kill -TERM \"$p\" 2>/dev/null; sleep 0.1; kill -KILL \"$p\" 2>/dev/null; "
                    + "fi; rm -f " + PID_FILE + "; fi");
        } catch (Throwable ignored) {
        }
    }

    String status() {
        return status;
    }

    long rawLines() {
        return rawLines;
    }

    private void runCapture() {
        try {
            String id = suExec("id");
            if (id == null || !id.contains("uid=0")) {
                status = "no_root";
                logStatus(false, "su 未返回 uid=0", "", "", 0);
                return;
            }

            String info = suExec("id; echo '--- uname ---'; uname -a; "
                    + "echo '--- props ---'; getprop ro.product.model; getprop ro.build.display.id; "
                    + "getprop ro.mi.os.version.name; getprop ro.mi.os.version.incremental; "
                    + "echo '--- proc nvt ---'; ls -l /proc/nvt* 2>&1; "
                    + "echo '--- fw ---'; cat /proc/nvt_fw_version 2>&1 | head -n 30; "
                    + "echo '--- power supply ---'; ls /sys/class/power_supply 2>&1; "
                    + "echo '--- touch driver log tail ---'; "
                    + "dmesg 2>&1 | grep -iE 'Power_supply_event|nvt_power|nvt_fw_fd|NVTSPI|NVTCapacitivePen' | tail -n 200");
            writeText(recorder.rootInfoFile, info == null ? "" : info);

            String listing = suExec("getevent -lp");
            writeText(recorder.inputDevicesFile, listing == null ? "" : listing);
            DeviceInfo chosen = pickPenDevice(listing);
            if (chosen == null) {
                status = "no_pen_node";
                logStatus(false, "getevent -lp 中未找到触控笔输入节点", "", "", 0);
                return;
            }
            if (stopRequested) {
                status = "stopped_before_capture";
                logStatus(false, "session stopped before raw capture began", chosen.node, chosen.name, 0);
                return;
            }

            killTrackedGetevent();
            status = "capturing";
            logStatus(true, "capturing", chosen.node, chosen.name, 0);
            String captureCmd = "mkdir -p /data/local/tmp/stylusfix && echo $$ > " + PID_FILE
                    + " && exec getevent -lt " + chosen.node;
            Process process = new ProcessBuilder("su", "-c", captureCmd)
                    .redirectErrorStream(true).start();
            captureProcess = process;
            long count = 0L;
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8), 64 * 1024);
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(new FileOutputStream(recorder.rawFile, true), StandardCharsets.UTF_8),
                         64 * 1024)) {
                String line;
                while (!stopRequested && (line = in.readLine()) != null) {
                    out.write(line);
                    out.newLine();
                    count++;
                    rawLines = count;
                    if ((count & 63L) == 0) out.flush();
                }
                out.flush();
            } finally {
                killTrackedGetevent();
            }
            status = stopRequested ? "stopped" : "ended";
            logStatus(count > 0, status, chosen.node, chosen.name, count);
        } catch (Throwable t) {
            status = "error_" + t.getClass().getSimpleName();
            logStatus(false, t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()), "", "", rawLines);
        }
    }

    private String suExec(String command) throws Exception {
        Process process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
        String output;
        try (InputStream in = process.getInputStream()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                bytes.write(buffer, 0, n);
                if (bytes.size() > 2 * 1024 * 1024) break;
            }
            output = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
        process.waitFor();
        return output;
    }

    private static final class DeviceInfo {
        String node = "";
        String name = "";
        final StringBuilder block = new StringBuilder();
    }

    private static DeviceInfo pickPenDevice(String listing) {
        if (listing == null) return null;
        List<DeviceInfo> devices = new ArrayList<>();
        DeviceInfo current = null;
        for (String rawLine : listing.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.startsWith("add device")) {
                Matcher matcher = ADD_DEVICE.matcher(trimmed);
                if (matcher.find()) {
                    current = new DeviceInfo();
                    current.node = matcher.group();
                    devices.add(current);
                }
            }
            if (current != null) {
                current.block.append(rawLine).append('\n');
                if (trimmed.startsWith("name:")) {
                    int first = rawLine.indexOf('"');
                    int last = rawLine.lastIndexOf('"');
                    if (first >= 0 && last > first) current.name = rawLine.substring(first + 1, last);
                }
            }
        }
        // Prefer exact Pro pen node (NVTCapacitivePenP81c) with 16383 pressure range.
        // If both real hardware node and a higher-numbered virtual uinput node exist,
        // prefer the lowest event index (real hardware node) so raw capture stays raw.
        DeviceInfo bestP81c = null;
        int bestP81cNum = Integer.MAX_VALUE;
        for (DeviceInfo info : devices) {
            if ("NVTCapacitivePenP81c".equals(info.name) && info.block.indexOf("ABS_PRESSURE") >= 0) {
                int num = eventNumberOf(info.node);
                if (bestP81c == null || num < bestP81cNum) {
                    bestP81c = info;
                    bestP81cNum = num;
                }
            }
        }
        if (bestP81c != null) return bestP81c;
        for (DeviceInfo info : devices) {
            String lower = info.name.toLowerCase(Locale.US);
            if ((lower.contains("nvtcapacitivepen") || lower.contains("stylus") || lower.contains("pen"))
                    && info.block.indexOf("ABS_PRESSURE") >= 0
                    && info.block.indexOf("max 16383") >= 0) {
                return info;
            }
        }
        for (DeviceInfo info : devices) {
            String lower = info.name.toLowerCase(Locale.US);
            if ((lower.contains("nvtcapacitivepen") || lower.contains("stylus") || lower.contains("pen"))
                    && (info.block.indexOf("ABS_PRESSURE") >= 0 || info.block.indexOf("BTN_TOOL_PEN") >= 0)) {
                return info;
            }
        }
        for (DeviceInfo info : devices) {
            if (info.block.indexOf("BTN_TOOL_PEN") >= 0 && info.block.indexOf("ABS_PRESSURE") >= 0) {
                return info;
            }
        }
        return null;
    }

    private static int eventNumberOf(String node) {
        if (node == null) return Integer.MAX_VALUE;
        int idx = node.lastIndexOf("event");
        if (idx < 0) return Integer.MAX_VALUE;
        try {
            return Integer.parseInt(node.substring(idx + 5));
        } catch (Throwable ignored) {
            return Integer.MAX_VALUE;
        }
    }

    private synchronized void logStatus(boolean ok, String reason, String node, String name, long lines) {
        long wall = System.currentTimeMillis();
        long mono = SystemClock.elapsedRealtime();
        String json = "{\"type\":\"raw_status\",\"wall\":" + wall + ",\"mono\":" + mono
                + ",\"ok\":" + ok + ",\"status\":" + LogJson.quote(reason)
                + ",\"node\":" + LogJson.quote(node) + ",\"name\":" + LogJson.quote(name)
                + ",\"lines\":" + lines + "}";
        recorder.log(json);
    }

    private static void writeText(File file, String text) {
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8))) {
            writer.write(text);
        } catch (Throwable ignored) {
        }
    }
}
