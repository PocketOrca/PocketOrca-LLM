package com.dawoer.npullm.mcp.notif;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * vc218：通知汇总的定时闹钟入口。
 *
 * 运行在 :mcp 进程（manifest 声明），由 AlarmManager 的一次性精确闹钟触发
 * （setExactAndAllowWhileIdle → Doze 到点也能醒）。只做一件事：把一次「定时」判定
 * 丢给 NotifRunner（异步线程出稿），判定结束后 NotifRunner 自己排下一次。
 *
 * 命名静态嵌套/独立类（d8 零匿名类铁律，SKILL 硬约束 #1）。
 */
public final class NotifAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (ctx == null) return;
        try {
            NotifRunner.onAlarm(ctx.getApplicationContext());
        } catch (Throwable ignored) {
            // 闹钟线程不能崩；下一轮 tick 兜底
        }
    }
}
