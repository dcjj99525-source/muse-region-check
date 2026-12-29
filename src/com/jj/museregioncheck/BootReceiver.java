package com.jj.museregioncheck;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 多广播唤醒 v5:开机完成 / 开机未解锁(direct boot)/ 应用升级替换后,
 * 若常驻之前开着,恢复前台服务并重排 job+闹钟兜底链。
 * 样本「李跳跳」只声明了 BOOT_COMPLETED 且缺 RECEIVE_BOOT_COMPLETED 权限,
 * 实际靠无障碍重绑+小米自启动;这里权限齐全、广播补全。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        if (!KeepAlive.serviceEnabled(context)) return;
        KeepAlive.scheduleAll(context);
        KeepAlive.ensureRunning(context,
                Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                        ? "upgrade" : "boot");
    }
}
