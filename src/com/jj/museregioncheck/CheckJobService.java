package com.jj.museregioncheck;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * JobScheduler 兜底 v5:周期 job(15 分钟,持久化,重启不丢)与
 * 划掉任务后的一次性 job 共用。前台服务被杀时由系统拉起本 job,
 * 尝试恢复常驻;拉不起则直接检测一次。
 */
public class CheckJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        KeepAlive.ensureRunning(this, "job");
        // 顺带把闹钟链续上,两条兜底链互相修复
        if (KeepAlive.serviceEnabled(this)) {
            KeepAlive.scheduleAlarm(this, 10L * 60L * 1000L);
        }
        return false; // 同步完成,检测在 RegionChecker 线程池异步跑
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true; // 被系统中断时希望重试
    }
}
