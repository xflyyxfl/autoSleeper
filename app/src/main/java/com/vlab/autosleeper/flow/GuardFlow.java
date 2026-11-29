package com.vlab.autosleeper.flow;

import android.content.Context;

import com.vlab.autosleeper.LogBus;
import com.vlab.autosleeper.core.BoundaryClock;
import com.vlab.autosleeper.core.JudgeEngine;
import com.vlab.autosleeper.core.MeasureMode;
import com.vlab.autosleeper.core.SlotMath;
import com.vlab.autosleeper.data.Config;

import java.util.Locale;

/**
 * CPU 常驻循环守护：线程一直醒着，用 Thread.sleep 等到每轮的开灯点。
 *
 * 这是「非内核定时器」模式。它的特点要说清楚：息屏、系统进入 Doze 之后，
 * CPU 会被挂起，Thread.sleep 到点也叫不醒它 —— 于是开灯、关灯、拉取都会推迟到
 * 下次被唤醒（一般是看门狗或用户点亮屏幕）。这是这类实现的固有限制，
 * 也是为何默认改用 {@link CycleAlarm} 的内核定时器。
 *
 * 一轮的具体动作在 {@link CycleRunner}，这里只负责「什么时候开始下一轮」。
 */
public final class GuardFlow implements Runnable {

    /** 等待时每次最多睡多久，保证 interrupt 能被及时响应。 */
    private static final long SLEEP_SLICE_MS = 3000L;

    private final Context app;
    private final Config cfg;
    private final FlowListener listener;

    public GuardFlow(Context app, Config cfg, FlowListener listener) {
        this.app = app.getApplicationContext();
        this.cfg = cfg;
        this.listener = listener;
    }

    @Override
    public void run() {
        JudgeEngine engine = newEngine(cfg);
        boolean keepLedOn = cfg.measureMode() == MeasureMode.CONTINUOUS;

        LogBus.log(String.format(Locale.US,
                "开始守护（CPU 常驻循环）：每 %d 分钟一轮，每轮亮灯 %d 秒，判定=%s",
                cfg.intervalMin(), cfg.monitorSec(), cfg.judgeKind().label()));
        listener.onGuardChanged(true);

        try {
            while (!Thread.currentThread().isInterrupted()) {
                FlowRuntime.tick();

                BoundaryClock.Plan plan = BoundaryClock.plan(System.currentTimeMillis(),
                        cfg.intervalMin(), cfg.monitorSec(), cfg.settleMs());
                long wait = plan.connectAt - System.currentTimeMillis();
                if (wait > 0) {
                    String when = SlotMath.clockLabel(plan.ledOnAt);
                    listener.onStatus("待机中，下次 " + when + " 开始采样");
                    LogBus.log(String.format(Locale.US, "待机 %.1f 分钟，%s 开始亮灯",
                            wait / 60000.0d, when));
                    sleepQuiet(wait);
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }

                // 睡醒后重新对表：进程可能被系统冻结过，醒来时这一格早就过去了
                String skip = BoundaryClock.skipReason(plan, System.currentTimeMillis());
                if (skip != null) {
                    LogBus.log("唤醒后" + skip + "，跳过本格（不连表，避免空转）");
                    continue;
                }

                CycleRunner.runOne(app, cfg, plan, engine, listener, keepLedOn);
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
            }
        } catch (Throwable t) {
            LogBus.log("守护异常退出: " + t);
        } finally {
            listener.onGuardChanged(false);
            listener.onFlowEnd(FlowRuntime.GUARD);
            LogBus.log("守护已结束");
        }
    }

    /** 按配置造引擎，并把跨进程保留的连续确认状态接回来。 */
    public static JudgeEngine newEngine(Config cfg) {
        JudgeEngine engine = new JudgeEngine(
                JudgeEngine.strategyFor(cfg.judgeKind(), cfg.threshold(), cfg.dropBpm(),
                        cfg.baseline(), cfg.threshold()),
                cfg.confirmRounds());
        engine.restore(cfg.gateStreak(), cfg.gateLatched());
        return engine;
    }

    private void sleepQuiet(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!Thread.currentThread().isInterrupted()) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) {
                return;
            }
            FlowRuntime.tick();
            try {
                Thread.sleep(Math.min(left, SLEEP_SLICE_MS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
