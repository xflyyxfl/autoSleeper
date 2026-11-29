package com.vlab.autosleeper.core;

import java.util.Calendar;

/**
 * 一次拉取得到的整张心率表，不可变。
 *
 * 以前这张表散在 {@code BandClient.PulseHistory}、{@code PulseStore} 两处，
 * 各自维护 slots / cur / lastIndex，还要靠调用方自己算窗口。
 * 现在表本身就是唯一数据源：取窗口、算陈旧度、落盘都走它的方法。
 */
public final class PulseTable {

    private static final PulseTable EMPTY =
            new PulseTable(SlotMath.emptySlots(), 0, -1, -1, 0L);

    private final int[] slots;
    private final int curSlot;
    private final int watchHour;
    private final int watchMinute;
    private final long capturedAt;

    private PulseTable(int[] slots, int curSlot, int watchHour, int watchMinute, long capturedAt) {
        this.slots = slots;
        this.curSlot = curSlot;
        this.watchHour = watchHour;
        this.watchMinute = watchMinute;
        this.capturedAt = capturedAt;
    }

    public static PulseTable empty() {
        return EMPTY;
    }

    /**
     * 用手环上报的时刻定位当前格；手环没报时刻时退回本机时间。
     *
     * @param slots  长度应为 {@link SlotMath#SLOT_COUNT}，越界部分忽略
     * @param hour   手环时刻的小时，-1 表示未知
     * @param minute 手环时刻的分钟，-1 表示未知
     */
    public static PulseTable of(int[] slots, int hour, int minute, long nowMs) {
        int[] copy = SlotMath.emptySlots();
        if (slots != null) {
            System.arraycopy(slots, 0, copy, 0, Math.min(slots.length, copy.length));
        }
        int cur;
        if (hour >= 0 && hour < 24 && minute >= 0 && minute < 60) {
            cur = SlotMath.slotOf(hour, minute);
        } else {
            cur = currentSlotOf(nowMs);
        }
        return new PulseTable(copy, cur, hour, minute, nowMs);
    }

    /** 从磁盘恢复：只有格子数据，当前格按本机时间重算（不能用文件里那份，可能已经是昨天的）。 */
    public static PulseTable restore(int[] slots, long nowMs) {
        return restore(slots, -1, -1, nowMs);
    }

    /**
     * 从磁盘恢复，同时保留存档里记录的手表时刻（仅用于显示）。
     * 当前格一律按本机时间算，否则界面上的「距今多久」会错。
     */
    public static PulseTable restore(int[] slots, int watchHour, int watchMinute, long nowMs) {
        int[] copy = SlotMath.emptySlots();
        if (slots != null) {
            System.arraycopy(slots, 0, copy, 0, Math.min(slots.length, copy.length));
        }
        return new PulseTable(copy, currentSlotOf(nowMs), watchHour, watchMinute, nowMs);
    }

