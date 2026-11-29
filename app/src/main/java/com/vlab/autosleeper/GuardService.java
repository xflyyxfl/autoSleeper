package com.vlab.autosleeper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.vlab.autosleeper.core.BoundaryClock;
import com.vlab.autosleeper.core.MeasureMode;
import com.vlab.autosleeper.core.SlotMath;
import com.vlab.autosleeper.data.Config;
import com.vlab.autosleeper.data.PulseRepository;
import com.vlab.autosleeper.flow.CycleRunner;
import com.vlab.autosleeper.flow.FlowListener;
import com.vlab.autosleeper.flow.FlowRuntime;
import com.vlab.autosleeper.flow.GuardFlow;
import com.vlab.autosleeper.task.OpResult;
import com.vlab.autosleeper.task.Task;
import com.vlab.autosleeper.task.TaskContext;
import com.vlab.autosleeper.task.TaskRunner;
import com.vlab.autosleeper.task.Tasks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 前台服务：只做三件事 —— 生命周期、前台通知、把 Intent 路由到流程。
 *
 * 以前这里 674 行，同时管线程、调度、BLE 编排、判定、落盘、广播、唤醒锁。
 * 现在业务全部下沉到 flow/task 层，服务本身只负责「处理谁的指令」和「什么时候停自己」。
 *
 * 对外契约（Tasker / AutoJS）保持不变：
 *   START / STOP / ONCE / FETCH / RESTART
 *   广播 ASLEEP / AWAKE / STATE，extra: bpm score asleep at
 *   state.txt 格式 asleep,62,80,1732...
 * 新增：
 *   STOP_ONCE  提前结束单次测量的亮灯（随后自动拉取、判定）
 *   TASK       单独执行一个原子操作，extra: task=connect|ledOn|ledOff|fetchPulse|judge
 */
public class GuardService extends Service implements FlowListener {

    public static final String ACTION_START = "com.vlab.autosleeper.action.START";
    public static final String ACTION_STOP = "com.vlab.autosleeper.action.STOP";
    public static final String ACTION_ONCE = "com.vlab.autosleeper.action.ONCE";
    /** 提前结束单次测量的亮灯，流程会继续拉数据并判定。 */
    public static final String ACTION_STOP_ONCE = "com.vlab.autosleeper.action.STOP_ONCE";
    public static final String ACTION_FETCH = "com.vlab.autosleeper.action.FETCH";
    /** 看门狗检测到采样线程卡死时发出的强制重启指令。 */
    public static final String ACTION_RESTART = "com.vlab.autosleeper.action.RESTART";
    /** 单独执行一个原子操作，供脚本组合流程。 */
    public static final String ACTION_TASK = "com.vlab.autosleeper.action.TASK";
    /** 内核定时器唤醒：只跑一轮，跑完排下一次。 */
    public static final String ACTION_CYCLE = "com.vlab.autosleeper.action.CYCLE";

    public static final String EXTRA_TASK = "task";

    public static final String TASK_CONNECT = "connect";
    public static final String TASK_LED_ON = "ledOn";
    public static final String TASK_LED_OFF = "ledOff";
    public static final String TASK_FETCH = "fetchPulse";
    public static final String TASK_JUDGE = "judge";

    private static final String CH_ID = "guard";
    private static final int NOTIF_ID = 1001;

    private Config cfg;
    private NotificationManager nm;
    private ExecutorService control;
    private volatile String statusText = "待机";
    /** 正在跑的内核轮。用户点「停止」时靠它把这一轮当场掐掉，而不是等灯自己关。 */
    private volatile Thread cycleThread;

