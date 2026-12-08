package com.gaeul.allin;

public final class KeepAliveScheduleOfflineTest {
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);}
    public static void main(String[] args) {
        long start=1000,target=start+KeepAliveScheduler.INTERVAL_MS;
        check(KeepAliveScheduler.pendingRequestFresh("inexactOneShot",start,target,start+1,1),"In-flight alarm is not postponed");
        check(KeepAliveScheduler.pendingRequestFresh("exactAllowIdle",start,target,start+1,1),"Exact allow-idle alarm is recognized as fresh");
        check(KeepAliveScheduler.pendingRequestFresh("inexactOneShot",start,target,target+1000,target+1000-start),"Ordinary inexact delivery delay is tolerated");
        check(KeepAliveScheduler.pendingRequestFresh("exactAllowIdle",start,target,target+1000,target+1000-start),"Exact allow-idle delivery delay is tolerated");
        long stale=target+2*KeepAliveScheduler.INTERVAL_MS+1;
        check(!KeepAliveScheduler.pendingRequestFresh("inexactOneShot",start,target,stale,stale-start),"Stale metadata cannot suppress rescheduling forever");
        check(!KeepAliveScheduler.pendingRequestFresh("exactAllowIdle",start,target,stale,stale-start),"Stale exact metadata cannot suppress rescheduling forever");
        check(!KeepAliveScheduler.pendingRequestFresh("inexactOneShot",start,target,500,500),"Reboot epoch invalidates old alarm");
        check(!KeepAliveScheduler.pendingRequestFresh("inexactOneShot",start,target,target,0),"Wall/elapsed mismatch invalidates old alarm");
        check(!KeepAliveScheduler.pendingRequestFresh("",start,target,target,target-start),"Cancelled metadata is not live");
        check(KeepAliveScheduler.shouldUpgradePendingMode("inexactOneShot", true), "Inexact alarm upgrades immediately once exact permission granted");
        check(!KeepAliveScheduler.shouldUpgradePendingMode("exactAllowIdle", true), "Exact alarm does not needlessly re-upgrade");
        check(!KeepAliveScheduler.shouldUpgradePendingMode("inexactOneShot", false), "Inexact stays when exact permission not granted");
        check(KeepAliveScheduler.shouldDowngradePendingMode("exactAllowIdle", false), "Exact alarm downgrades when exact permission revoked");
        check(!KeepAliveScheduler.shouldDowngradePendingMode("exactAllowIdle", true), "Exact alarm stays while permission still granted");
        check(!KeepAliveScheduler.shouldDowngradePendingMode("inexactOneShot", false), "Inexact does not downgrade");
        check(BootReceiver.isBootOrUpgradeAction("android.intent.action.BOOT_COMPLETED"), "BOOT_COMPLETED recognized");
        check(BootReceiver.isBootOrUpgradeAction("android.intent.action.MY_PACKAGE_REPLACED"), "MY_PACKAGE_REPLACED recognized");
        check(!BootReceiver.isBootOrUpgradeAction(BootReceiver.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED), "Exact alarm state change is not boot action");
        check(BootReceiver.isScheduleRefreshAction(BootReceiver.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED), "Exact alarm state change refreshes schedule");
        check(BootReceiver.isScheduleRefreshAction("android.intent.action.TIME_SET"), "TIME_SET refreshes schedule");
        check(BootReceiver.isScheduleRefreshAction("android.intent.action.TIMEZONE_CHANGED"), "TIMEZONE_CHANGED refreshes schedule");
        check(!BootReceiver.isScheduleRefreshAction("android.intent.action.BOOT_COMPLETED"), "Boot action handled by boot path");
        check(KeepAliveReceiver.DISPATCH_WAKELOCK_TIMEOUT_MS >= 10_000L && KeepAliveReceiver.DISPATCH_WAKELOCK_TIMEOUT_MS <= 30_000L, "Bounded dispatch wakelock timeout in safe window");
        System.out.println("KeepAliveScheduleOfflineTest PASS checks=23");
    }
}
