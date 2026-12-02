package com.vlab.autosleeper.data;

import android.content.Context;

import com.vlab.autosleeper.LogBus;
import com.vlab.autosleeper.core.PulseTable;
import com.vlab.autosleeper.core.SlotMath;
import com.vlab.autosleeper.core.Verdict;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 曲线的唯一缓存与归档处。
 *
 * 替代原来的 PulseStore（9 个公共静态字段，谁都能改）。现在：
 *   - 内存里只有一份 {@link PulseTable}，写入只走 {@link #publishTable}；
 *   - 落盘写「所有有效格」，不再写 0..lastIndex。
 *     原实现跨天后 lastIndex 会变得很小，昨天 22:00-24:00 那段静默丢失。
 *   - 读回时当前格按本机时间重算，界面上的「距今多久」不会错。
 */
public final class PulseRepository {

    private static final String DIR = "pulse";
    /** 保留最近多少天。14 天足够回看，一天也就几 KB。 */
    private static final int KEEP_DAYS = 14;

    private static volatile PulseTable sTable = PulseTable.empty();
    private static volatile Verdict sVerdict;
    private static volatile boolean sSleeping;
    private static volatile long sUpdatedAt;
    /** 当前显示的是不是历史存档，而不是刚拉到的实时曲线。 */
    private static volatile boolean sHistoryView;

    private PulseRepository() {
    }

    // ------------------------------------------------------------ 内存视图

    public static PulseTable current() {
        return sTable;
    }

    /** 最近一次判定结果；还没判定过时为 null。 */
    public static Verdict verdict() {
        return sVerdict;
    }

    public static boolean sleeping() {
        return sSleeping;
    }

    public static long updatedAt() {
        return sUpdatedAt;
    }

    public static boolean isHistoryView() {
        return sHistoryView;
    }

    public static void publishTable(PulseTable table) {
        if (table == null) {
            return;
        }
        sTable = table;
        sUpdatedAt = System.currentTimeMillis();
        sHistoryView = false;
    }

    public static void publishVerdict(Verdict verdict, boolean sleeping) {
        sVerdict = verdict;
        sSleeping = sleeping;
    }

    // ------------------------------------------------------------ 落盘

    /** 覆盖写当天文件。每次拉到的都是整表，所以不需要增量合并。 */
    public static synchronized void save(Context c, PulseTable table) {
        if (table == null || table.isEmpty()) {
            return;
        }
        try {
            File dir = dir(c);
            File f = new File(dir, dayName(System.currentTimeMillis()) + ".csv");
            int[] slots = table.slots();
            StringBuilder sb = new StringBuilder(4096);
            sb.append("#watch=").append(table.watchHour()).append(':').append(table.watchMinute())
                    .append(" valid=").append(table.validCount())
                    .append(" cur=").append(table.curSlot())
                    .append(" saved=").append(System.currentTimeMillis())
                    .append('\n');
            for (int i = 0; i < slots.length; i++) {
                if (SlotMath.valid(slots[i])) {
                    sb.append(i).append(',').append(slots[i]).append('\n');
                }
            }
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            } finally {
                fos.close();
            }
            prune(dir);
        } catch (Throwable t) {
            LogBus.log("曲线落盘失败: " + t);
        }
    }

    /**
     * 从磁盘读回当天（或最近一天）曲线。
     * 内存里已有数据时不动，避免用旧文件盖掉刚拉到的新数据。
     *
     * @return 是否真的读到了东西
     */
    public static synchronized boolean restore(Context c) {
        if (!sTable.isEmpty()) {
            return false;
        }
        File f = todayOrLatest(c);
        PulseTable table = readFile(f);
        if (table == null || table.isEmpty()) {
            return false;
        }
        publishTable(table);
        LogBus.log("已从磁盘恢复 " + f.getName() + " 的 " + table.validCount() + " 格曲线");
        return true;
    }

    /**
     * 把指定的历史存档载入为当前显示的曲线。点历史列表某一项时走这里。
     *
     * 只有显示用的内存表被替换，磁盘上的当天存档不动；
     * 下一次真实拉取会自然覆盖回实时曲线。
     */
    public static synchronized boolean load(Context c, File f) {
        PulseTable table = readFile(f);
        if (table == null || table.isEmpty()) {
            LogBus.log("历史曲线读取失败: " + (f == null ? "没有文件" : f.getName()));
            return false;
        }
        publishTable(table);
        // 历史表没有对应的判定结果，清掉上一张实时表的判定，免得显示串味
        publishVerdict(null, false);
        sHistoryView = true;
        LogBus.log("已载入历史曲线 " + f.getName() + "（" + table.validCount() + " 格）");
        return true;
    }

    /** 回到今天/最近一天的存档。与 restore 不同，这里强制覆盖当前显示。 */
    public static synchronized boolean loadLatest(Context c) {
        boolean ok = load(c, todayOrLatest(c));
        if (ok) {
            // 「回到最新」之后就不该再标成历史存档，否则信息栏一直挂着历史字样
            sHistoryView = false;
        }
        return ok;
    }

    private static File todayOrLatest(Context c) {
        File dir = dir(c);
        File f = new File(dir, dayName(System.currentTimeMillis()) + ".csv");
        return f.exists() ? f : latest(dir);
    }

    /** 解析一个存档文件；失败返回 null，不抛给调用方。 */
    private static PulseTable readFile(File f) {
        if (f == null || !f.exists()) {
            return null;
        }
        try {
            int[] slots = SlotMath.emptySlots();
            int watchHour = -1;
            int watchMinute = -1;

            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#")) {
                        String[] parts = line.substring(1).split(" ");
                        for (int i = 0; i < parts.length; i++) {
                            if (!parts[i].startsWith("watch=")) {
                                continue;
                            }
                            String[] hm = parts[i].substring(6).split(":");
                            if (hm.length >= 2) {
                                watchHour = parseInt(hm[0], -1);
                                watchMinute = parseInt(hm[1], -1);
                            }
                        }
                        continue;
                    }
                    int comma = line.indexOf(',');
                    if (comma <= 0) {
                        continue;
                    }
                    int idx = parseInt(line.substring(0, comma).trim(), -1);
                    int bpm = parseInt(line.substring(comma + 1).trim(), -1);
                    if (idx >= 0 && idx < SlotMath.SLOT_COUNT && SlotMath.valid(bpm)) {
                        slots[idx] = bpm;
                    }
                }
            } finally {
                br.close();
            }
            return PulseTable.restore(slots, watchHour, watchMinute,
                    System.currentTimeMillis());
        } catch (Throwable t) {
            LogBus.log("读取历史曲线失败: " + t);
            return null;
        }
    }

    /** 历史文件列表，新的在前。 */
    public static File[] history(Context c) {
        File[] files = dir(c).listFiles(new java.io.FileFilter() {
            @Override
            public boolean accept(File file) {
                return file.getName().endsWith(".csv");
            }
        });
        if (files == null) {
            return new File[0];
        }
        Arrays.sort(files, NEWEST_FIRST);
        return files;
    }

    /** 单个历史文件的概览：格数、范围、手表时刻。 */
    public static String summary(File f) {
        if (f == null) {
            return "（无）";
        }
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String watch = "";
            int n = 0;
            int min = Integer.MAX_VALUE;
            int max = 0;
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#")) {
                        String[] parts = line.substring(1).split(" ");
                        for (int i = 0; i < parts.length; i++) {
                            if (parts[i].startsWith("watch=")) {
                                watch = "  · 手表 " + parts[i].substring(6);
                            }
                        }
                        continue;
                    }
                    int comma = line.indexOf(',');
                    if (comma <= 0) {
                        continue;
                    }
                    int v = parseInt(line.substring(comma + 1).trim(), -1);
                    if (SlotMath.valid(v)) {
                        n++;
                        min = Math.min(min, v);
                        max = Math.max(max, v);
                    }
                }
            } finally {
                br.close();
            }
            if (n == 0) {
                return f.getName() + "   （空）";
            }
            return String.format(Locale.US, "%s   %d 格   %d~%d bpm%s",
                    f.getName().replace(".csv", ""), n, min, max, watch);
        } catch (Throwable t) {
            return f.getName() + "   读取失败";
        }
    }

    // ------------------------------------------------------------ 存档导出 / 导入
    //
    // 卸载时会连 /data/data/<pkg>/files 整个删掉，App 没有任何办法阻止，
    // allowBackup 也救不回来（卸载会连带清除该包的备份）。
    // 所以只能靠「另存一份到用户自己看得到的地方」。
    //
    // 走系统文件选择器（SAF）而不是自己写公共目录：不需要任何存储权限，
    // Android 7 到 14 行为一致，用户还能自己挑存哪儿、发给谁。

    private static final String ARCHIVE_HEAD = "#autoSleeper-archive v1";
    private static final String DAY_TAG = "##day ";

    /** 导出时的默认文件名。 */
    public static String archiveName() {
        return "autoSleeper-pulse-" + dayName(System.currentTimeMillis()) + ".txt";
    }

    /**
     * 把所有天存档拼成一个文本流，按天分段、内容原样照抄：
     * <pre>
     * #autoSleeper-archive v1
     * ##day 2026-11-30
     * #watch=10:30 valid=88 cur=140 saved=...
     * 12,55
     * 13,54
     * ##day 2026-12-01
     * ...
     * </pre>
     * 不重新编码，导入时能原封不动写回去。
     *
     * @return 导出的天数
     */
    public static synchronized int exportAll(Context c, OutputStream out) throws IOException {
        File[] files = history(c);
        Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
        w.write(ARCHIVE_HEAD);
        w.write('\n');
        for (int i = 0; i < files.length; i++) {
            w.write(DAY_TAG + files[i].getName().replace(".csv", ""));
            w.write('\n');
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(files[i]), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    w.write(line);
                    w.write('\n');
                }
            } finally {
                br.close();
            }
        }
        w.flush();
        return files.length;
    }

    /** 导入结果：写回几天、补了多少格。 */
    public static final class ImportResult {
        public final int days;
        public final int slots;

        ImportResult(int days, int slots) {
            this.days = days;
            this.slots = slots;
        }
    }

    /**
     * 读回 {@link #exportAll} 产出的文本流。
     *
     * 与本地已有存档**合并**而不是覆盖：本机这一格已经有值就保留本机的
     * （通常更新），本机为空才用导入值。这样重装后回灌不会冲掉当天刚拉的数据。
     */
    public static synchronized ImportResult importAll(Context c, InputStream in) throws IOException {
        Map<String, int[]> merged = new LinkedHashMap<String, int[]>();
        Map<String, String> headers = new LinkedHashMap<String, String>();
        int[] cur = null;
        String curDay = null;

        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith(DAY_TAG)) {
                    String day = line.substring(DAY_TAG.length()).trim();
                    // 只认 yyyy-MM-dd 这种形状，别让导入的文件名跑出存档目录
                    if (day.length() < 8 || day.contains("/") || day.contains("\\")
                            || day.contains("..")) {
                        curDay = null;
                        cur = null;
                        continue;
                    }
                    curDay = day;
                    cur = merged.get(day);
                    if (cur == null) {
                        cur = SlotMath.emptySlots();
                        merged.put(day, cur);
                    }
                    continue;
                }
                if (cur == null || curDay == null) {
                    continue;
                }
                if (line.startsWith("#")) {
                    if (line.contains("watch=") && !headers.containsKey(curDay)) {
                        headers.put(curDay, line);
                    }
                    continue;
                }
                int comma = line.indexOf(',');
                if (comma <= 0) {
                    continue;
                }
                int idx = parseInt(line.substring(0, comma).trim(), -1);
                int bpm = parseInt(line.substring(comma + 1).trim(), -1);
                if (idx >= 0 && idx < SlotMath.SLOT_COUNT && SlotMath.valid(bpm)) {
                    cur[idx] = bpm;
                }
            }
        } finally {
            br.close();
        }

        File dir = dir(c);
        int added = 0;
        int days = 0;
        for (Map.Entry<String, int[]> e : merged.entrySet()) {
            String day = e.getKey();
            int[] incoming = e.getValue();
            int[] local = readSlots(new File(dir, day + ".csv"));
            int[] result;
            if (local == null) {
                result = incoming.clone();
                for (int i = 0; i < result.length; i++) {
                    if (SlotMath.valid(result[i])) {
                        added++;
                    }
                }
            } else {
                result = local.clone();
                for (int i = 0; i < incoming.length; i++) {
                    if (!SlotMath.valid(result[i]) && SlotMath.valid(incoming[i])) {
                        result[i] = incoming[i];
                        added++;
                    }
                }
            }
            if (writeSlots(new File(dir, day + ".csv"), headers.get(day), result)) {
                days++;
            }
        }
        prune(dir);
        return new ImportResult(days, added);
    }

    /** 只读格子值，用于合并。没有文件返回 null。 */
    private static int[] readSlots(File f) {
        if (f == null || !f.exists()) {
            return null;
        }
        try {
            int[] slots = SlotMath.emptySlots();
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#")) {
                        continue;
                    }
                    int comma = line.indexOf(',');
                    if (comma <= 0) {
                        continue;
                    }
                    int idx = parseInt(line.substring(0, comma).trim(), -1);
                    int bpm = parseInt(line.substring(comma + 1).trim(), -1);
                    if (idx >= 0 && idx < SlotMath.SLOT_COUNT && SlotMath.valid(bpm)) {
                        slots[idx] = bpm;
                    }
                }
            } finally {
                br.close();
            }
            return slots;
        } catch (Throwable t) {
            LogBus.log("读取 " + f.getName() + " 失败: " + t);
            return null;
        }
    }

    private static boolean writeSlots(File f, String header, int[] slots) {
        try {
            StringBuilder sb = new StringBuilder(4096);
            sb.append(header != null ? header : "#imported=" + System.currentTimeMillis())
                    .append('\n');
            for (int i = 0; i < slots.length; i++) {
                if (SlotMath.valid(slots[i])) {
                    sb.append(i).append(',').append(slots[i]).append('\n');
                }
            }
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            } finally {
                fos.close();
            }
            return true;
        } catch (Throwable t) {
            LogBus.log("写入 " + f.getName() + " 失败: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------ 内部

    private static final Comparator<File> NEWEST_FIRST = new Comparator<File>() {
        @Override
        public int compare(File a, File b) {
            return b.getName().compareTo(a.getName());
        }
    };

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static File dir(Context c) {
        File d = new File(c.getApplicationContext().getFilesDir(), DIR);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    private static String dayName(long at) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(at));
    }

    private static File latest(File dir) {
        File[] files = dir.listFiles(new java.io.FileFilter() {
            @Override
            public boolean accept(File file) {
                return file.getName().endsWith(".csv");
            }
        });
        if (files == null || files.length == 0) {
            return null;
        }
        Arrays.sort(files, NEWEST_FIRST);
        return files[0];
    }

    private static void prune(File dir) {
        File[] files = dir.listFiles(new java.io.FileFilter() {
            @Override
            public boolean accept(File file) {
                return file.getName().endsWith(".csv");
            }
        });
        if (files == null || files.length <= KEEP_DAYS) {
            return;
        }
        Arrays.sort(files, NEWEST_FIRST);
        for (int i = KEEP_DAYS; i < files.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            files[i].delete();
        }
    }
}