    @Override
    public void onCreate() {
        super.onCreate();
        CrashHandler.install(this);
        cfg = new Config(this);
        cfg.migrate();
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createChannel();
        control = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "guard-control");
                t.setDaemon(true);
                return t;
            }
        });
        // 进程刚起来内存是空的：把上次落盘的曲线读回来，界面不会白屏
        PulseRepository.restore(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            action = ACTION_START;
        }

        // 必须同步调用，否则 startForegroundService 之后 5 秒内没转前台会被系统干掉
        startForeground(NOTIF_ID, buildNotification(defaultText(action)));
        // 进程可能刚被拉起（App 在后台或已被回收），悬浮球要在这里补建，
        // 否则 Tasks.FetchPulse 里的 refresh() 会因为 view==null 直接返回，
        // 表现为「手动拉取成功但球上数字不动」。
        ensureFloatWindow();

        if (ACTION_STOP.equals(action)) {
            handleStop();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_ONCE.equals(action)) {
            LogBus.log("收到「提前结束」指令");
            submit(new Runnable() {
                @Override
                public void run() {
                    FlowRuntime.stopOnce();
                }
            });
            return START_NOT_STICKY;
        }
        if (ACTION_FETCH.equals(action)) {
            submit(new Runnable() {
                @Override
                public void run() {
                    if (!FlowRuntime.startFetch(GuardService.this, cfg, GuardService.this)) {
                        updateNotification("拉取未能启动");
                        maybeStopSelf(FlowRuntime.FETCH);
                    }
                }
            });
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            LogBus.log("收到重启守护指令");
            submit(new Runnable() {
                @Override
                public void run() {
                    FlowRuntime.stopGuard();
                    startGuard(false);
                }
            });
            return START_STICKY;
        }
        if (ACTION_CYCLE.equals(action)) {
            submit(new Runnable() {
                @Override
                public void run() {
                    runKernelCycle();
                }
            });
            // 内核模式下服务要常驻（没有别的线程替它活着），所以不能 NOT_STICKY
            return START_STICKY;
        }
        if (ACTION_ONCE.equals(action)) {
            submit(new Runnable() {
                @Override
                public void run() {
                    if (!FlowRuntime.startOnce(GuardService.this, cfg, GuardService.this)) {
                        updateNotification("单次测量未能启动（守护运行中请先停止）");
                        maybeStopSelf(FlowRuntime.ONCE);
                    }
                }
            });
            return START_NOT_STICKY;
        }
        if (ACTION_TASK.equals(action)) {
            final String task = intent == null ? null : intent.getStringExtra(EXTRA_TASK);
            submit(new Runnable() {
                @Override
                public void run() {
                    runSingleTask(task);
                }
            });
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            // 用户主动开守护 = 新的一次会话，确认轮数从头数
            submit(new Runnable() {
                @Override
                public void run() {
                    startGuard(true);
                }
            });
            return START_STICKY;
        }

        // 默认 / intent 为 null（系统按 START_STICKY 把服务拉回来）：
        // 属于同一次会话，保留已累计的确认轮数，否则「确认 2 轮」经常凑不满。
        submit(new Runnable() {
            @Override
            public void run() {
                startGuard(false);
            }
        });
        return START_STICKY;
    }

    // ------------------------------------------------------------ 守护启动

    /**
     * 按配置选调度方式。
     *
     * 内核定时器：排一个精确闹钟就结束，没有常驻线程；每轮由 {@link CycleAlarm} 叫醒。
     * CPU 循环：老路子，线程一直醒着，等开灯点。息屏后不可靠。
     *
     * @param fresh true 表示用户刚点了「开始守护」，跨轮累计的确认进度要清零
     */
    private void startGuard(boolean fresh) {
        if (fresh) {
            cfg.resetGate();
        }
        cfg.setGuardOn(true);
        if (cfg.kernelTimer()) {
            // 切模式时可能残留旧的 CPU 循环，先收干净，避免两套同时点灯
            FlowRuntime.stopGuard();
            AlarmWatchdog.cancel(this);
            AlarmWatchdog.scheduleNext(this);
            long at = CycleAlarm.scheduleNext(this);
            LogBus.log(at > 0
                    ? "守护已开启（内核定时器），下次唤醒 " + SlotMath.clockLabel(at)
                    : "守护已开启，但闹钟没排上");
            updateNotification("守护中（内核定时器）");
            return;
        }

        // CPU 循环模式：清掉可能残留的闹钟，改用线程常驻。
        // 看门狗也一起撤掉 —— 这种模式下锁屏后不工作本身就是设计，不该被强行唤醒。
        CycleAlarm.cancel(this);
        AlarmWatchdog.cancel(this);
        FlowRuntime.stopGuard();
        if (FlowRuntime.startGuard(this, cfg, this)) {
            LogBus.log("守护已开启（CPU 常驻循环，息屏后可能不准点）");
        } else {
            LogBus.log("守护已在运行，忽略本次启动");
        }
    }

    /**
     * 内核定时器叫醒：跑一轮，然后排下一次。
     *
     * WakeLock 从连表一直持到拉取结束。这是整个方案的关键 ——
     * 闹钟只负责把 CPU 踢醒一次，后面的等待必须自己把 CPU 咬住，
     * 否则中间任何一次 awaitUntil 都会被系统挂起。
     */
    private void runKernelCycle() {
        if (!cfg.guardOn() || !cfg.kernelTimer()) {
            LogBus.log("内核定时器：守护已关闭，忽略本次唤醒");
            CycleAlarm.cancel(this);
            maybeStopSelf("cycle");
            return;
        }
        if (FlowRuntime.onceRunning() || FlowRuntime.fetchRunning()) {
            LogBus.log("内核定时器：手动流程正在执行，本轮跳过");
            CycleAlarm.scheduleNext(this);
            return;
        }

        long now = System.currentTimeMillis();
        BoundaryClock.Plan plan = BoundaryClock.plan(now,
                cfg.intervalMin(), cfg.monitorSec(), cfg.settleMs());
        long holdMs = plan.ledOffAt - now + 180_000L;
        PowerManager.WakeLock wake = acquireCycleWake(holdMs);
        cycleThread = Thread.currentThread();
        try {
            String skip = BoundaryClock.skipReason(plan, System.currentTimeMillis());
            if (skip != null) {
                LogBus.log("唤醒后" + skip + "，跳过本格（不连表，避免空转）");
            } else {
                // 内核模式下「连续监测」没有意义：两轮之间连接会断、灯会灭
                if (cfg.measureMode() == MeasureMode.CONTINUOUS) {
                    LogBus.log("内核定时器模式下按「开灯-关灯」执行，连续监测不生效");
                }
                onStatus("采样中…");
                CycleRunner.runOne(this, cfg, plan, GuardFlow.newEngine(cfg), this, false);
            }
        } catch (Throwable t) {
            LogBus.log("内核轮次异常: " + t);
        } finally {
            cycleThread = null;
            // 这一轮可能被「停止」中断过，中断标志必须在这里清掉：
            // 控制线程是复用的，带着标志回去会让后面的任务一开始就被当成已取消。
            Thread.interrupted();
            releaseWake(wake);
            FlowRuntime.tick();
        }

        if (cfg.guardOn()) {
            CycleAlarm.scheduleNext(this);
            AlarmWatchdog.scheduleNext(this);
        }
    }

    private PowerManager.WakeLock acquireCycleWake(long ms) {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return null;
            }
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "AutoSleeper::cycle");
            wl.setReferenceCounted(false);
            wl.acquire(Math.max(60_000L, Math.min(ms, 20L * 60L * 1000L)));
            return wl;
        } catch (Throwable t) {
            LogBus.log("获取唤醒锁失败: " + t.getMessage());
            return null;
        }
    }

    private static void releaseWake(PowerManager.WakeLock wake) {
        if (wake == null) {
            return;
        }
        try {
            if (wake.isHeld()) {
                wake.release();
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 指令处理

    /** 勾了悬浮球就保证它存在。已存在时 show() 内部会直接返回。 */
    private void ensureFloatWindow() {
        try {
            if (cfg != null && cfg.floatEnabled()) {
                FloatWindow.show(this);
            }
        } catch (Throwable t) {
            LogBus.log("悬浮球创建失败: " + t.getMessage());
        }
    }

    private void handleStop() {
        LogBus.log("收到停止指令");
        cfg.setGuardOn(false);
        FloatWindow.hide();
        AlarmWatchdog.cancel(this);
        CycleAlarm.cancel(this);
        // 内核轮可能正亮着灯睡在 monitor 秒里，直接掐断才能当场关灯，
        // 否则用户点了停止还要看灯亮好几分钟。
        Thread running = cycleThread;
        if (running != null) {
            running.interrupt();
        }
        submit(new Runnable() {
            @Override
            public void run() {
                FlowRuntime.stopGuard();
                maybeStopSelf("stop");
            }
        });
    }

    /**
     * 单独跑一个原子操作。
     * 除 connect 外都会自动先建连接，TaskRunner 会在结束时把连接关掉。
     */
    private void runSingleTask(String name) {
        List<Task> chain = new ArrayList<>();
        TaskContext ctx = new TaskContext(this, cfg);

        if (TASK_CONNECT.equalsIgnoreCase(name)) {
            chain.add(new Tasks.Connect());
        } else if (TASK_LED_ON.equalsIgnoreCase(name)) {
            chain.add(new Tasks.Connect());
            chain.add(new Tasks.LedOn());
        } else if (TASK_LED_OFF.equalsIgnoreCase(name)) {
            chain.add(new Tasks.Connect());
            chain.add(new Tasks.LedOff());
        } else if (TASK_FETCH.equalsIgnoreCase(name)) {
            chain.add(new Tasks.Connect());
            chain.add(new Tasks.FetchPulse());
        } else if (TASK_JUDGE.equalsIgnoreCase(name)) {
            chain.add(new Tasks.Connect());
            chain.add(new Tasks.FetchPulse());
            chain.add(new Tasks.Judge());
        } else {
            LogBus.log("未知的 task: " + name);
            updateNotification("未知的 task: " + name);
            maybeStopSelf("task");
            return;
        }

        OpResult result = TaskRunner.run(ctx, chain);
        LogBus.log("单独执行 " + name + " -> " + result.code + " " + result.message);
        updateNotification(name + "：" + result.message);
        maybeStopSelf("task");
    }

    // ------------------------------------------------------------ FlowListener

    @Override
    public void onStatus(String text) {
        statusText = text;
        updateNotification(text);
    }

    @Override
    public void onGuardChanged(boolean running) {
        if (running) {
            updateNotification("守护中");
        }
    }

    @Override
    public void onFlowEnd(String flow) {
        if (FlowRuntime.anyOtherRunning(flow)) {
            updateNotification(statusText);
            return;
        }
        // 内核定时器模式下「守护活着」= 闹钟还在，没有线程代表它；
        // 服务必须常驻，否则每轮都要冷启动进程，又慢又容易被系统拦住。
        if (cfg.guardOn() && cfg.kernelTimer()) {
            updateNotification(FlowRuntime.GUARD.equals(flow) ? "守护中（内核定时器）" : statusText);
            return;
        }
        LogBus.log("所有流程已结束，停止服务");
        stopForegroundCompat();
        stopSelf();
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    public void onDestroy() {
        // 只发中断不等待：这里在主线程上，join 会卡住
        FlowRuntime.interruptAll();
        if (control != null) {
            control.shutdownNow();
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void maybeStopSelf(String flow) {
        if (FlowRuntime.anyOtherRunning(flow)) {
            return;
        }
        // 内核模式下服务是闹钟的宿主：停掉它，下一轮就只能冷启动进程，
        // 又多几秒误差，还容易被系统的后台限制拦住。手动测一次的成败不该影响守护。
        if (cfg.guardOn() && cfg.kernelTimer()) {
            updateNotification(statusText);
            return;
        }
        stopForegroundCompat();
        stopSelf();
    }

    private void submit(Runnable r) {
        try {
            control.execute(r);
        } catch (Throwable t) {
            LogBus.log("控制线程不可用: " + t.getMessage());
        }
    }

    // ------------------------------------------------------------ 通知

    private String defaultText(String action) {
        if (ACTION_ONCE.equals(action)) {
            return "单次测量中…";
        }
        if (ACTION_FETCH.equals(action)) {
            return "读取心率曲线…";
        }
        if (ACTION_STOP.equals(action)) {
            return "正在停止…";
        }
        if (ACTION_CYCLE.equals(action)) {
            return "采样中…";
        }
        return "守护中，等待下次检测";
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CH_ID, "睡眠守护", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("后台监测手环心率并判断入睡");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent i = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, flags);
        return new NotificationCompat.Builder(this, CH_ID)
                .setContentTitle("睡眠守护")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotification(String text) {
        if (nm == null) {
            return;
        }
        try {
            nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignored) {
        }
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
    }
}
