package com.dsh.styluslogger;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;

/**
 * Polls fast enough to bracket plug/unplug transitions, and additionally logs
 * immediately on the system's battery broadcast.
 */
final class PowerMonitor {
    interface Listener {
        void onPowerSnapshot(String json, boolean externalPower, String plugName,
                             String statusName, int level, boolean charging,
                             float refreshHz, long sampleCount);
    }

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final BatteryManager battery;
    private final PowerManager power;
    private final Listener listener;
    private long lastLoggedMono = 0L;
    private String lastSignature = "";
    private long samples = 0L;
    private long lastObservedMono = 0L;
    private boolean started = false;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (started) sample("battery_broadcast", true);
        }
    };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!started) return;
            sample("poll", false);
            handler.postDelayed(this, 200L);
        }
    };

    PowerMonitor(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.battery = (BatteryManager) activity.getSystemService(Context.BATTERY_SERVICE);
        this.power = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
    }

    void start() {
        if (started) return;
        started = true;
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
        sample("start", true);
        handler.postDelayed(poll, 200L);
    }

    void stop() {
        if (!started) return;
        started = false;
        handler.removeCallbacks(poll);
        try {
            activity.unregisterReceiver(receiver);
        } catch (Throwable ignored) {
        }
    }

    private void sample(String reason, boolean force) {
        try {
            Intent intent = activity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return;
            long wall = System.currentTimeMillis();
            long mono = SystemClock.elapsedRealtime();
            long up = SystemClock.uptimeMillis();
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
            int tempTenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            boolean charging = battery.isCharging();
            int curNow = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            int curAvg = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
            int chargeCounter = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            int capacity = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            boolean saver = power.isPowerSaveMode();
            boolean interactive = power.isInteractive();
            int thermal = Build.VERSION.SDK_INT >= 29 ? power.getCurrentThermalStatus() : -1;
            float refreshHz = 0f;
            try {
                Display display = activity.getDisplay();
                if (display != null) refreshHz = display.getRefreshRate();
            } catch (Throwable ignored) {
            }
            int brightness = -1;
            try {
                brightness = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);
            } catch (Throwable ignored) {
            }

            String plugName = plugName(plugged);
            String statusName = statusName(status);
            boolean external = plugged != 0;
            String signature = plugged + "|" + status + "|" + level + "|" + charging + "|" + saver
                    + "|" + interactive + "|" + thermal + "|" + Math.round(refreshHz * 100f) + "|" + brightness;
            boolean changed = !signature.equals(lastSignature);
            boolean due = mono - lastLoggedMono >= 1000L;
            if (!force && !changed && !due) return;

            StringBuilder b = new StringBuilder(640);
            b.append("{\"type\":\"power\",\"wall\":").append(wall)
                    .append(",\"mono\":").append(mono)
                    .append(",\"up\":").append(up)
                    .append(",\"reason\":").append(LogJson.quote(reason))
                    .append(",\"plugged\":").append(external)
                    .append(",\"plugCode\":").append(plugged)
                    .append(",\"plugName\":").append(LogJson.quote(plugName))
                    .append(",\"status\":").append(LogJson.quote(statusName))
                    .append(",\"charging\":").append(charging)
                    .append(",\"level\":").append(level)
                    .append(",\"scale\":").append(scale)
                    .append(",\"voltageMv\":").append(voltageMv)
                    .append(",\"tempTenthsC\":").append(tempTenthsC)
                    .append(",\"currentNow\":").append(curNow)
                    .append(",\"currentAvg\":").append(curAvg)
                    .append(",\"chargeCounter\":").append(chargeCounter)
                    .append(",\"capacity\":").append(capacity)
                    .append(",\"saver\":").append(saver)
                    .append(",\"interactive\":").append(interactive)
                    .append(",\"thermal\":").append(thermal)
                    .append(",\"refreshHz\":").append(LogJson.num(refreshHz))
                    .append(",\"brightness\":").append(brightness)
                    .append('}');
            lastLoggedMono = mono;
            lastObservedMono = mono;
            lastSignature = signature;
            samples++;
            listener.onPowerSnapshot(b.toString(), external, plugName, statusName, level, charging,
                    refreshHz, samples);
        } catch (Throwable ignored) {
            // A monitor failure must never take down the stylus recorder.
        }
    }

    private static String plugName(int plugged) {
        switch (plugged) {
            case 0:
                return "NONE";
            case BatteryManager.BATTERY_PLUGGED_AC:
                return "AC";
            case BatteryManager.BATTERY_PLUGGED_USB:
                return "USB";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return "WIRELESS";
            case BatteryManager.BATTERY_PLUGGED_DOCK:
                return "DOCK";
            default:
                return "OTHER_" + plugged;
        }
    }

    private static String statusName(int status) {
        switch (status) {
            case BatteryManager.BATTERY_STATUS_CHARGING:
                return "CHARGING";
            case BatteryManager.BATTERY_STATUS_DISCHARGING:
                return "DISCHARGING";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
                return "NOT_CHARGING";
            case BatteryManager.BATTERY_STATUS_FULL:
                return "FULL";
            default:
                return "UNKNOWN";
        }
    }
}
