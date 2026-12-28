package com.dsh.styluslogger;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Friendly control screen for the temporary-root contact-state filter.
 *
 * The numerical defaults come from the recorded raw Novatek stream:
 *   - ghost-hover pressure is almost always raw 1, max observed 737 in gaps;
 *   - normal contact pressure is typically several thousand;
 *   - the default hysteresis is Enter<=256, Rearm>=1024, 2 confirming frames.
 * Every value is user-adjustable and only applied after pressing the button.
 */
public final class FixActivity extends Activity {
    private static final String PREFS = "stylus_fix_prefs";
    private static final String RUN_DIR = "/data/local/tmp/stylusfix";

    private static final int ENTER_MIN = 1;
    private static final int ENTER_MAX = 1024;
    private static final int ENTER_DEFAULT = 256;
    private static final int REARM_MIN = 2;
    private static final int REARM_MAX = 8191;
    private static final int REARM_DEFAULT = 1024;
    private static final int CONFIRM_MIN = 1;
    private static final int CONFIRM_MAX = 6;
    private static final int CONFIRM_DEFAULT = 2;

    private static final int COLOR_BG = Color.rgb(241, 245, 249);
    private static final int COLOR_CARD = Color.WHITE;
    private static final int COLOR_TEXT = Color.rgb(15, 23, 42);
    private static final int COLOR_SUB = Color.rgb(71, 85, 105);
    private static final int COLOR_BLUE = Color.rgb(37, 99, 235);
    private static final int COLOR_GREEN = Color.rgb(5, 150, 105);
    private static final int COLOR_RED = Color.rgb(220, 38, 38);
    private static final int COLOR_GRAY = Color.rgb(71, 85, 105);

    private static final class SliderHolder {
        SeekBar bar;
        TextView valueView;
        LinearLayout headerRow;
        TextView labelView;
        LinearLayout controlsRow;
        int min;
        int max;
        String suffix;
    }

