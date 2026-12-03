package ai.koudai.chat;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;

/**
 * 主动消息的判断核心：后台定时醒来，读最近的对话，让模型自己决定要不要开口。
 * 只在 App 用原生存储（state.json）时有效；浏览器存储模式没有可读的文件。
 */
public class Proactive {

    public static final String PENDING = "pending";

    public static boolean run(Context ctx) {
        JSONObject state = readState(ctx);
        if (state == null) return false;

        JSONObject meta = state.optJSONObject("meta");
        if (meta == null) return false;
        JSONObject settings = meta.optJSONObject("settings");
        if (settings == null || !settings.optBoolean("proactive", false)) return false;

        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (hour < 8 || hour >= 23) return false;          // 免打扰

        String curId = meta.optString("currentId", "");
        JSONObject convs = state.optJSONObject("convs");
        if (convs == null || curId.isEmpty()) return false;
        JSONObject conv = convs.optJSONObject(curId);
        if (conv == null) return false;

        JSONArray msgs = conv.optJSONArray("messages");
        if (msgs == null || msgs.length() < 2) return false;

        long lastTs = 0L;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null) lastTs = Math.max(lastTs, m.optLong("ts", 0L));
        }
        long gapMin = lastTs > 0 ? (System.currentTimeMillis() - lastTs) / 60000L : 99999L;
        int minGap = Math.max(5, settings.optInt("proactiveMin", 30));
        if (gapMin < minGap) return false;

        SharedPreferences sp = ctx.getSharedPreferences(NotifyBridge.PREFS, Context.MODE_PRIVATE);
        if (sp.getString(PENDING, "").length() > 0) return false;   // 还有没被读走的消息

        String text;
        try {
            text = ask(settings, msgs, gapMin, hour);
        } catch (Exception e) {
            return false;
        }
        if (text == null || text.isEmpty()) return false;

        savePending(ctx, curId, text);
        notifyUser(ctx, text);
        return true;
    }

    private static JSONObject readState(Context ctx) {
        try {
            File f = new File(new File(ctx.getFilesDir(), "data"), "state.json");
            if (!f.exists()) return null;
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static String ask(JSONObject settings, JSONArray msgs, long gapMin, int hour) throws Exception {
        String key = settings.optString("apiKey", "");
        if (key.isEmpty()) return null;
        String base = settings.optString("baseUrl", "https://api.deepseek.com");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String model = settings.optString("model", "deepseek-flash");

        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, msgs.length() - 16);
        for (int i = start; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            String content = m.optString("content", "").trim();
            if (content.isEmpty()) continue;
            sb.append("user".equals(role) ? "用户：" : "你：")
              .append(content.length() > 200 ? content.substring(0, 200) : content)
              .append('\n');
        }

        String sys = "你在扮演一个会主动找对方说话的角色。现在 " + hour + " 点，距离上次聊天已经 " + gapMin + " 分钟。\n"
                + "判断你要不要主动发一条消息。只输出 JSON：{\"send\":true,\"text\":\"...\"} 或 {\"send\":false}。\n"
                + "规则：\n"
                + "1. 大多数情况 send=false：对话已经结束、没什么新东西可说、或者对方明显在忙，就别打扰。\n"
                + "2. 只有真的还有话没说完、或想起对方在意的事、或隔了很久想问候，才 send=true。\n"
                + "3. text 是一到两句中文口语，不客套，不复述对话，不必每次都提问收尾。\n";

        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("role", "system").put("content", sys));
        arr.put(new JSONObject().put("role", "user").put("content", "【最近对话】\n" + sb + "\n请输出 JSON。"));

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("stream", false);
        body.put("temperature", 0.8);
        body.put("messages", arr);

        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(25000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + key);
        conn.setDoOutput(true);
        OutputStream os = conn.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();

        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) return null;
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) out.append(line);
        br.close();
        conn.disconnect();
        if (code >= 400) return null;

        JSONObject res = new JSONObject(out.toString());
        JSONArray choices = res.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return null;
        JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
        String content = msg == null ? "" : msg.optString("content", "");

        int a = content.indexOf('{');
        int b = content.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        JSONObject plan = new JSONObject(content.substring(a, b + 1));
        if (!plan.optBoolean("send", false)) return null;
        String text = plan.optString("text", "").trim();
        if (text.isEmpty()) return null;
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    private static void savePending(Context ctx, String convId, String text) {
        SharedPreferences sp = ctx.getSharedPreferences(NotifyBridge.PREFS, Context.MODE_PRIVATE);
        JSONObject j = new JSONObject();
        try {
            j.put("convId", convId);
            j.put("text", text);
        } catch (Exception ignored) { }
        sp.edit().putString(PENDING, j.toString()).apply();
    }

    private static void notifyUser(Context ctx, String text) {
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) b.setPriority(Notification.PRIORITY_HIGH);
        try {
            nm.notify(NotifyBridge.NOTIFY_ID, b.build());
        } catch (SecurityException ignored) { }
    }
}
