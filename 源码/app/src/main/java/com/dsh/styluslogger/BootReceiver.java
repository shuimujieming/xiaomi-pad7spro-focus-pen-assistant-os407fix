package com.dsh.styluslogger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.File;

/**
 * Optional auto-start after a soft reboot. It only tries when the user had
 * confirmed the fix before and has not pressed "停止修复" since.
 *
 * A temporary root that is lost on reboot cannot be recreated by any app; in
 * that case this receiver exits harmlessly and the original pen behaviour is
 * retained until root is available again and the user opens the repair page.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences("stylus_fix_prefs", Context.MODE_PRIVATE);
        if (!prefs.getBoolean("auto_enabled", false)) return;
        // Never auto-apply old thresholds after a system upgrade. The user must
        // first retest with the new build and press "确定并应用" again.
        final String appliedFingerprint = prefs.getString("applied_fingerprint", "");
        if (appliedFingerprint != null && !appliedFingerprint.isEmpty()
                && !appliedFingerprint.equals(Build.FINGERPRINT)) {
            prefs.edit().putBoolean("auto_enabled", false).apply();
            return;
        }
        final File binary = new File(app.getApplicationInfo().nativeLibraryDir, "libstylusfix.so");
        if (!binary.isFile()) return;
        final int enter = Math.max(1, Math.min(1024, prefs.getInt("enter", 256)));
        final int rearm = Math.max(enter + 1, Math.min(8191, prefs.getInt("rearm", 1024)));
        final int confirm = Math.max(1, Math.min(6, prefs.getInt("confirm", 2)));
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                String cmd = RootShell.quote(binary.getAbsolutePath())
                        + " --enter " + enter + " --rearm " + rearm + " --confirm " + confirm
                        + " --run-dir '/data/local/tmp/stylusfix' --daemon";
                RootShell.run(cmd);
            } catch (Throwable ignored) {
            } finally {
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            }
        }, "stylusfix-boot").start();
    }
}
