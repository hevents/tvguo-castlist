package android.util;

import java.util.ArrayList;
import java.util.List;

/**
 * JVM 单测用的 android.util.Log 桩件。
 * 作用：把落盘打点接出来，让测试能断言「一次批量删除到底写了几次盘」。
 * 真机上的对应日志：adb logcat -s CastList | grep "Store.save() records="
 */
public final class Log {

    /** 全部日志行（测试可回查） */
    public static final List<String> LINES = new ArrayList<String>();

    /** "Store.save() records=" 的出现次数 = 落盘次数 */
    public static int saveCalls = 0;

    /** true 时把日志打到控制台（排查用） */
    public static boolean echo = false;

    private static void add(String level, String tag, String msg) {
        String line = level + "/" + tag + ": " + msg;
        LINES.add(line);
        if (msg != null && msg.startsWith("Store.save() records=")) saveCalls++;
        if (echo) System.out.println(line);
    }

    public static int v(String tag, String msg) { add("V", tag, msg); return 0; }
    public static int d(String tag, String msg) { add("D", tag, msg); return 0; }
    public static int i(String tag, String msg) { add("I", tag, msg); return 0; }
    public static int w(String tag, String msg) { add("W", tag, msg); return 0; }
    public static int e(String tag, String msg) { add("E", tag, msg); return 0; }
    public static int e(String tag, String msg, Throwable tr) { add("E", tag, msg); return 0; }
    public static String getStackTraceString(Throwable tr) { return String.valueOf(tr); }
}