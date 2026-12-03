package ai.koudai.chat;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.JavascriptInterface;

/**
 * 主动消息：把"什么时候提醒"交给系统闹钟，到点由 PingReceiver 发通知。
 * 文案是网页那边提前生成好存进来的，这里只负责定时和弹出。
 */
public class NotifyBridge {

    public static final String CHANNEL = "koudai_ping";
    public static final String PREFS = "koudai_ping";
    private static final int REQ_ALARM = 1001;
    private static final int REQ_OPEN = 1002;
    public static final int NOTIFY_ID = 2001;

    private final Activity act;

    public NotifyBridge(Activity act) {
        this.act = act;
    }

    static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "主动消息", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("大肥鱼主动找你说话");
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
    }

    private PendingIntent alarmIntent(Context ctx) {
        Intent i = new Intent(ctx, PingReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, REQ_ALARM, i, flags);
    }

    @JavascriptInterface
    public void schedule(long atMillis, String text) {
        Context ctx = act.getApplicationContext();
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putLong("at", atMillis).putString("text", text == null ? "" : text).apply();

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long when = Math.max(System.currentTimeMillis() + 5000L, atMillis);
        try {
            am.set(AlarmManager.RTC_WAKEUP, when, alarmIntent(ctx));
        } catch (Exception e) {
            // 有些系统会拒绝；用户打开 App 时仍会补发
            am.set(AlarmManager.RTC, when, alarmIntent(ctx));
        }
    }

    /**
     * 后台 worker 写下的待投递消息，取一次就清空（返回 JSON 字符串，没有则空串）
     */
    @JavascriptInterface
    public String takePending() {
        Context ctx = act.getApplicationContext();
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String p = sp.getString(Proactive.PENDING, "");
        if (p == null) p = "";
        if (p.length() > 0) sp.edit().putString(Proactive.PENDING, "").apply();
        return p;
    }

    @JavascriptInterface
    public void cancelPing() {
        Context ctx = act.getApplicationContext();
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(alarmIntent(ctx));
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().clear().apply();
    }

    @JavascriptInterface
    public boolean canNotify() {
        if (Build.VERSION.SDK_INT >= 33) {
            return act.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) act.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    @JavascriptInterface
    public void requestPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            act.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2001);
        }
    }

    /** 通知点开时用：单例 Intent，带上前台标记 */
    static PendingIntent openIntent(Context ctx) {
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra("ping", true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(ctx, REQ_OPEN, open, flags);
    }
}
