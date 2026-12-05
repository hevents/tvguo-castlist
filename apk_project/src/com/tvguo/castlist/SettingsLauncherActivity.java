package com.tvguo.castlist;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;

/**
 * v28: 系统设置页跳转的中转 Activity。
 *
 * 背景：WebServer 是前台服务，无可见窗口。Android 11 会拦截
 * 「后台应用直接 startActivity」，日志为：
 *   Background activity start ... Abort background activity starts
 * 即使目标 Activity 存在（已解析到 com.android.settings/.Settings$...）也会被拦。
 *
 * 做法：先让本 Activity 瞬时可见（Theme.Translucent.NoTitleBar），
 * 在 onCreate 里立刻再启动系统设置页，然后 finish()。
 * 这样系统认为调用方有可见窗口，允许跳设置；本 Activity 不停留，
 * 也降低被电视果 forceStopPackage 的概率。
 */
public class SettingsLauncherActivity extends Activity {
    public static final String EXTRA_TARGET = "target";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String target = getIntent() != null ? getIntent().getStringExtra(EXTRA_TARGET) : "about";
        String action = "dev".equals(target)
                ? Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                : Settings.ACTION_DEVICE_INFO_SETTINGS;

        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i("CastList", "SettingsLauncherActivity started " + action);
        } catch (Exception e) {
            Log.w("CastList", "SettingsLauncherActivity failed: " + e.getMessage());
        } finally {
            finish();
        }
    }
}
