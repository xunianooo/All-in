package com.gaeul.allin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.UserManager;

public class BootReceiver extends BroadcastReceiver {
    static final String ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED";

    static boolean isBootOrUpgradeAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.MY_PACKAGE_REPLACED".equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action);
    }

    static boolean isScheduleRefreshAction(String action) {
        return ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action);
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        boolean bootOrUpgrade = isBootOrUpgradeAction(action);
        boolean scheduleRefresh = !bootOrUpgrade && isScheduleRefreshAction(action);
        if (!bootOrUpgrade && !scheduleRefresh) return;
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
                if (um == null || !um.isUserUnlocked()) return;
            } catch (Throwable t) { return; }
        }
        if (scheduleRefresh) {
            // 仅重排闹钟与 Job，不从非豁免系统广播硬拉前台服务，规避 Android 15+ FGS 限制
            if (!GatewayService.isGatewayEnabled(context)) { KeepAliveScheduler.cancel(context); return; }
            KeepAliveScheduler.rescheduleOnSystemChange(context);
            return;
        }
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action) && RootKeepAlive.needsWatchdogUpgrade(context)) {
            PendingResult pending = goAsync();
            RootKeepAlive.upgradeWatchdogAsync(context, pending::finish);
        }
        AppUpdateManager.schedule(context);
        if (!GatewayService.isGatewayEnabled(context)) { KeepAliveScheduler.cancel(context); return; }
        KeepAliveScheduler.schedule(context);
        GatewayService.requestHealthCheck(context, "boot");
    }
}
