package com.wbswitch.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

/** 到点自动签到：跑一轮签到，发结果通知，再排下一次。 */
public class CheckinWorker extends Worker {

    private static final String CHANNEL_ID = "checkin";

    /** 自动签到结果通知 id。后续签到成功时按同一 id 清除，避免状态栏停留在旧快照。 */
    public static final int NOTIFY_ID = 1001;

    /** 通知里展示失败原因的最大长度，过长会撑爆通知展开区。 */
    private static final int FAIL_REASON_MAX_LEN = 60;

    public CheckinWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        try {
            JSONArray rows = Checkin.checkinAll(ctx, Prefs.excludedAccounts(ctx));
            if (rows.length() == 0) return Result.success();
            int ok = 0, already = 0, fail = 0;
            String firstError = "";
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String result = row.optString("result", "error");
                if ("success".equals(result)) ok++;
                else if ("already".equals(result)) already++;
                else if (!"skipped".equals(result)) {
                    fail++;
                    // 只取第一条失败原因用于通知正文，避免长文本撑爆通知
                    if (firstError.isEmpty()) {
                        firstError = clipFailReason(row.optString("error", ""));
                    }
                }
            }
            notify(ctx, ok, already, fail, firstError);
        } catch (Exception e) {
            // 不能把异常抛给 WorkManager 返回 failure：APPEND 链上挂着的次日任务
            // 会随父任务失败被一并取消，自动签到从此断链
        } finally {
            AutoScheduler.scheduleAfterCurrent(ctx);
        }
        return Result.success();
    }

    /** 截断并清理失败原因文本，避免换行/超长文本破坏通知排版。 */
    private static String clipFailReason(String error) {
        // 先合并 CRLF 再替换单个换行，避免 "\r\n" 被替换成两个连续空格
        String reason = error == null ? ""
                : error.trim().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ');
        if (reason.length() > FAIL_REASON_MAX_LEN) {
            reason = reason.substring(0, FAIL_REASON_MAX_LEN) + "…";
        }
        return reason;
    }

    /**
     * 清除「自动签到完成」结果通知：后续签到成功（首开/手动）时调用，
     * 避免状态栏停留在旧的失败快照。
     */
    public static void clearResultNotification(Context ctx) {
        // 显式防御：调用方可能传 null（如 Activity 已销毁），不依赖异常兜底
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFY_ID);
        } catch (RuntimeException ignored) {
            // 通知服务不可用等运行时异常不应影响签到主流程
        }
    }

    private void notify(Context ctx, int ok, int already, int fail, String failReason) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                    ctx.getString(R.string.notify_channel), NotificationManager.IMPORTANCE_DEFAULT));
        }
        String summary = ctx.getString(R.string.notify_auto_summary, ok, already, fail);
        Notification.Builder builder = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(ctx.getString(R.string.notify_auto_title))
                .setContentText(summary)
                .setContentIntent(AutoScheduler.mainIntent(ctx))
                .setAutoCancel(true);
        // 有失败且有具体原因时，展开态补上失败原因，避免用户只看到「失败 N」却不知为何
        if (fail > 0 && !failReason.isEmpty()) {
            String reasonLine = ctx.getString(R.string.notify_auto_fail_reason, failReason);
            builder.setStyle(new Notification.BigTextStyle().bigText(summary + "\n" + reasonLine));
        }
        Notification n = builder.build();
        try {
            nm.notify(NOTIFY_ID, n);
        } catch (SecurityException ignored) {
        }
    }
}
