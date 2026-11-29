package com.vlab.autosleeper;

import android.app.Activity;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.SeekBar;

import com.vlab.autosleeper.core.JudgeKind;
import com.vlab.autosleeper.core.MeasureMode;
import com.vlab.autosleeper.data.Config;
import com.vlab.autosleeper.data.ConfigSpec;

import java.util.ArrayList;
import java.util.List;

/**
 * 配置与控件的绑定表。
 *
 * 以前每个参数要写两遍：loadConfig 里一遍 get/setText，saveConfig 里一遍 parse/set。
 * 现在每个控件只声明一行，读和写都走同一份声明，不会出现「加了参数忘了存」。
 *
 * 关键：**改动即落盘**。
 * 早先只在点「开始守护 / 测一次」时统一 save，于是改完参数点「拉取」或直接退出就等于没改；
 * 下次 onResume 触发 load，界面又被 sp 里的旧值刷回去 —— 看起来就像「参数被重置」。
 * 现在每个控件一有用户输入就写进 SharedPreferences，不再依赖任何按钮时机。
 *
 * 新增一个参数的改动量：ConfigSpec 加一行 + 这里加一行 + 布局加一个控件。
 */
final class ConfigBinder {

    private final List<Runnable> loaders = new ArrayList<>();
    private final List<Runnable> savers = new ArrayList<>();
    private final Config cfg;
    private final EditText etAddr;

    /** load() 期间为 true：此时控件变化是「程序填值」，不能回写。 */
    private boolean suppress;

    ConfigBinder(Activity a, Config cfg) {
        this.cfg = cfg;

        etAddr = a.findViewById(R.id.etAddr);
        // 地址只存完整形态，避免用户敲到一半的 "78:02" 被写进去顶掉原来的地址
        etAddr.addTextChangedListener(new Watcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (suppress) {
                    return;
                }
                String v = s == null ? "" : s.toString().trim();
                if (v.length() >= 17) {
                    cfg.setAddr(v);
                }
            }
        });

        intField(a, R.id.etInterval, ConfigSpec.INTERVAL_MIN);
        intField(a, R.id.etMonitor, ConfigSpec.MONITOR_SEC);
        intField(a, R.id.etSettle, ConfigSpec.SETTLE_SEC);
        intField(a, R.id.etThreshold, ConfigSpec.THRESHOLD);
        intField(a, R.id.etHold, ConfigSpec.HOLD_SLOTS);
        intField(a, R.id.etConfirm, ConfigSpec.CONFIRM_ROUNDS);

        seekField(a, R.id.sbAlpha, ConfigSpec.FLOAT_ALPHA, 20);
        seekField(a, R.id.sbX, ConfigSpec.FLOAT_X, 0);
        seekField(a, R.id.sbY, ConfigSpec.FLOAT_Y, 0);

        // 悬浮球的开关与滑条在 MainActivity 里各自即时保存（要连带刷新悬浮窗），
        // 这里照常挂监听也不会冲突：那边后设置，会覆盖这里的，逻辑仍只跑一份。
        boolField(a, R.id.cbKernel, ConfigSpec.KERNEL_TIMER);
        boolField(a, R.id.cbAutoLock, ConfigSpec.AUTO_LOCK);
        boolField(a, R.id.cbBoot, ConfigSpec.RESUME_ON_BOOT);
        boolField(a, R.id.cbFloat, ConfigSpec.FLOAT_ENABLED);

        final CheckBox cbBaseline = a.findViewById(R.id.cbBaseline);
        loaders.add(() -> cbBaseline.setChecked(cfg.judgeKind() == JudgeKind.BASELINE));
        savers.add(() -> cfg.setJudgeKind(cbBaseline.isChecked()
                ? JudgeKind.BASELINE : JudgeKind.THRESHOLD));
        cbBaseline.setOnCheckedChangeListener((v, checked) -> {
            if (suppress) {
                return;
            }
            cfg.setJudgeKind(checked ? JudgeKind.BASELINE : JudgeKind.THRESHOLD);
        });

        final CheckBox cbContinuous = a.findViewById(R.id.cbContinuous);
        loaders.add(() -> cbContinuous.setChecked(cfg.measureMode() == MeasureMode.CONTINUOUS));
        savers.add(() -> cfg.setMeasureMode(cbContinuous.isChecked()
                ? MeasureMode.CONTINUOUS : MeasureMode.PULSE));
        cbContinuous.setOnCheckedChangeListener((v, checked) -> {
            if (suppress) {
                return;
            }
            cfg.setMeasureMode(checked ? MeasureMode.CONTINUOUS : MeasureMode.PULSE);
        });
    }

    private void intField(Activity a, int id, final ConfigSpec.Key<Integer> key) {
        final EditText view = a.findViewById(id);
        // 值没变就不 setText：onResume 每次都会 load，无谓地重设会打断光标位置
        loaders.add(() -> {
            String want = String.valueOf(cfg.getInt(key));
            if (!want.contentEquals(view.getText())) {
                view.setText(want);
            }
        });
        savers.add(() -> cfg.putInt(key, parseInt(view.getText().toString(), cfg.getInt(key))));

        view.addTextChangedListener(new Watcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (suppress) {
                    return;
                }
                String t = s == null ? "" : s.toString().trim();
                if (t.isEmpty()) {
                    return;
                }
                int v;
                try {
                    v = Integer.parseInt(t);
                } catch (Throwable ignored) {
                    return;
                }
                // 只写范围内的值：用户正往 "240" 敲到 "2" 时不能先落一个 2
                if (v < key.min || v > key.max) {
                    return;
                }
                cfg.putInt(key, v);
            }
        });
    }

    private void boolField(Activity a, int id, final ConfigSpec.Key<Boolean> key) {
        final CheckBox view = a.findViewById(id);
        loaders.add(() -> view.setChecked(cfg.getBool(key)));
        savers.add(() -> cfg.putBool(key, view.isChecked()));
        view.setOnCheckedChangeListener((v, checked) -> {
            if (suppress) {
                return;
            }
            cfg.putBool(key, checked);
        });
    }

    /** SeekBar 的 progress 与真实值之间可能有固定偏移（透明度从 20 起）。 */
    private void seekField(Activity a, int id, final ConfigSpec.Key<Integer> key, final int offset) {
        final SeekBar view = a.findViewById(id);
        loaders.add(() -> view.setProgress(cfg.getInt(key) - offset));
        savers.add(() -> cfg.putInt(key, view.getProgress() + offset));
    }

    void load() {
        // 装载期间屏蔽回写：setText/setChecked 同样会触发监听器
        suppress = true;
        try {
            String addr = cfg.addr();
            if (!addr.contentEquals(etAddr.getText())) {
                etAddr.setText(addr);
            }
            for (int i = 0; i < loaders.size(); i++) {
                loaders.get(i).run();
            }
        } finally {
            suppress = false;
        }
    }

    /**
     * 全量兜底保存。
     *
     * 改动即落盘之后这里已经冗余，但保留两个用处：一是覆盖悬浮球滑条这类
     * 不走 TextWatcher 的控件，二是防止某个控件监听器没挂上时静默丢参数。
     *
     * @return false 表示地址格式不对，调用方应提示用户
     */
    boolean save() {
        String addr = etAddr.getText().toString().trim();
        if (addr.length() < 17) {
            return false;
        }
        cfg.setAddr(addr);
        for (int i = 0; i < savers.size(); i++) {
            savers.get(i).run();
        }
        return true;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** 只需要 afterTextChanged 的文本监听。 */
    private abstract static class Watcher implements TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }
    }
}
