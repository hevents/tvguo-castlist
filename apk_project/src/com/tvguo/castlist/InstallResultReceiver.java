package com.tvguo.castlist;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * v27: APK 安装结果接收器。
 * PackageInstaller.commit() 后，系统把结果通过 PendingIntent 广播发回这里：
 *  - STATUS_SUCCESS(0)：安装成功
 *  - STATUS_PENDING_USER_ACTION(-1)：需要用户确认 —— 提取 CONFIRM_INSTALL Intent 直接拉起确认界面，
 *    用户用遥控器点「安装」即可（Android 安全模型要求，网页/普通 app 无法静默安装其它 APK）
 *  - 其它：失败，记录具体错误码
 * 结果写入 WebServer 静态字段，供网页 /api/installstatus 轮询显示。
 */
public class InstallResultReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        android.content.pm.PackageInstaller pi = null;
        int status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,
                android.content.pm.PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
            WebServer.setInstallResult("success", null);
            Log.i("CastList", "InstallResultReceiver: success");
        } else if (status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // 需要用户在系统安装界面点确认：直接把确认界面拉起来，省得用户去桌面找
            WebServer.setInstallResult("confirm", null);
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(confirm);
                    Log.i("CastList", "InstallResultReceiver: launched confirm UI");
                } catch (Exception e) {
                    Log.w("CastList", "start confirm: " + e.getMessage());
                }
            } else {
                Log.w("CastList", "PENDING_USER_ACTION but no confirm intent");
            }
        } else {
            int legacy = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", -1);
            String detail = "fail:" + status + (legacy >= 0 ? "/legacy=" + legacy : "")
                    + (msg == null ? "" : " " + msg);
            WebServer.setInstallResult(detail, null);
            Log.w("CastList", "InstallResultReceiver: " + detail + " extras=" + intent.getExtras());
        }
    }
}
