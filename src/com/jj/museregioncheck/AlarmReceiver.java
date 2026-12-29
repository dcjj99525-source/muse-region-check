package com.jj.museregioncheck;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * AlarmManager 兜底 v5:非精确闹钟每 10 分钟触发,尝试恢复常驻/检测,
 * 并续排下一次。强行停止后闹钟被系统取消,无法自启(系统设计)。
 */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!KeepAlive.serviceEnabled(context)) return;
        KeepAlive.ensureRunning(context, "alarm");
        KeepAlive.scheduleAlarm(context, 10L * 60L * 1000L);
    }
}
