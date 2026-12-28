package com.dsh.styluslogger;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Module 1: reproduce the battery-only hover bug and record evidence.
 * Open -> repeatedly trigger ghost ink / connected strokes on the white canvas
 * -> tap "标记异常" with a finger for obvious events -> stop, save and share TXT.
 * Power state is still sampled as context, but charging is not a test variable.
 */
public final class MainActivity extends Activity implements PowerMonitor.Listener {
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor();
    private TextView statusView;
    private StylusCanvasView canvas;
    private Button saveButton;
    private Button clearButton;
    private Button shareButton;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicLong stylusSamples = new AtomicLong();

    private SessionRecorder recorder;
    private PowerMonitor powerMonitor;
    private RawInputCapture rawInput;
    private boolean recording = false;
    private boolean saving = false;
    private volatile boolean destroyed = false;
    private volatile boolean fixDaemonActive = false;
    private long startMono = 0L;
    private long startWall = 0L;
    private long startUp = 0L;
    private Uri lastReportUri = null;

    // Values last delivered by PowerMonitor; all callbacks are on the main looper.
    private boolean externalPower = false;
    private String plugName = "UNKNOWN";
    private String batteryStatus = "UNKNOWN";
    private int batteryLevel = -1;
    private boolean batteryCharging = false;
    private float refreshHz = 0f;
    private long powerSampleCount = 0L;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            refreshStatus();
            ui.postDelayed(this, 250L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        canvas.setEventListener(this::onStylusMotion);

        // A new recording starts as soon as the screen opens. The same button
        // stops/saves and can also start a fresh session afterwards.
        startSession("app_open");
    }

    private void buildUi() {
        final int barColor = Color.rgb(17, 24, 39);
        getWindow().setStatusBarColor(barColor);
        getWindow().setNavigationBarColor(barColor);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        setContentView(root);

        statusView = new TextView(this);
        statusView.setBackgroundColor(Color.rgb(124, 45, 18));
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(17f);
        statusView.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        statusView.setPadding(dp(22), dp(10), dp(22), dp(10));
        statusView.setText("正在准备记录器…");
        root.addView(statusView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        canvas = new StylusCanvasView(this);
        root.addView(canvas, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(241, 245, 249));
        bar.setPadding(dp(10), dp(7), dp(10), dp(7));

        clearButton = new Button(this);
        clearButton.setText("清空");
        clearButton.setTextSize(16f);
        clearButton.setAllCaps(false);
        clearButton.setOnClickListener(v -> onClearClicked());
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0.16f);
        clearLp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(clearButton, clearLp);

        Button markButton = new Button(this);
        markButton.setText("标记异常");
        markButton.setTextSize(16f);
        markButton.setAllCaps(false);
        markButton.setOnClickListener(v -> onMarkClicked());
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0.22f);
        markLp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(markButton, markLp);

