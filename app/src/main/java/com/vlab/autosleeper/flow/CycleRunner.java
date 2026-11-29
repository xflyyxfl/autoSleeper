package com.vlab.autosleeper.flow;

import android.content.Context;

import com.vlab.autosleeper.LogBus;
import com.vlab.autosleeper.band.AbortedException;
import com.vlab.autosleeper.band.BandException;
import com.vlab.autosleeper.band.BandSession;
import com.vlab.autosleeper.core.BoundaryClock;
import com.vlab.autosleeper.core.JudgeEngine;
import com.vlab.autosleeper.core.PulseTable;
import com.vlab.autosleeper.data.Config;
import com.vlab.autosleeper.task.OpResult;
import com.vlab.autosleeper.task.Task;
import com.vlab.autosleeper.task.TaskContext;
import com.vlab.autosleeper.task.TaskRunner;
import com.vlab.autosleeper.task.Tasks;

import java.util.Arrays;
import java.util.Locale;

/**
 * 一轮的完整动作，两个调度方式共用的唯一实现。
 *
 *   连表 → 等到开灯点 → 开灯 → 等到关灯点 → 关灯 → 拉曲线 → 判定 → 广播 →（按需）锁屏
 *
 * 谁来「等」是不一样的：
 *   CPU 常驻循环（{@link GuardFlow}）：Thread.sleep 等，息屏后 CPU 被挂起就等不到点。
 *   内核定时器（KernelCycle）：AlarmManager 负责把 CPU 叫醒，醒来后持 WakeLock 跑这一轮。
 *
 * 但「这一轮要做什么」完全一样，所以只写一遍。前面的时间安排由
 * {@link BoundaryClock#plan} 算好，这里只照着执行。
 */
public final class CycleRunner {

    private static final long CONNECT_TIMEOUT_MS = 15000L;

    private CycleRunner() {
    }

    /**
     * 跑一轮。
     *
     * @param keepLedOn 连续监测模式下不关灯；内核定时器模式必须传 false
     * @return 最后一环的结果；被中断时返回 cancel
     */
    public static OpResult runOne(Context app, Config cfg, BoundaryClock.Plan plan,
                                  JudgeEngine engine, FlowListener listener,
                                  boolean keepLedOn) {
        TaskContext ctx = new TaskContext(app, cfg);
        ctx.engine = engine;
        ctx.ledOnAt = plan.ledOnAt;
        ctx.ledOffAt = plan.ledOffAt;

        BandSession session = null;
        boolean ledOn = false;
        OpResult result;
        try {
            try {
                session = BandSession.open(ctx.app, cfg.addr(), CONNECT_TIMEOUT_MS);
                ctx.session = session;

                session.awaitUntil(plan.ledOnAt);
                session.ledOn();
                ledOn = true;
                if (listener != null) {
                    listener.onStatus("采样中…");
                }
                LogBus.log(keepLedOn
                        ? "连续模式：心率灯保持开启，不关灯"
                        : String.format(Locale.US, "开灯，保持 %d 秒，整点后关闭",
                        plan.ledSeconds()));

                session.awaitUntil(plan.ledOffAt);
                if (!keepLedOn) {
                    session.ledOff();
                    ledOn = false;
                }
                FlowRuntime.tick();

                if (listener != null) {
                    listener.onStatus("读取心率曲线…");
                }
                result = TaskRunner.run(ctx, Arrays.<Task>asList(
                        new Tasks.FetchPulse(),
                        new Tasks.Judge(engine),
                        new Tasks.Publish(),
                        new Tasks.AutoLock()));
                LogBus.log("本轮结果: " + result.code + " " + result.message);
            } catch (BandException e) {
                LogBus.log("本轮失败: " + e.getMessage());
                result = OpResult.from(e);
            } catch (AbortedException e) {
                LogBus.log("本轮被取消");
                result = OpResult.cancel(e.getMessage());
            }
        } finally {
            boolean stopping = Thread.currentThread().isInterrupted();
            if (session != null) {
                // 只要灯还亮着且（已停止 或 不是连续模式），就负责关掉，避免整夜亮灯
                if (ledOn && (!keepLedOn || stopping)) {
                    try {
                        session.ledOff();
                        LogBus.log("收尾：关灯");
                    } catch (Throwable ignored) {
                    }
                }
                session.close();
            }
            ctx.session = null;
            FlowRuntime.tick();
        }

        persistGate(cfg, engine, ctx.table);
        return result;
    }

    /**
     * 把连续确认状态存下来。
     *
     * 内核定时器模式下每轮都可能是一个新进程，不落地的话确认轮数永远凑不满。
     * 只有本轮真的判过（有曲线）才覆盖，避免一次连不上把已有进度清零。
     */
    private static void persistGate(Config cfg, JudgeEngine engine, PulseTable table) {
        if (cfg == null || engine == null || table == null || table.isEmpty()) {
            return;
        }
        cfg.saveGate(engine.streak(), engine.latched());
    }
}
