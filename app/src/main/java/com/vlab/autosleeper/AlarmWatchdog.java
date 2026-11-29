package com.vlab.autosleeper;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.vlab.autosleeper.core.SlotMath;
import com.vlab.autosleeper.data.Config;

import java.util.Locale;

/**
 * 闹钟链看门狗。只在内核定时器模式下启用。
 *
 * 它不负责「唤醒 CPU 去干活」——那是 {@link CycleAlarm} 的事。
 * 它只做一件事：确认下一轮闹钟还在。系统清后台、清理应用、时区跳变都可能
 * 让闹钟链断掉，断掉之后 App 会静默地永远不再采样，界面上却还显示「守护中」。
 *
 * CPU 常驻循环模式不用它：那种模式下锁屏后本来就不该工作，
 * 强行唤醒反而违背用户的选择。
 */
public class AlarmWatchdog extends BroadcastReceiver {

    public static final String ACTION = "com.vlab.autosleeper.action.WATCHDOG";

    /** 检查周期。比最短间隔（1 分钟）宽裕得多，只用来兜底断链。 */
    private static final long PERIOD = 10 * 60 * 1000L;
    /** 已排的唤醒时刻过去这么久还没兑现，就认为闹钟丢了。 */
    private static final long STALE_MS = 3 * 60 * 1000L;

    @Override
    public void onReceive(Context c, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        try {
            Config cfg = new Config(c);
            if (!cfg.guardOn() || !cfg.kernelTimer()) {
                return;
            }
            long planned = cfg.cycleAt();
            long now = System.currentTimeMillis();
            if (planned > now - STALE_MS) {
                return;
            }
            LogBus.log(String.format(Locale.US,
                    "看门狗：闹钟链断了（计划 %s），重排",
                    planned <= 0 ? "无" : SlotMath.clockLabel(planned)));
            CycleAlarm.scheduleNext(c);
        } catch (Throwable t) {
            LogBus.log("看门狗异常: " + t.getMessage());
        } finally {
            scheduleNext(c);
        }
    }

    public static void scheduleNext(Context c) {
        try {
            Config cfg = new Config(c);
            if (!cfg.guardOn() || !cfg.kernelTimer()) {
                return;
            }
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            long at = System.currentTimeMillis() + PERIOD;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c));
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c));
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi(c));
            }
        } catch (Throwable t) {
            LogBus.log("看门狗排程失败: " + t.getMessage());
        }
    }

    public static void cancel(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(pi(c));
            }
        } catch (Throwable ignored) {
        }
    }

    private static PendingIntent pi(Context c) {
        Intent i = new Intent(c, AlarmWatchdog.class);
        i.setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(c, 771, i, flags);
    }
}