        shareButton = new Button(this);
        shareButton.setText("分享诊断TXT");
        shareButton.setTextSize(15f);
        shareButton.setAllCaps(false);
        shareButton.setEnabled(false);
        shareButton.setAlpha(0.4f);
        shareButton.setOnClickListener(v -> onShareClicked());
        LinearLayout.LayoutParams shareLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0.28f);
        shareLp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(shareButton, shareLp);

        saveButton = new Button(this);
        saveButton.setText("停止并保存");
        saveButton.setTextSize(16f);
        saveButton.setAllCaps(false);
        saveButton.setOnClickListener(v -> {
            if (saving) return;
            if (recording) {
                stopSession("user_stop");
            } else {
                startSession("user_start");
            }
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0.34f);
        saveLp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(saveButton, saveLp);

        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void onClearClicked() {
        canvas.clearCanvas();
        if (recording && recorder != null) {
            recorder.log("{\"type\":\"marker\",\"name\":\"clear_canvas\",\"wall\":" + System.currentTimeMillis()
                    + ",\"mono\":" + SystemClock.elapsedRealtime() + "}");
            refreshStatus();
        }
    }

    private void onShareClicked() {
        if (lastReportUri == null) {
            Toast.makeText(this, "请先完成一次测试并点“停止并保存”，再分享诊断TXT", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, lastReportUri);
            send.putExtra(Intent.EXTRA_SUBJECT, "焦点触控笔诊断报告（请交给分析助手）");
            send.setClipData(ClipData.newRawUri("焦点触控笔诊断报告", lastReportUri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "把诊断报告发给分析助手 / AI"));
        } catch (Throwable t) {
            Toast.makeText(this, "分享面板打开失败，可到“下载/焦点触控笔助手”里找到诊断TXT发送：" + t,
                    Toast.LENGTH_LONG).show();
        }
    }

    private void onMarkClicked() {
        if (!recording || recorder == null) {
            Toast.makeText(this, "当前没有正在进行的记录", Toast.LENGTH_SHORT).show();
            return;
        }
        recorder.log("{\"type\":\"marker\",\"name\":\"symptom_observed\",\"wall\":" + System.currentTimeMillis()
                + ",\"mono\":" + SystemClock.elapsedRealtime() + "}");
        Toast.makeText(this, "已标记：刚出现拉丝 / 隔空出墨 / 明显异常", Toast.LENGTH_SHORT).show();
    }

    private void startSession(String reason) {
        if (recording || saving) return;
        try {
            recorder = new SessionRecorder(this);
        } catch (Throwable t) {
            statusView.setText("无法创建记录目录：" + t);
            return;
        }
        stylusSamples.set(0L);
        powerSampleCount = 0L;
        fixDaemonActive = false;
        startMono = SystemClock.elapsedRealtime();
        startWall = System.currentTimeMillis();
        startUp = SystemClock.uptimeMillis();
        recording = true;
        lastReportUri = null;
        shareButton.setEnabled(false);
        shareButton.setAlpha(0.4f);
        shareButton.setText("分享诊断TXT");
        canvas.clearCanvas();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        saveButton.setEnabled(true);
        saveButton.setAlpha(1f);
        saveButton.setText("停止并保存");
        recorder.log(sessionStartJson(reason));
        logDisplayModes();
        logInputDevices();

        powerMonitor = new PowerMonitor(this, this);
        powerMonitor.start();
        rawInput = new RawInputCapture(this, recorder);
        rawInput.start();
        checkFixDaemonStatusAsync();
        refreshStatus();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
    }

    private void checkFixDaemonStatusAsync() {
        final String bin = RootShell.quote(
                new File(getApplicationInfo().nativeLibraryDir, "libstylusfix.so").getAbsolutePath());
        final String cmd = bin + " --status --run-dir '/data/local/tmp/stylusfix'";
        IO_EXECUTOR.execute(() -> {
            RootShell.Result res = RootShell.run(cmd);
            boolean active = false;
            if (res.output != null) {
                boolean stateRunning = false;
                boolean alive = false;
                for (String rawLine : res.output.split("\\r?\\n")) {
                    String line = rawLine.trim();
                    if (line.equals("state=running")) stateRunning = true;
                    else if (line.equals("process_alive=1")) alive = true;
                }
                active = stateRunning && alive;
            }
            fixDaemonActive = active;
            ui.post(() -> {
                if (!destroyed && recording) refreshStatus();
            });
        });
    }

    private void stopSession(String reason) {
        if (!recording || saving) return;
        recording = false;
        saving = true;
        ui.removeCallbacks(ticker);
        if (powerMonitor != null) {
            powerMonitor.stop();
            powerMonitor = null;
        }
        final SessionRecorder rec = recorder;
        final RawInputCapture raw = rawInput;
        final long duration = Math.max(0L, SystemClock.elapsedRealtime() - startMono);
        final long sampleCount = stylusSamples.get();
        final long powerCount = powerSampleCount;
        final long wall = System.currentTimeMillis();
        final long mono = SystemClock.elapsedRealtime();
        final long up = SystemClock.uptimeMillis();
        final Context appCtx = getApplicationContext();
        rawInput = null;

        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!destroyed) {
            statusView.setBackgroundColor(Color.rgb(55, 65, 81));
            statusView.setText("正在停止记录并生成诊断报告，请稍候…");
            saveButton.setEnabled(false);
            saveButton.setAlpha(0.55f);
            saveButton.setText("正在保存…");
        }

        IO_EXECUTOR.execute(() -> {
            if (raw != null) {
                raw.stop();
            }
            String rawState = raw == null ? "none" : raw.status();
            long rawLineCount = raw == null ? 0L : raw.rawLines();
            rec.log("{\"type\":\"session_stop\",\"wall\":" + wall + ",\"mono\":" + mono
                    + ",\"up\":" + up + ",\"reason\":" + LogJson.quote(reason)
                    + ",\"durationMs\":" + duration + ",\"stylusSamples\":" + sampleCount
                    + ",\"powerSamples\":" + powerCount
                    + ",\"rawState\":" + LogJson.quote(rawState)
                    + ",\"rawLines\":" + rawLineCount
                    + ",\"dropped\":" + rec.droppedCount() + "}");
            rec.close();

            File reportFile = null;
            try {
                reportFile = DiagnosticReport.generate(rec, SessionRecorder.APP_VERSION);
            } catch (Throwable ignored) {
            }
            int exported = 0;
            StringBuilder savedNames = new StringBuilder();
            Uri reportUri = null;
            File[] files = rec.dir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (!file.isFile() || file.length() == 0L) continue;
                    // text/plain is universally accepted by the Downloads
                    // MediaStore on OEM builds; the JSONL content is unchanged.
                    String mime = "text/plain";
                    String displayName = file.getName().equals("session.jsonl")
                            ? "测试原始数据_" + rec.id + ".txt" : file.getName();
                    Uri exportedUri = exportToDownloads(appCtx, rec.id, file, mime, displayName);
                    if (exportedUri != null) {
                        exported++;
                        if (savedNames.length() > 0) savedNames.append("、");
                        savedNames.append(displayName);
                        if (reportFile != null && file.getName().equals(reportFile.getName())) {
                            reportUri = exportedUri;
                        }
                    }
                }
            }

            String ioError = rec.ioError();
            String summary = "■ 已停止并保存\n"
                    + "会话：" + rec.id + "  |  时长 " + formatDuration(duration)
                    + "  |  手写笔采样 " + sampleCount + "  |  掉队 " + rec.droppedCount() + "\n";
            if (fixDaemonActive) {
                summary += "⚠ 提醒：本次记录期间“离屏修复”处于开启状态，内核日志为空且录到的是修复后轨迹；如需复现原厂问题请先去模块二点“停止修复”。\n";
            }
            if (exported > 0) {
                summary += "已导出到 下载/焦点触控笔助手/测试记录/" + rec.id + "：\n" + savedNames + "\n";
            } else {
                summary += "导出到下载目录失败；原始文件仍在应用目录：" + rec.dir + "\n";
            }
            if (reportFile != null) {
                summary += "已生成本次专属的新文件《" + reportFile.getName() + "》。用指腹点下方“分享诊断TXT”，"
                        + "发给分析助手/AI，让它分析原因并给出三个参数建议值。\n";
            } else {
                summary += "诊断TXT生成失败，但原始记录仍在。\n";
            }
            if (ioError != null && !ioError.isEmpty()) summary += "写入警告：" + ioError + "\n";
            summary += "需要重新测试就点“开始新记录”。";

            final String finalSummary = summary;
            final Uri finalReportUri = reportUri;
            ui.post(() -> {
                saving = false;
                if (destroyed) return;
                statusView.setBackgroundColor(Color.rgb(55, 65, 81));
                statusView.setText(finalSummary);
                saveButton.setEnabled(true);
                saveButton.setAlpha(1f);
                saveButton.setText("开始新记录");
                lastReportUri = finalReportUri;
                shareButton.setEnabled(lastReportUri != null);
                shareButton.setAlpha(lastReportUri != null ? 1f : 0.4f);
            });
        });
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacks(ticker);
        if (recording) stopSession("activity_destroy");
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (recording) stopSession("back_pressed");
        super.onBackPressed();
    }

    private void onStylusMotion(MotionEvent event) {
        if (!recording || recorder == null) return;
        long rx = SystemClock.elapsedRealtime();
        long rxUp = SystemClock.uptimeMillis();
        long wall = System.currentTimeMillis();
        int logged = 0;
        int pointerCount = event.getPointerCount();
        int historySize = event.getHistorySize();

        // Historical samples first, then the current sample: same chronological
        // order in which the hardware produced them.
        for (int h = 0; h < historySize; h++) {
            long eventTime = event.getHistoricalEventTime(h);
            for (int p = 0; p < pointerCount; p++) {
                int tool = event.getToolType(p);
                if (!isPenTool(tool)) continue;
                logged += appendSample(event, p, h, true, MotionEvent.ACTION_MOVE, eventTime, rx, rxUp, wall);
            }
        }
        long eventTime = event.getEventTime();
        int action = event.getActionMasked();
        for (int p = 0; p < pointerCount; p++) {
            int tool = event.getToolType(p);
            if (!isPenTool(tool)) continue;
            logged += appendSample(event, p, -1, false, action, eventTime, rx, rxUp, wall);
        }
        // appendSample() advances stylusSamples once per stored sample.
    }

    private int appendSample(MotionEvent event, int pointerIndex, int historyPos, boolean historical,
                             int actionCode, long eventTime, long rx, long rxUp, long wall) {
        boolean hist = historyPos >= 0;
        float x = hist ? event.getHistoricalX(pointerIndex, historyPos) : event.getX(pointerIndex);
        float y = hist ? event.getHistoricalY(pointerIndex, historyPos) : event.getY(pointerIndex);
        float pressure = hist ? event.getHistoricalPressure(pointerIndex, historyPos) : event.getPressure(pointerIndex);
        float size = hist ? event.getHistoricalSize(pointerIndex, historyPos) : event.getSize(pointerIndex);
        float distance = hist
                ? event.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, pointerIndex, historyPos)
                : event.getAxisValue(MotionEvent.AXIS_DISTANCE, pointerIndex);
        // Android exposes a single AXIS_TILT to apps. The per-axis ABS_TILT_X/Y
        // values remain available in the optional raw getevent capture.
        float tilt = hist
                ? event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIndex, historyPos)
                : event.getAxisValue(MotionEvent.AXIS_TILT, pointerIndex);
        float orientation = hist
                ? event.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, pointerIndex, historyPos)
                : event.getAxisValue(MotionEvent.AXIS_ORIENTATION, pointerIndex);

        int tool = event.getToolType(pointerIndex);
        String toolName = tool == MotionEvent.TOOL_TYPE_ERASER ? "ERASER" : "STYLUS";
        int deviceId = event.getDeviceId();
        InputDevice device = InputDevice.getDevice(deviceId);
        String deviceName = device == null ? "" : device.getName();
        long seq = stylusSamples.incrementAndGet();

        StringBuilder b = new StringBuilder(520);
        b.append("{\"type\":\"st\",\"seq\":").append(seq)
                .append(",\"wall\":").append(wall)
                .append(",\"rx\":").append(rx)
                .append(",\"t\":").append(eventTime)
                // Both values use CLOCK_MONOTONIC (uptimeMillis). rx stays
                // elapsedRealtime for aligning with power samples.
                .append(",\"age\":").append(Math.max(0L, rxUp - eventTime))
                .append(",\"dt\":").append(event.getDownTime())
                .append(",\"hist\":").append(hist)
                .append(",\"action\":").append(LogJson.quote(hist ? "MOVE" : actionName(actionCode)))
                .append(",\"ac\":").append(actionCode)
                .append(",\"ptr\":").append(pointerIndex)
                .append(",\"pid\":").append(event.getPointerId(pointerIndex))
                .append(",\"pc\":").append(event.getPointerCount())
                .append(",\"tool\":").append(LogJson.quote(toolName))
                .append(",\"x\":").append(LogJson.num(x))
                .append(",\"y\":").append(LogJson.num(y))
                .append(",\"p\":").append(LogJson.num(pressure))
                .append(",\"size\":").append(LogJson.num(size))
                .append(",\"dist\":").append(LogJson.num(distance))
                .append(",\"tilt\":").append(LogJson.num(tilt))
                .append(",\"ori\":").append(LogJson.num(orientation))
                .append(",\"bs\":").append(event.getButtonState())
                .append(",\"ab\":").append(event.getActionButton())
                .append(",\"meta\":").append(event.getMetaState())
                .append(",\"flags\":").append(event.getFlags())
                .append(",\"edge\":").append(event.getEdgeFlags())
                .append(",\"src\":").append(event.getSource())
                .append(",\"dev\":").append(deviceId)
                .append(",\"devName\":").append(LogJson.quote(deviceName))
                .append('}');
        recorder.log(b.toString());
        return 1;
    }

    @Override
    public void onPowerSnapshot(String json, boolean externalPower, String plugName,
                                String statusName, int level, boolean charging,
                                float refreshHz, long sampleCount) {
        this.externalPower = externalPower;
        this.plugName = plugName;
        this.batteryStatus = statusName;
        this.batteryLevel = level;
        this.batteryCharging = charging;
        this.refreshHz = refreshHz;
        this.powerSampleCount = sampleCount;
        if (recorder != null) recorder.log(json);
        refreshStatus();
    }

    private void refreshStatus() {
        if (!recording || recorder == null || destroyed) return;
        if (externalPower || fixDaemonActive) {
            // Orange warning: external power or active repair daemon invalidates
            // raw bug reproduction for module 1.
            statusView.setBackgroundColor(Color.rgb(180, 83, 9));
        } else {
            statusView.setBackgroundColor(Color.rgb(124, 45, 18));
        }
        long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - startMono);
        String power = externalPower
                ? "⚠ 已接外部电源[" + plugName + "]：测试请拔掉充电器/数据线，只用电池！"
                : "🔋 仅用电池（正确测试状态）";
        String line1 = "● 正在记录  " + formatDuration(elapsed) + "  |  " + power
                + "  |  电量 " + batteryLevel + "%  |  " + Math.round(refreshHz) + " Hz"
                + "  |  笔采样 " + stylusSamples.get();
        String rawState = rawInput == null ? "none" : rawInput.status();
        String line2 = "会话 " + recorder.id + "  |  原始输入 " + rawState
                + " (" + (rawInput == null ? 0L : rawInput.rawLines()) + " 行)"
                + "  |  掉队 " + recorder.droppedCount();
        String prefix = fixDaemonActive
                ? "⚠ 离屏修复正在运行：当前录到的是修复后数据且原始内核日志将为空，复现原厂问题请先去模块二点“停止修复”！\n"
                : "";
        statusView.setText(prefix + line1 + "\n" + line2);
    }

    private String sessionStartJson(String reason) {
        StringBuilder b = new StringBuilder(900);
        b.append("{\"type\":\"session_start\",\"appVersion\":").append(LogJson.quote(SessionRecorder.APP_VERSION))
                .append(",\"id\":").append(LogJson.quote(recorder.id))
                .append(",\"reason\":").append(LogJson.quote(reason))
                .append(",\"wall\":").append(startWall)
                .append(",\"mono\":").append(startMono)
                .append(",\"up\":").append(startUp)
                .append(",\"manufacturer\":").append(LogJson.quote(Build.MANUFACTURER))
                .append(",\"brand\":").append(LogJson.quote(Build.BRAND))
                .append(",\"model\":").append(LogJson.quote(Build.MODEL))
                .append(",\"device\":").append(LogJson.quote(Build.DEVICE))
                .append(",\"product\":").append(LogJson.quote(Build.PRODUCT))
                .append(",\"sdk\":").append(Build.VERSION.SDK_INT)
                .append(",\"release\":").append(LogJson.quote(Build.VERSION.RELEASE))
                .append(",\"displayId\":").append(LogJson.quote(Build.DISPLAY))
                .append(",\"fingerprint\":").append(LogJson.quote(Build.FINGERPRINT))
                .append(",\"locale\":").append(LogJson.quote(Locale.getDefault().toLanguageTag()))
                .append(",\"appDir\":").append(LogJson.quote(recorder.dir.getAbsolutePath()))
                .append('}');
        return b.toString();
    }

    private void logDisplayModes() {
        try {
            Display display = getDisplay();
            if (display == null) return;
            int currentId = display.getMode() == null ? -1 : display.getMode().getModeId();
            for (Display.Mode mode : display.getSupportedModes()) {
                StringBuilder b = new StringBuilder(240);
                b.append("{\"type\":\"display_mode\",\"wall\":").append(System.currentTimeMillis())
                        .append(",\"mono\":").append(SystemClock.elapsedRealtime())
                        .append(",\"id\":").append(mode.getModeId())
                        .append(",\"width\":").append(mode.getPhysicalWidth())
                        .append(",\"height\":").append(mode.getPhysicalHeight())
                        .append(",\"refreshHz\":").append(LogJson.num(mode.getRefreshRate()))
                        .append(",\"current\":").append(mode.getModeId() == currentId)
                        .append('}');
                recorder.log(b.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private void logInputDevices() {
        try {
            InputManager manager = (InputManager) getSystemService(INPUT_SERVICE);
            if (manager == null) return;
            for (int id : manager.getInputDeviceIds()) {
                InputDevice device = manager.getInputDevice(id);
                if (device == null) continue;
                StringBuilder b = new StringBuilder(800);
                b.append("{\"type\":\"input_device\",\"wall\":").append(System.currentTimeMillis())
                        .append(",\"mono\":").append(SystemClock.elapsedRealtime())
                        .append(",\"id\":").append(id)
                        .append(",\"name\":").append(LogJson.quote(device.getName()))
                        .append(",\"descriptor\":").append(LogJson.quote(device.getDescriptor()))
                        .append(",\"vendor\":").append(device.getVendorId())
                        .append(",\"product\":").append(device.getProductId())
                        .append(",\"sources\":").append(device.getSources())
                        .append(",\"external\":").append(device.isExternal())
                        .append(",\"ranges\":[");
                boolean first = true;
                for (InputDevice.MotionRange range : device.getMotionRanges()) {
                    if (!first) b.append(',');
                    first = false;
                    b.append("{\"axis\":").append(LogJson.quote(LogJson.axisName(range.getAxis())))
                            .append(",\"min\":").append(LogJson.num(range.getMin()))
                            .append(",\"max\":").append(LogJson.num(range.getMax()))
                            .append(",\"range\":").append(LogJson.num(range.getRange()))
                            .append(",\"resolution\":").append(LogJson.num(range.getResolution()))
                            .append(",\"flat\":").append(LogJson.num(range.getFlat()))
                            .append(",\"fuzz\":").append(LogJson.num(range.getFuzz()))
                            .append('}');
                }
                b.append("]}");
                recorder.log(b.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private static Uri exportToDownloads(Context ctx, String sessionId, File source, String mime, String displayName) {
        if (Build.VERSION.SDK_INT < 29) return null;
        Uri target = null;
        try {
            ContentResolver resolver = ctx.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    "Download/焦点触控笔助手/测试记录/" + sessionId);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) return null;
            try (FileInputStream in = new FileInputStream(source);
                 OutputStream out = resolver.openOutputStream(target)) {
                if (out == null) throw new IllegalStateException("openOutputStream returned null");
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(target, done, null, null);
            return target;
        } catch (Throwable t) {
            if (target != null) {
                try {
                    ctx.getContentResolver().delete(target, null, null);
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private static boolean isPenTool(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static String actionName(int action) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return "DOWN";
            case MotionEvent.ACTION_UP:
                return "UP";
            case MotionEvent.ACTION_MOVE:
                return "MOVE";
            case MotionEvent.ACTION_CANCEL:
                return "CANCEL";
            case MotionEvent.ACTION_OUTSIDE:
                return "OUTSIDE";
            case MotionEvent.ACTION_POINTER_DOWN:
                return "POINTER_DOWN";
            case MotionEvent.ACTION_POINTER_UP:
                return "POINTER_UP";
            case MotionEvent.ACTION_HOVER_MOVE:
                return "HOVER_MOVE";
            case MotionEvent.ACTION_HOVER_ENTER:
                return "HOVER_ENTER";
            case MotionEvent.ACTION_HOVER_EXIT:
                return "HOVER_EXIT";
            case MotionEvent.ACTION_BUTTON_PRESS:
                return "BUTTON_PRESS";
            case MotionEvent.ACTION_BUTTON_RELEASE:
                return "BUTTON_RELEASE";
            default:
                return "OTHER_" + action;
        }
    }

    private static String formatDuration(long millis) {
        long totalSec = millis / 1000L;
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