    private static final ExecutorService ROOT_EXECUTOR = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService rootExecutor = ROOT_EXECUTOR;
    private SharedPreferences prefs;
    private ScrollView scrollView;
    private LinearLayout rootLayout;
    private SliderHolder enter;
    private SliderHolder rearm;
    private SliderHolder confirm;
    private TextView statusCard;
    private Button applyButton;
    private Button stopButton;
    private Button defaultButton;
    private volatile boolean destroyed = false;
    private volatile boolean resumed = false;
    private volatile boolean applying = false;
    private boolean autoAttempted = false;
    private final Runnable refreshRunnable = this::refreshStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        getWindow().setStatusBarColor(Color.rgb(15, 23, 42));
        getWindow().setNavigationBarColor(Color.rgb(15, 23, 42));
        buildUi();
        // Do not let Android auto-scroll to the first SeekBar/button and clip
        // the heading on launch: keep initial focus on the ScrollView at y=0.
        scrollView.setFocusableInTouchMode(true);
        scrollView.requestFocus();
        scrollView.post(() -> scrollView.scrollTo(0, 0));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        ui.removeCallbacks(refreshRunnable);
        refreshStatus();
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(refreshRunnable);
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveLayout(newConfig);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFillViewport(true);
        scrollView = scroll;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(34), dp(24), dp(34), dp(28));
        rootLayout = root;
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("手写笔离屏误写修复");
        title.setTextSize(30f);
        title.setTextColor(COLOR_TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView intro = new TextView(this);
        intro.setText("默认值已按实测数据调好，正常直接点最下面“确定并应用”即可。\n"
                + "不改系统文件；关掉本页也会继续生效。软重启后若 root 仍可用会自动恢复，否则回原厂行为。");
        intro.setTextSize(17f);
        intro.setTextColor(COLOR_SUB);
        intro.setLineSpacing(0f, 1.18f);
        add(root, intro, 0, 6);

        statusCard = new TextView(this);
        statusCard.setText("正在读取修复状态…");
        statusCard.setTextSize(20f);
        statusCard.setTextColor(Color.WHITE);
        statusCard.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        statusCard.setPadding(dp(24), dp(18), dp(24), dp(18));
        statusCard.setBackground(rounded(COLOR_GRAY, 20f));
        add(root, statusCard, 0, 14);

        TextView upgradeNotice = new TextView(this);
        upgradeNotice.setText("⚠ 升级前必读\n"
                + "系统升级、平板系统更新或手写笔固件升级前，请先点“停止修复”，确认已恢复原厂状态后再升级。\n"
                + "升级后参数或触控行为可能变化，请先用“测试记录”重新测试，再决定是否应用及怎样微调；不要直接套用升级前的参数。");
        upgradeNotice.setTextSize(16f);
        upgradeNotice.setTextColor(Color.rgb(146, 64, 14));
        upgradeNotice.setTypeface(Typeface.DEFAULT_BOLD);
        upgradeNotice.setLineSpacing(0f, 1.12f);
        upgradeNotice.setPadding(dp(22), dp(14), dp(22), dp(14));
        upgradeNotice.setBackground(rounded(Color.rgb(254, 243, 199), 18f));
        add(root, upgradeNotice, 0, 10);

        enter = addSlider(root, "① 离屏压力阈值", String.valueOf(ENTER_DEFAULT),
                "判断“已经抬离屏幕”的力度门槛。\n"
                        + "往右调大：更容易结束悬空横线；往左调小：更保守。默认 256，一般不用改。",
                ENTER_MIN, ENTER_MAX, load("enter", ENTER_DEFAULT), "");

        rearm = addSlider(root, "② 重新落笔阈值", String.valueOf(REARM_DEFAULT),
                "笔重新真实碰到屏幕后，压力要回升到多少才重新出墨。\n"
                        + "它要大于①，用来防止悬空时距离抖动又误出墨。默认 1024。",
                REARM_MIN, REARM_MAX, load("rearm", REARM_DEFAULT), "");

        confirm = addSlider(root, "③ 确认帧数", String.valueOf(CONFIRM_DEFAULT) + " 帧",
                "连续几帧达到②才认定重新落笔。\n"
                        + "越大越稳，但重新下笔可能慢几毫秒；默认 2 帧。",
                CONFIRM_MIN, CONFIRM_MAX, load("confirm", CONFIRM_DEFAULT), " 帧");

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        applyButton = makeButton("确定并应用", COLOR_BLUE);
        applyButton.setOnClickListener(v -> onApplyClicked());
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(0, dp(62), 1f);
        applyLp.setMargins(0, 0, dp(10), 0);
        actions.addView(applyButton, applyLp);

        stopButton = makeButton("停止修复", COLOR_RED);
        stopButton.setOnClickListener(v -> onStopClicked());
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, dp(62), 1f);
        stopLp.setMargins(0, 0, dp(10), 0);
        actions.addView(stopButton, stopLp);

        defaultButton = makeButton("恢复默认数值", COLOR_GRAY);
        defaultButton.setOnClickListener(v -> onDefaultsClicked());
        actions.addView(defaultButton, new LinearLayout.LayoutParams(0, dp(62), 1f));
        add(root, actions, 0, 8);

        TextView footer = new TextView(this);
        footer.setText("说明：点击蓝色数字可直接输入精确数值，也可用 −/+ 按钮微调；只有点击“确定并应用”才会生效。\n"
                + "如果仍有拉丝：把①略微调大；如果正常轻轻写偶尔断笔：把①调小，并把②调低一些。\n"
                + "点“停止修复”会立即回原厂且不再自动启动；重新root后打开本页会自动恢复上次确认的参数。");
        footer.setTextSize(15f);
        footer.setTextColor(COLOR_SUB);
        footer.setLineSpacing(0f, 1.15f);
        add(root, footer, 0, 12);

        applyResponsiveLayout(getResources().getConfiguration());
    }

    private void applyResponsiveLayout(Configuration cfg) {
        if (rootLayout == null) return;
        boolean compact = cfg.orientation == Configuration.ORIENTATION_PORTRAIT || cfg.screenWidthDp < 780;
        rootLayout.setPadding(dp(compact ? 20 : 34), dp(20), dp(compact ? 20 : 34), dp(28));
        SliderHolder[] holders = new SliderHolder[]{enter, rearm, confirm};
        for (SliderHolder h : holders) {
            if (h == null || h.headerRow == null) continue;
            if (compact) {
                h.headerRow.setOrientation(LinearLayout.VERTICAL);
                h.headerRow.setGravity(Gravity.START);
                h.labelView.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                ctrlLp.setMargins(0, dp(8), 0, 0);
                h.controlsRow.setLayoutParams(ctrlLp);
            } else {
                h.headerRow.setOrientation(LinearLayout.HORIZONTAL);
                h.headerRow.setGravity(Gravity.CENTER_VERTICAL);
                h.labelView.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                h.controlsRow.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
        }
    }

    private SliderHolder addSlider(LinearLayout parent, String label, String initialValueText,
                                   String description, int min, int max, int current, String suffix) {
        SliderHolder holder = new SliderHolder();
        holder.min = min;
        holder.max = max;
        holder.suffix = suffix;
        current = Math.max(min, Math.min(max, current));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(14), dp(22), dp(8));
        card.setBackground(rounded(COLOR_CARD, 18f));
        card.setElevation(dp(1.2f));
        add(parent, card, 0, 10);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView labelView = new TextView(this);
        labelView.setText(label);
        labelView.setTextSize(20f);
        labelView.setTextColor(COLOR_TEXT);
        labelView.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(labelView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);

        boolean wideRange = (max - min) >= 50;
        if (wideRange) {
            controls.addView(makeStepButton("-10", v -> adjustSlider(holder, -10)), stepLp(6));
        }
        controls.addView(makeStepButton("-1", v -> adjustSlider(holder, -1)), stepLp(8));

        holder.valueView = new TextView(this);
        holder.valueView.setText(current + suffix + " ✎");
        holder.valueView.setTextSize(21f);
        holder.valueView.setTextColor(COLOR_BLUE);
        holder.valueView.setTypeface(Typeface.DEFAULT_BOLD);
        holder.valueView.setGravity(Gravity.CENTER);
        holder.valueView.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setShape(GradientDrawable.RECTANGLE);
        pillBg.setColor(Color.rgb(239, 246, 255));
        pillBg.setCornerRadius(dp(12));
        pillBg.setStroke(dp(1.5f), COLOR_BLUE);
        holder.valueView.setBackground(pillBg);
        holder.valueView.setClickable(true);
        holder.valueView.setFocusable(true);
        holder.valueView.setOnClickListener(v -> showNumberInputDialog(label, holder));
        LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(
                dp(136), LinearLayout.LayoutParams.WRAP_CONTENT);
        valLp.setMargins(0, 0, dp(8), 0);
        controls.addView(holder.valueView, valLp);

        controls.addView(makeStepButton("+1", v -> adjustSlider(holder, 1)), stepLp(wideRange ? 6 : 0));
        if (wideRange) {
            controls.addView(makeStepButton("+10", v -> adjustSlider(holder, 10)), stepLp(0));
        }
        top.addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        holder.headerRow = top;
        holder.labelView = labelView;
        holder.controlsRow = controls;
        card.addView(top);

        TextView desc = new TextView(this);
        desc.setText(description);
        desc.setTextSize(15f);
        desc.setTextColor(COLOR_SUB);
        desc.setLineSpacing(0f, 1.1f);
        add(card, desc, 0, 2);

        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        bar.setProgress(current - min);
        bar.setPadding(dp(2), dp(8), dp(2), dp(8));
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(COLOR_BLUE));
        bar.setThumbTintList(android.content.res.ColorStateList.valueOf(COLOR_BLUE));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                holder.valueView.setText((min + progress) + suffix + " ✎");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        holder.bar = bar;
        card.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return holder;
    }

    private LinearLayout.LayoutParams stepLp(int rightMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMargins(0, 0, dp(rightMarginDp), 0);
        return lp;
    }

    private Button makeStepButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(COLOR_TEXT);
        b.setTextSize(15f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(dp(52));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(Color.rgb(226, 232, 240));
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        b.setOnClickListener(listener);
        return b;
    }

    private void adjustSlider(SliderHolder holder, int delta) {
        int next = Math.max(holder.min, Math.min(holder.max, valueOf(holder) + delta));
        holder.bar.setProgress(next - holder.min);
    }

    private void showNumberInputDialog(String label, SliderHolder holder) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setSingleLine(true);
        input.setTextSize(20f);
        input.setText(String.valueOf(valueOf(holder)));
        input.selectAll();

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(24), dp(12), dp(24), dp(4));
        TextView hint = new TextView(this);
        hint.setText("请输入 " + holder.min + " ～ " + holder.max + " 之间的整数");
        hint.setTextSize(15f);
        hint.setTextColor(COLOR_SUB);
        wrap.addView(hint);
        wrap.addView(input);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("设置 " + label)
                .setView(wrap)
                .setPositiveButton("确定", (d, which) -> applyTypedValue(holder, input.getText().toString()))
                .setNegativeButton("取消", null)
                .create();
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyTypedValue(holder, input.getText().toString());
                dialog.dismiss();
                return true;
            }
            return false;
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
        input.requestFocus();
    }

    private void applyTypedValue(SliderHolder holder, String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return;
        try {
            int v = Integer.parseInt(s);
            if (v < holder.min || v > holder.max) {
                int clamped = Math.max(holder.min, Math.min(holder.max, v));
                holder.bar.setProgress(clamped - holder.min);
                Toast.makeText(this, "数值超出范围，已自动调整为 " + clamped + "（允许 "
                        + holder.min + "～" + holder.max + "）", Toast.LENGTH_SHORT).show();
            } else {
                holder.bar.setProgress(v - holder.min);
            }
        } catch (NumberFormatException e) {
            Toast.makeText(this, "请输入有效整数", Toast.LENGTH_SHORT).show();
        }
    }

    private Button makeButton(String text, int color) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(Color.WHITE);
        button.setTextSize(18f);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setAllCaps(false);
        button.setBackground(rounded(color, 17f));
        button.setStateListAnimator(null);
        button.setPadding(dp(10), 0, dp(10), 0);
        return button;
    }

    private int valueOf(SliderHolder holder) {
        return holder.min + holder.bar.getProgress();
    }

    private int load(String key, int defaultValue) {
        return prefs.getInt(key, defaultValue);
    }

    private void save(int enterValue, int rearmValue, int confirmValue) {
        prefs.edit().putInt("enter", enterValue).putInt("rearm", rearmValue)
                .putInt("confirm", confirmValue).apply();
    }

    private String binaryPath() {
        return new File(getApplicationInfo().nativeLibraryDir, "libstylusfix.so").getAbsolutePath();
    }

    private String statusCommand() {
        return RootShell.quote(binaryPath()) + " --status --run-dir " + RootShell.quote(RUN_DIR);
    }

    private void onDefaultsClicked() {
        enter.bar.setProgress(ENTER_DEFAULT - ENTER_MIN);
        rearm.bar.setProgress(REARM_DEFAULT - REARM_MIN);
        confirm.bar.setProgress(CONFIRM_DEFAULT - CONFIRM_MIN);
        Toast.makeText(this, "已恢复默认数值，点“确定并应用”才会生效", Toast.LENGTH_LONG).show();
    }

    private void onApplyClicked() {
        if (applying) return;
        int enterValue = valueOf(enter);
        int rearmValue = valueOf(rearm);
        int confirmValue = valueOf(confirm);
        if (rearmValue <= enterValue) {
            Toast.makeText(this, "“重新落笔阈值”必须大于“离屏压力阈值”，请把②往右调大一点", Toast.LENGTH_LONG).show();
            return;
        }
        File binary = new File(binaryPath());
        if (!binary.isFile()) {
            showToastOnUi("找不到修复组件：" + binary);
            return;
        }
        save(enterValue, rearmValue, confirmValue);
        applying = true;
        setBusy(true);
        statusCard.setBackground(rounded(COLOR_GRAY, 20f));
        statusCard.setText("正在应用新参数，请稍等…");
        final String bin = RootShell.quote(binaryPath());
        final String dir = RootShell.quote(RUN_DIR);
        final String killOrphanGetevent = "pkill -9 -x getevent >/dev/null 2>&1; "
                + "rm -f " + RawInputCapture.PID_FILE + " >/dev/null 2>&1; ";
        final String command = killOrphanGetevent
                + bin + " --stop --run-dir " + dir + " >/dev/null 2>&1; "
                + "sleep 1; "
                + bin + " --enter " + enterValue + " --rearm " + rearmValue
                + " --confirm " + confirmValue + " --run-dir " + dir + " --daemon; "
                + "sleep 1; "
                + bin + " --status --run-dir " + dir;
        rootExecutor.execute(() -> {
            RootShell.Result result = RootShell.run(command);
            Map<String, String> map = parseStatus(result.output);
            boolean running = isRunning(map);
            if (running) {
                prefs.edit().putBoolean("auto_enabled", true)
                        .putString("applied_fingerprint", Build.FINGERPRINT).apply();
            }
            ui.post(() -> {
                if (destroyed) return;
                applying = false;
                setBusy(false);
                updateStatus(map, result.output);
                if (running) {
                    Toast.makeText(this, "已生效：离屏阈值 " + enterValue
                            + "，恢复阈值 " + rearmValue + "，确认 " + confirmValue + " 帧", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "应用没有成功，请查看红色提示或重新点一次", Toast.LENGTH_LONG).show();
                }
                scheduleRefresh(1300);
            });
        });
    }

    private void onStopClicked() {
        if (applying) return;
        applying = true;
        setBusy(true);
        final String command = "pkill -9 -x getevent >/dev/null 2>&1; "
                + "rm -f " + RawInputCapture.PID_FILE + " >/dev/null 2>&1; "
                + RootShell.quote(binaryPath()) + " --stop --run-dir " + RootShell.quote(RUN_DIR)
                + "; sleep 0.3; " + statusCommand();
        rootExecutor.execute(() -> {
            RootShell.Result result = RootShell.run(command);
            Map<String, String> map = parseStatus(result.output);
            prefs.edit().putBoolean("auto_enabled", false).apply();
            ui.post(() -> {
                if (destroyed) return;
                applying = false;
                setBusy(false);
                updateStatus(map, result.output);
                Toast.makeText(this, "已停止修复，手写笔恢复原始行为", Toast.LENGTH_LONG).show();
                scheduleRefresh(1000);
            });
        });
    }

    private void setBusy(boolean busy) {
        applyButton.setEnabled(!busy);
        stopButton.setEnabled(!busy);
        defaultButton.setEnabled(!busy);
        applyButton.setAlpha(busy ? 0.55f : 1f);
        stopButton.setAlpha(busy ? 0.55f : 1f);
        defaultButton.setAlpha(busy ? 0.55f : 1f);
    }

    private void refreshStatus() {
        if (destroyed || !resumed || applying) return;
        rootExecutor.execute(() -> {
            RootShell.Result result = RootShell.run(statusCommand());
            ui.post(() -> {
                if (destroyed || !resumed || applying) return;
                Map<String, String> statusMap = parseStatus(result.output);
                updateStatus(statusMap, result.output);
                if (!autoAttempted && !isRunning(statusMap)
                        && prefs.getBoolean("auto_enabled", false)) {
                    // One attempt after app launch / reboot if the user had
                    // previously confirmed the fix. Stop sets this flag false.
                    autoAttempted = true;
                    String oldFingerprint = prefs.getString("applied_fingerprint", "");
                    if (oldFingerprint != null && !oldFingerprint.isEmpty()
                            && !oldFingerprint.equals(Build.FINGERPRINT)) {
                        // System was upgraded. Do not silently reuse thresholds
                        // measured on the old build.
                        prefs.edit().putBoolean("auto_enabled", false).apply();
                        Toast.makeText(this,
                                "检测到系统已升级：已停用自动恢复。请先重新测试，再点“确定并应用”。",
                                Toast.LENGTH_LONG).show();
                        scheduleRefresh(1300);
                        return;
                    }
                    onApplyClicked();
                    return;
                }
                scheduleRefresh(1300);
            });
        });
    }

    private void scheduleRefresh(long delayMs) {
        if (destroyed || !resumed) return;
        ui.removeCallbacks(refreshRunnable);
        ui.postDelayed(refreshRunnable, delayMs);
    }

    private boolean isRunning(Map<String, String> map) {
        return "running".equals(map.get("state")) && "1".equals(map.get("process_alive"));
    }

    private Map<String, String> parseStatus(String output) {
        Map<String, String> map = new HashMap<>();
        if (output == null) return map;
        for (String rawLine : output.split("\\r?\\n")) {
            String line = rawLine.trim();
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (key.matches("[A-Za-z0-9_]+")) map.put(key, value);
        }
        return map;
    }

    private void updateStatus(Map<String, String> map, String rawOutput) {
        if (isRunning(map)) {
            statusCard.setBackground(rounded(COLOR_GREEN, 20f));
            statusCard.setTextColor(Color.WHITE);
            statusCard.setText("● 修复正在生效\n"
                    + "已拦截离屏尾笔 " + safe(map.get("releases"), "0") + " 次  |  "
                    + "重新落笔 " + safe(map.get("rearms"), "0") + " 次\n"
                    + "当前生效：离屏阈值 " + safe(map.get("enter"), "?")
                    + "  /  恢复阈值 " + safe(map.get("rearm"), "?")
                    + "  /  确认 " + safe(map.get("confirm"), "?") + " 帧");
        } else if ("failed".equals(map.get("state")) || "starting".equals(map.get("state"))) {
            statusCard.setBackground(rounded(COLOR_RED, 20f));
            statusCard.setTextColor(Color.WHITE);
            statusCard.setText("● 修复启动失败\n" + safe(map.get("last_error"), "未知错误")
                    + "\n可以点“停止修复”后重新应用；软重启可恢复。");
        } else {
            statusCard.setBackground(rounded(COLOR_GRAY, 20f));
            statusCard.setTextColor(Color.WHITE);
            statusCard.setText("○ 修复未运行\n当前是原厂原始行为。调好滑块后点“确定并应用”即可开启。");
        }
    }

    private void showToastOnUi(String text) {
        runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private void add(LinearLayout parent, View view, int height, int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, height == 0 ? LinearLayout.LayoutParams.WRAP_CONTENT : height);
        lp.setMargins(0, dp(topMarginDp), 0, 0);
        parent.addView(view, lp);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        resumed = false;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
