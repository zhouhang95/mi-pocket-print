package com.example.ftpserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机自启：手机重启后自动拉起打印后台服务 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Intent si = new Intent(ctx, WorkService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(si);
        else ctx.startService(si);
    }
}
