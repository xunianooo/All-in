package com.gaeul.allin;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.util.Log;

/**
 * 周期性 JobScheduler 兜底拉活服务（与 AlarmManager 双轨互补）。
 * 不申请任何网络/充电限制条件，仅在网关开启且需要恢复时触发一次健康检查。
 */
public final class KeepAliveJobService extends JobService {
    static final int JOB_ID = 34251;
    static final long PERIOD_MS = 15L * 60L * 1000L;
    private volatile boolean stopped;

    public static boolean schedule(Context context) {
        if (context == null) return false;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!GatewayService.isGatewayEnabled(app)) {
            cancel(app);
            return false;
        }
        try {
            JobScheduler scheduler = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return false;
            if (Build.VERSION.SDK_INT >= 24) {
                JobInfo existing = scheduler.getPendingJob(JOB_ID);
                if (existing != null) return true;
            }
            JobInfo.Builder builder = new JobInfo.Builder(
                    JOB_ID, new ComponentName(app, KeepAliveJobService.class))
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true);
            return scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS;
        } catch (Throwable t) {
            Log.w("Magpie", "KeepAliveJob schedule failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    public static void cancel(Context context) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            JobScheduler scheduler = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) scheduler.cancel(JOB_ID);
        } catch (Throwable ignored) { }
    }

    public static boolean isScheduled(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 24) return false;
        try {
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            JobScheduler scheduler = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            return scheduler != null && scheduler.getPendingJob(JOB_ID) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        stopped = false;
        final Context app = getApplicationContext();
        if (!GatewayService.isGatewayEnabled(app)) {
            cancel(app);
            return false;
        }
        try {
            new Thread(() -> {
                try {
                    if (!stopped && GatewayService.isGatewayEnabled(app)) {
                        KeepAliveScheduler.schedule(app);
                        GatewayService.requestHealthCheck(app, "job");
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { jobFinished(params, false); } catch (Throwable ignored) { }
                }
            }, "keepalive-job").start();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped = true;
        return true;
    }

    @Override
    public void onDestroy() {
        stopped = true;
        super.onDestroy();
    }
}