    public static int currentSlotOf(long nowMs) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(nowMs);
        return SlotMath.slotOf(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    public int curSlot() {
        return curSlot;
    }

    public int watchHour() {
        return watchHour;
    }

    public int watchMinute() {
        return watchMinute;
    }

    public long capturedAt() {
        return capturedAt;
    }

    /** 格子副本，长度固定 SLOT_COUNT。 */
    public int[] slots() {
        return slots.clone();
    }

    public int at(int slot) {
        return slots[SlotMath.wrap(slot)];
    }

    public int validCount() {
        int n = 0;
        for (int i = 0; i < slots.length; i++) {
            if (SlotMath.valid(slots[i])) {
                n++;
            }
        }
        return n;
    }

    public boolean isEmpty() {
        return validCount() == 0;
    }

    /** 从当前格往前找最近一个有效格的下标；全空返回 -1。 */
    public int lastValidSlot() {
        for (int k = 0; k < SlotMath.SLOT_COUNT; k++) {
            int i = SlotMath.slotAt(curSlot, k);
            if (SlotMath.valid(slots[i])) {
                return i;
            }
        }
        return -1;
    }

    /** 最近一个有效格距今多少分钟；全空返回 Integer.MAX_VALUE。 */
    public int ageMinutes() {
        for (int k = 0; k < SlotMath.SLOT_COUNT; k++) {
            int i = SlotMath.slotAt(curSlot, k);
            if (SlotMath.valid(slots[i])) {
                return k * SlotMath.SLOT_MINUTES;
            }
        }
        return Integer.MAX_VALUE;
    }

    /**
     * 取最近 n 个**已结算**格，空洞保留为 NO_DATA。
     *
     * 右端点是 curSlot-1，不是 curSlot。当前这一格要到下一格才落盘，
     * 把它算进窗口会让每轮都带一个「假缺口」，阈值策略遇到缺口就放弃判定，
     * 表现出来就是永远不判睡（日志里 sd=0.0、数据有缺口）。
     */
    public PulseWindow window(int n) {
        int size = Math.max(1, Math.min(n, SlotMath.SLOT_COUNT));
        int end = SlotMath.slotAt(curSlot, 1);
        int[] out = new int[size];
        for (int k = size - 1; k >= 0; k--) {
            out[size - 1 - k] = slots[SlotMath.slotAt(end, k)];
        }
        return PulseWindow.of(out);
    }

    /** 最近一个已结算格的时刻标签，写日志用。 */
    public String settledLabel() {
        return SlotMath.clockLabel(SlotMath.slotAt(curSlot, 1));
    }

    /** 手环时间标签 "HH:mm"；未知时返回 "--:--"。 */
    public String watchLabel() {
        if (watchHour < 0 || watchMinute < 0) {
            return "--:--";
        }
        return String.format(java.util.Locale.US, "%02d:%02d", watchHour, watchMinute);
    }

    // ------------------------------------------------------------ 日志用的数值回显
    //
    // 图表只画形状不标数字，日志里若只有「N 格有效」这种统计量，
    // 「这一格是没数据，还是数值没变」就永远分不清。下面三个方法把原始格子
    // 按 HH:mm=值 摊开，无数据记作 "--"。

    /** 最近 n 格原始值，含当前还没结算的那格。 */
    public String recentText(int n) {
        int size = Math.max(1, Math.min(n, SlotMath.SLOT_COUNT));
        StringBuilder sb = new StringBuilder();
        for (int k = size - 1; k >= 0; k--) {
            appendSlot(sb, SlotMath.slotAt(curSlot, k));
        }
        return sb.toString();
    }

    /** 最近 n 个**已结算**格，与判定真正用的窗口完全一致（右端点是 curSlot-1）。 */
    public String settledText(int n) {
        int size = Math.max(1, Math.min(n, SlotMath.SLOT_COUNT));
        int end = SlotMath.slotAt(curSlot, 1);
        StringBuilder sb = new StringBuilder();
        for (int k = size - 1; k >= 0; k--) {
            appendSlot(sb, SlotMath.slotAt(end, k));
        }
        return sb.toString();
    }

    /**
     * 与上一张表相比新增或改值的格子；最多列 12 个。
     *
     * @return null 表示没有变化（或没有可比对的基准）
     */
    public String changedText(PulseTable before) {
        if (before == null || before.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (int i = 0; i < SlotMath.SLOT_COUNT; i++) {
            int now = slots[i];
            if (!SlotMath.valid(now)) {
                continue;
            }
            int old = before.at(i);
            if (SlotMath.valid(old) && old == now) {
                continue;
            }
            if (n == 12) {
                sb.append(" …");
                break;
            }
            if (n > 0) {
                sb.append(' ');
            }
            sb.append(SlotMath.clockLabel(i)).append('=').append(now);
            n++;
        }
        return n == 0 ? null : sb.toString();
    }

    private void appendSlot(StringBuilder sb, int slot) {
        int v = slots[SlotMath.wrap(slot)];
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(SlotMath.clockLabel(slot)).append('=')
                .append(SlotMath.valid(v) ? String.valueOf(v) : "--");
    }
}
