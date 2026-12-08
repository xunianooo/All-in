package com.gaeul.allin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.util.Log;

/** An alarm requests a check; it does not guarantee that the OS delivers it. */
public class KeepAliveReceiver extends BroadcastReceiver {
    public static final String ACTION_TICK = "com.gaeul.allin.KEEPALIVE_TICK";
    static final String EXTRA_ALARM = "scheduledAlarm";
    static final String EXTRA_REPAIR = "manualRepair";
    /** 护住 goAsync() 派发线程在息屏深度 Doze 下完成重排与健康拉活，带硬超时上限防泄漏。 */
    static final long DISPATCH_WAKELOCK_TIMEOUT_MS = 15_000L;

    private static PowerManager.WakeLock acquireDispatchWakeLock(Context app) {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AllIn:KeepAliveDispatch");
            wl.setReferenceCounted(false);
            wl.acquire(DISPATCH_WAKELOCK_TIMEOUT_MS);
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void releaseQuietly(PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Throwable ignored) { }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_TICK.equals(intent.getAction())) return;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        final boolean alarm = intent.getBooleanExtra(EXTRA_ALARM, false);
        final boolean repair = intent.getBooleanExtra(EXTRA_REPAIR, false);
        final PendingResult pending = goAsync();
        // 必须在 onReceive() 返回前同步持锁，避免 goAsync 切线程瞬间 CPU 再次休眠
        final PowerManager.WakeLock wakeLock = acquireDispatchWakeLock(app);
        try {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        if (!GatewayService.isGatewayEnabled(app)) {
                            KeepAliveScheduler.cancel(app);
                            return;
                        }
                        if (alarm) KeepAliveScheduler.rearmAfterDelivery(app);
                        if (repair) GatewayService.forceRecover(app);
                        else GatewayService.requestHealthCheck(app, alarm ? "alarm" : "manual");
                    } catch (Throwable t) {
                        Log.w("Magpie", "Keepalive dispatch: " + t.getClass().getSimpleName());
                    } finally {
                        releaseQuietly(wakeLock);
                        pending.finish();
                    }
                }
            }, "keepalive-dispatch").start();
        } catch (Throwable t) {
            Log.w("Magpie", "Keepalive dispatch start: " + t.getClass().getSimpleName());
            releaseQuietly(wakeLock);
            pending.finish();
        }
    }
}
