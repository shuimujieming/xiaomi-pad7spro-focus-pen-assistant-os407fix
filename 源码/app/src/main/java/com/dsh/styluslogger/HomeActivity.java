package com.dsh.styluslogger;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Single launcher entry with two modules: recorder and contact-state repair. */
public final class HomeActivity extends Activity {
    private static final int COLOR_BG = Color.rgb(241, 245, 249);
    private static final int COLOR_TEXT = Color.rgb(15, 23, 42);
    private static final int COLOR_SUB = Color.rgb(71, 85, 105);
    private static final int COLOR_BLUE = Color.rgb(37, 99, 235);
    private static final int COLOR_GREEN = Color.rgb(5, 150, 105);
    private static final int COLOR_GRAY = Color.rgb(100, 116, 139);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private TextView repairStatus;
    private TextView recorderStatus;
    private LinearLayout rootLayout;
    private ImageView headerIcon;
    private LinearLayout cardsLayout;
    private LinearLayout recordCard;
    private LinearLayout fixCard;
    private View recordSpacer;
    private View fixSpacer;
    private volatile boolean destroyed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.rgb(15, 23, 42));
        getWindow().setNavigationBarColor(Color.rgb(15, 23, 42));
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(48), dp(34), dp(48), dp(30));
        rootLayout = root;
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        headerIcon = icon;
        header.addView(icon, new LinearLayout.LayoutParams(dp(104), dp(104)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(20), 0, 0, 0);
        header.addView(titles, titleLp);
        TextView appTitle = new TextView(this);
        appTitle.setText("焦点触控笔助手");
        appTitle.setTextSize(34f);
        appTitle.setTextColor(COLOR_TEXT);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(appTitle);
        TextView subtitle = new TextView(this);
        subtitle.setText("小米平板 7S Pro · 焦点触控笔 Pro 的测试与修复，一个应用搞定");
        subtitle.setTextSize(18f);
        subtitle.setTextColor(COLOR_SUB);
        titles.addView(subtitle);
        root.addView(header);

        TextView section = new TextView(this);
        section.setText("选择要使用的模块");
        section.setTextSize(20f);
        section.setTextColor(COLOR_TEXT);
        section.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams sectionLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sectionLp.setMargins(0, dp(34), 0, dp(14));
        root.addView(section, sectionLp);

        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.HORIZONTAL);
        cards.setBaselineAligned(false);
        cardsLayout = cards;

        recordCard = makeCard(COLOR_BLUE);
        recordCard.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));
        addModuleHeader(recordCard, "模块 01", "测试记录", COLOR_BLUE);
        addDescription(recordCard,
                "先复现问题，再留下证据。\n\n"
                        + "全程只用电池，不要插电。用笔在画布反复写字、画横线：贴着屏画一段，再抬到约 1 mm 悬空继续划，尽量让“隔空出墨 / 拉丝 / 连笔”出现 8～10 次；每次明显异常用指腹点“标记异常”。\n\n"
                        + "写完停止保存，会生成可分享的诊断 TXT，发给分析助手 / AI 就能解释原因并给出三个参数的建议值。");
        recorderStatus = new TextView(this);
        recorderStatus.setText("进入后会自动开始记录");
        recorderStatus.setTextSize(17f);
        recorderStatus.setTextColor(COLOR_GREEN);
        recorderStatus.setTypeface(Typeface.DEFAULT_BOLD);
        recordCard.addView(recorderStatus);
        recordSpacer = addSpacer(recordCard);
        addActionPill(recordCard, "进入测试记录  →", COLOR_BLUE);
        cards.addView(recordCard);

        fixCard = makeCard(COLOR_GREEN);
        fixCard.setOnClickListener(v -> startActivity(new Intent(this, FixActivity.class)));
        addModuleHeader(fixCard, "模块 02", "离屏修复", COLOR_GREEN);
        addDescription(fixCard,
                "解决抬笔约 1 mm 还在出墨的问题。\n\n"
                        + "参数已根据实测结果设好默认值，三个滑块可随时微调；点“确定并应用”立即生效。\n\n"
                        + "系统更新或手写笔固件升级前，请先点“停止修复”恢复原厂；升级后重新测试再应用。");
        repairStatus = new TextView(this);
        repairStatus.setText("正在读取修复状态…");
        repairStatus.setTextSize(17f);
        repairStatus.setTextColor(COLOR_SUB);
        repairStatus.setTypeface(Typeface.DEFAULT_BOLD);
        fixCard.addView(repairStatus);
        fixSpacer = addSpacer(fixCard);
        addActionPill(fixCard, "进入离屏修复  →", COLOR_GREEN);
        cards.addView(fixCard);
        root.addView(cards);

        TextView footer = new TextView(this);
        footer.setText("所有记录和修复只在本机处理，应用不需要联网。关闭本页面不会影响已经开启的修复。");
        footer.setTextSize(16f);
        footer.setTextColor(COLOR_SUB);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        footerLp.setMargins(0, dp(22), 0, 0);
        root.addView(footer, footerLp);

        applyResponsiveLayout(getResources().getConfiguration());
    }

    private void applyResponsiveLayout(Configuration cfg) {
        if (rootLayout == null || cardsLayout == null) return;
        boolean portrait = cfg.orientation == Configuration.ORIENTATION_PORTRAIT || cfg.screenWidthDp < 780;
        if (portrait) {
            rootLayout.setPadding(dp(22), dp(24), dp(22), dp(24));
            headerIcon.setLayoutParams(new LinearLayout.LayoutParams(dp(76), dp(76)));
            cardsLayout.setOrientation(LinearLayout.VERTICAL);

            LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            topLp.setMargins(0, 0, 0, dp(16));
            recordCard.setLayoutParams(topLp);

            LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            fixCard.setLayoutParams(bottomLp);

            recordSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, dp(18)));
            fixSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, dp(18)));
        } else {
            rootLayout.setPadding(dp(48), dp(34), dp(48), dp(30));
            headerIcon.setLayoutParams(new LinearLayout.LayoutParams(dp(104), dp(104)));
            cardsLayout.setOrientation(LinearLayout.HORIZONTAL);

            LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, dp(470), 1f);
            leftLp.setMargins(0, 0, dp(12), 0);
            recordCard.setLayoutParams(leftLp);

            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, dp(470), 1f);
            rightLp.setMargins(dp(12), 0, 0, 0);
            fixCard.setLayoutParams(rightLp);

            recordSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
            fixSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        }
    }

    private LinearLayout makeCard(int accent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(30), dp(26), dp(30), dp(26));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(24));
        bg.setStroke(dp(2), accent);
        card.setBackground(bg);
        card.setElevation(dp(2));
        card.setClickable(true);
        card.setFocusable(true);
        return card;
    }

    private void addModuleHeader(LinearLayout card, String tag, String title, int color) {
        TextView tagView = new TextView(this);
        tagView.setText(tag);
        tagView.setTextSize(16f);
        tagView.setTextColor(color);
        tagView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(tagView);
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextSize(29f);
        titleView.setTextColor(COLOR_TEXT);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(10));
        card.addView(titleView, lp);
    }

    private void addDescription(LinearLayout card, String text) {
        TextView desc = new TextView(this);
        desc.setText(text);
        desc.setTextSize(17f);
        desc.setTextColor(COLOR_SUB);
        desc.setLineSpacing(0f, 1.15f);
        card.addView(desc);
    }

    private View addSpacer(LinearLayout card) {
        View spacer = new View(this);
        card.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));
        return spacer;
    }

    private void addActionPill(LinearLayout card, String text, int color) {
        TextView action = new TextView(this);
        action.setText(text);
        action.setTextSize(19f);
        action.setTextColor(Color.WHITE);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(color);
        bg.setCornerRadius(dp(18));
        action.setBackground(bg);
        action.setPadding(dp(12), dp(13), dp(12), dp(13));
        card.addView(action, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void refreshStatus() {
        if (destroyed) return;
        final String binary = RootShell.quote(
                new java.io.File(getApplicationInfo().nativeLibraryDir, "libstylusfix.so").getAbsolutePath());
        final String command = binary + " --status --run-dir '/data/local/tmp/stylusfix'";
        executor.execute(() -> {
            RootShell.Result result = RootShell.run(command);
            ui.post(() -> {
                if (destroyed || repairStatus == null) return;
                Map<String, String> map = parse(result.output);
                boolean running = "running".equals(map.get("state")) && "1".equals(map.get("process_alive"));
                if (running) {
                    repairStatus.setText("● 当前状态：修复正在生效");
                    repairStatus.setTextColor(COLOR_GREEN);
                } else {
                    repairStatus.setText("○ 当前状态：修复未开启，点进去应用即可");
                    repairStatus.setTextColor(COLOR_GRAY);
                }
            });
        });
    }

    private static Map<String, String> parse(String output) {
        java.util.HashMap<String, String> map = new java.util.HashMap<>();
        if (output == null) return map;
        for (String line : output.split("\\r?\\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        return map;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }
}
