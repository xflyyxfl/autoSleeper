package com.vlab.autosleeper;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.vlab.autosleeper.core.BoundaryClock;
import com.vlab.autosleeper.core.SlotMath;
import com.vlab.autosleeper.data.Config;

import java.util.Locale;

/**
 * 内核定时器：用 AlarmManager 的精确闹钟驱动每一轮。
 *
 * 这是「点灯总是漏」的真正解法。之前的循环靠 Thread.sleep 等开灯点，
 * 但 Thread.sleep 只是让线程让出 CPU，并不能阻止系统把 CPU 挂起：
 * 息屏进 Doze 后，即使看门狗（内核闹钟）把 CPU 叫醒，睡在主线程里的
 * 采样循环也只会走一小步又被冻住 —— 于是关灯、拉取一路推迟。
 *
 * 现在的分工：
 *   AlarmManager 负责「准点把 CPU 叫醒」；
 *   醒来后 Service 立刻持 WakeLock 跑完整轮（连表→开灯→关灯→拉取→判定）；
 *   跑完释放 WakeLock，再排下一次。
 *
 * 换句话说，唤醒靠内核，干活期间靠 WakeLock 把 CPU 咬住，中间不留空档。
 */
public class CycleAlarm extends BroadcastReceiver {

    public static final String ACTION = "com.vlab.autosleeper.action.CYCLE";

    private static final int REQ = 773;
    /** 排程不能排到「刚刚过去」的时刻，否则会立刻再触发一次形成空转。 */
    private static final long MIN_LEAD_MS = 30_000L;

    @Override
    public void onReceive(Context c, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        Config cfg = new Config(c);
        cfg.setCycleAt(0L);
        if (!cfg.guardOn() || !cfg.kernelTimer()) {
            LogBus.log("内核定时器：守护已关闭，忽略本次唤醒");
            return;
        }
        LogBus.log("内核定时器唤醒");
        Intent s = new Intent(c, GuardService.class);
        s.setAction(GuardService.ACTION_CYCLE);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                c.startForegroundService(s);
            } else {
                c.startService(s);
            }
        } catch (Throwable t) {
            LogBus.log("内核定时器拉起服务失败: " + t.getMessage());
        }
    }

    /**
     * 排下一轮的唤醒。可以被重复调用：内部用 {@link BoundaryClock#plan} 算「还来得及做的最近一轮」，
     * 所以站在关灯之后调用，自然就排到了下一轮。
     *
     * @return 排定的时刻；0 表示没有排（守护关闭或内核模式未启用）
     */
    public static long scheduleNext(Context c) {
        Config cfg = new Config(c);
        if (!cfg.guardOn() || !cfg.kernelTimer()) {
            return 0L;
        }
        long now = System.currentTimeMillis();
        BoundaryClock.Plan plan = BoundaryClock.plan(now,
                cfg.intervalMin(), cfg.monitorSec(), cfg.settleMs());
        long at = Math.max(plan.connectAt, now + MIN_LEAD_MS);
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return 0L;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c));
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c));
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi(c));
            }
            cfg.setCycleAt(at);
            LogBus.log(String.format(Locale.US, "内核定时器：下次唤醒 %s（%.1f 分钟后）",
                    SlotMath.clockLabel(at),
                    (at - now) / 60000.0d));
            return at;
        } catch (Throwable t) {
            LogBus.log("内核定时器排程失败: " + t.getMessage());
            return 0L;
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
        new Config(c).setCycleAt(0L);
    }

    private static PendingIntent pi(Context c) {
        Intent i = new Intent(c, CycleAlarm.class);
        i.setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(c, REQ, i, flags);
    }
}
