package ai.koudai.chat;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/** 到点发一条"主动消息"通知 */
public class PingReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        SharedPreferences sp = ctx.getSharedPreferences(NotifyBridge.PREFS, Context.MODE_PRIVATE);
        String text = sp.getString("text", "");
        long at = sp.getLong("at", 0L);
        if (text == null || text.trim().isEmpty()) return;

        // 还没到点（系统提前唤醒），重新排一次
        if (at > 0 && System.currentTimeMillis() + 60000L < at) {
            return;
        }

        sp.edit().clear().apply();
        NotifyBridge.ensureChannel(ctx);

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        PendingIntent open = NotifyBridge.openIntent(ctx);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, NotifyBridge.CHANNEL)
                : new Notification.Builder(ctx);
        b.setSmallIcon(R.drawable.ic_stat_ping)
                .setContentTitle("蓝色大肥鱼")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_HIGH);
        }
        try {
            nm.notify(NotifyBridge.NOTIFY_ID, b.build());
        } catch (SecurityException ignored) {
            // 用户关掉了通知权限
        }
    }
}
