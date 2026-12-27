package android.content;

import java.io.File;

/**
 * JVM 单测用的 android.content.Context 桩件。
 * 只实现 Store 用到的三个方法：getFilesDir / getApplicationContext / getSharedPreferences。
 */
public class Context {

    public static final int MODE_PRIVATE = 0;
    public static final int MODE_MULTI_PROCESS = 0x0004;

    private final File filesDir;
    private final SharedPreferences prefs = new SharedPreferences();

    public Context(File filesDir) {
        this.filesDir = filesDir;
    }

    public File getFilesDir() {
        return filesDir;
    }

    public Context getApplicationContext() {
        return this;
    }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs;
    }
}