package com.vlab.autosleeper;

import android.annotation.SuppressLint;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import com.vlab.autosleeper.data.Config;

/**
 * 悬浮球管理。设置里勾选后由 GuardService 调 show()，
 * 拉完曲线调 refresh()。位置与透明度存在 Config 里。
 */
public class FloatWindow {

    private static WindowManager wm;
    private static FloatBallView view;
    private static WindowManager.LayoutParams lp;
    private static Config cfg;
    private static int ballSize;

    public static boolean hasPermission(Context c) {
        return Settings.canDrawOverlays(c);
    }

    public static Intent requestIntent(Context c) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + c.getPackageName()));
    }

    @SuppressLint("InflateParams")
    public static synchronized void show(Context c) {
        if (view != null) {
            if (view.isAttachedToWindow()) {
                return;
            }
            // 静态引用还在，但系统已经把窗口摘掉了。
            // 折叠屏改屏幕尺寸、ROM 回收窗口 token 都会这样；不清掉的话
            // 这里会一直直接 return，悬浮球就再也回不来了。
            hide();
        }
        if (!hasPermission(c)) {
            return;
        }
        Context app = c.getApplicationContext();
        cfg = new Config(app);
        wm = (WindowManager) app.getSystemService(Service.WINDOW_SERVICE);
        if (wm == null) {
            return;
        }
        ballSize = Math.round(app.getResources().getDisplayMetrics().density * 48);
        // 必须用 applicationContext：单次测量几秒后 Service 就 stopSelf，
        // 若 View 持有 Service，窗口残留会导致后续刷新/点击时崩溃
        view = new FloatBallView(app);

        lp = new WindowManager.LayoutParams(
                ballSize, ballSize,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        applyPosition(c);
        lp.alpha = cfg.floatAlpha() / 100f;

        view.setOnTouchListener(new View.OnTouchListener() {
            float dx, dy;
            long downAt;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (lp == null || wm == null) {
                    return false;
                }
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = e.getRawX() - lp.x;
                        dy = e.getRawY() - lp.y;
                        downAt = System.currentTimeMillis();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        lp.x = (int) (e.getRawX() - dx);
                        lp.y = (int) (e.getRawY() - dy);
                        try {
                            wm.updateViewLayout(view, lp);
                        } catch (Throwable ignored) {
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        // 没拖动就算点击，打开主界面
                        if (System.currentTimeMillis() - downAt < 300) {
                            Intent i = new Intent(v.getContext(), MainActivity.class);
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            v.getContext().startActivity(i);
                        } else {
                            savePosition(v.getContext());
                        }
                        break;
                    default:
                        break;
                }
                return true;
            }
        });

        try {
            wm.addView(view, lp);
        } catch (Throwable t) {
            LogBus.log("悬浮窗添加失败: " + t.getMessage());
            view = null;
            wm = null;
        }
    }

    /** 按配置把球放回屏幕相对位置。 */
    private static void applyPosition(Context c) {
        if (lp == null || ballSize <= 0) {
            return;
        }
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int x = (int) (dm.widthPixels * cfg.floatX() / 1000f) - ballSize / 2;
        int y = (int) (dm.heightPixels * cfg.floatY() / 1000f) - ballSize / 2;
        lp.x = Math.max(0, Math.min(dm.widthPixels - ballSize, x));
        lp.y = Math.max(0, Math.min(dm.heightPixels - ballSize, y));
    }

    /** 拖动结束后保存新位置。 */
    private static void savePosition(Context c) {
        if (lp == null || cfg == null) {
            return;
        }
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int cx = lp.x + ballSize / 2;
        int cy = lp.y + ballSize / 2;
        cfg.setFloatX((int) (cx * 1000f / dm.widthPixels));
        cfg.setFloatY((int) (cy * 1000f / dm.heightPixels));
    }

    /** 配置变了（透明度／位置）立刻生效。 */
    public static synchronized void apply(Context c) {
        if (view == null || wm == null || lp == null) {
            return;
        }
        cfg = new Config(c);
        lp.alpha = cfg.floatAlpha() / 100f;
        applyPosition(c);
        try {
            wm.updateViewLayout(view, lp);
        } catch (Throwable ignored) {
        }
        try {
            view.refresh();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 屏幕尺寸/密度变了之后重新摆位。
     *
     * 折叠屏展开折叠时系统会改 WindowManager 的可用区域，旧 lp.x/lp.y 是绝对像素，
     * 屏幕一小就可能落到可视区外，看起来就像「球消失了」。
     *
     * 顺带处理窗口被摘掉的情况：isAttachedToWindow() 为 false 时重建，
     * 而不是被 show() 里那个「view 非空就返回」的判断挡住。
     */
    public static synchronized void reposition(Context c) {
        if (view == null || wm == null || lp == null) {
            if (new Config(c).floatEnabled()) {
                show(c);
            }
            return;
        }
        if (!view.isAttachedToWindow()) {
            hide();
            show(c);
            return;
        }
        cfg = new Config(c);
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        ballSize = Math.round(dm.density * 48);
        try {
            lp.width = ballSize;
            lp.height = ballSize;
            applyPosition(c);
            lp.alpha = cfg.floatAlpha() / 100f;
            wm.updateViewLayout(view, lp);
            view.refresh();
        } catch (Throwable t) {
            LogBus.log("悬浮球适配屏幕失败，重建: " + t.getMessage());
            hide();
            show(c);
        }
    }

    /**
     * 刷新悬浮球。
     *
     * 会被 BLE 后台线程调用，所以这里必须 post 到主线程再 invalidate：
     * 直接在后台线程碰 View 会撞 CalledFromWrongThread（国产 ROM 上尤其容易）。
     */
    public static synchronized void refresh() {
        final FloatBallView target = view;
        if (target == null) {
            return;
        }
        try {
            target.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        target.refresh();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void hide() {
        if (view != null && wm != null) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored) {
            }
        }
        view = null;
        wm = null;
        lp = null;
    }
}
