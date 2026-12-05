package ai.koudai.chat;

import android.media.MediaPlayer;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 云端语音：把文字发给 TTS 接口，拿回音频再播放。
 *
 * 边合成边播：第一段下载完就开声，后面的段落边播边下，不用等整段合成完。
 * 并发用「代次」号控制：每次开始/停止都让代次 +1，旧任务发现自己过期就安静退出。
 */
public class CloudTts {

    private final WebView web;
    private MediaPlayer mp;
    private volatile int generation = 0;
    private volatile String lastError = "";

    /** 已经下载好、可以播的段落（按顺序） */
    private final List<File> ready = new ArrayList<>();
    private volatile boolean synthFinished = false;

    public CloudTts(WebView web) {
        this.web = web;
    }

    /** DeepSeek 官方语音：POST {base}/v1/tools/tts，返回 WAV，用同一个 Key */
    @JavascriptInterface
    public boolean speakDeepSeek(String baseUrl, String apiKey, String voice, String text) {
        if (text == null || text.trim().isEmpty()) return false;
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        if (baseUrl == null || baseUrl.trim().isEmpty()) return false;

        final int gen = startRun();
        String base = baseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/v1")) base = base.substring(0, base.length() - 3);
        final String url1 = base + "/v1/tools/tts";
        final String url2 = base + "/tools/tts";
        final String key = apiKey.trim();
        final String vc = (voice == null || voice.trim().isEmpty()) ? "stella" : voice.trim();
        final List<String> chunks = split(text, 350);
        if (chunks.isEmpty()) return false;
        final File dir = cacheDir();

        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < chunks.size(); i++) {
                    if (gen != generation) return;
                    try {
                        JSONObject body = new JSONObject();
                        body.put("text", chunks.get(i));
                        body.put("voice_id", vc);
                        body.put("format", "wav");
                        File out = new File(dir, "ds_" + gen + "_" + i + ".wav");
                        String err = post(url1, key, body, out);
                        if (err != null && err.startsWith("HTTP 404")) {
                            err = post(url2, key, body, out);
                        }
                        if (gen != generation) return;
                        if (err != null) { fail(gen, err); return; }
                        String prep = prepareWav(out);
                        if (gen != generation) return;
                        if (prep != null) { fail(gen, prep); return; }
                        pushReady(out);
                    } catch (Exception e) {
                        if (gen != generation) return;
                        fail(gen, "构造请求失败");
                        return;
                    }
                }
                synthFinished = true;
            }
        }).start();

        playFrom(gen, 0);
        return true;
    }

    /** 通用 OpenAI 兼容接口：POST {base}/audio/speech，返回 MP3 */
    @JavascriptInterface
    public boolean speak(String baseUrl, String apiKey, String model, String voice, String text, float rate) {
        if (text == null || text.trim().isEmpty()) return false;
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        if (baseUrl == null || baseUrl.trim().isEmpty()) return false;

        final int gen = startRun();
        String b = baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        final String url = b.endsWith("/audio/speech") ? b : b + "/audio/speech";
        final String key = apiKey.trim();
        final String mdl = (model == null || model.trim().isEmpty()) ? "FunAudioLLM/CosyVoice2-0.5B" : model.trim();
        final String vc = (voice == null || voice.trim().isEmpty()) ? "FunAudioLLM/CosyVoice2-0.5B:claire" : voice.trim();
        final float rt = rate;
        final List<String> chunks = split(text, 300);
        if (chunks.isEmpty()) return false;
        final File dir = cacheDir();

        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < chunks.size(); i++) {
                    if (gen != generation) return;
                    try {
                        JSONObject body = new JSONObject();
                        body.put("model", mdl);
                        body.put("input", chunks.get(i));
                        body.put("voice", vc);
                        body.put("response_format", "mp3");
                        if (rt > 0) body.put("speed", Math.min(2.0, Math.max(0.5, rt)));
                        File out = new File(dir, "oa_" + gen + "_" + i + ".mp3");
                        String err = post(url, key, body, out);
                        if (gen != generation) return;
                        if (err != null) { fail(gen, err); return; }
                        pushReady(out);
                    } catch (Exception e) {
                        if (gen != generation) return;
                        fail(gen, "构造请求失败");
                        return;
                    }
                }
                synthFinished = true;
            }
        }).start();

        playFrom(gen, 0);
        return true;
    }

    @JavascriptInterface
    public void stop() {
        generation++;
        synthFinished = true;
        releasePlayer();
    }

    private int startRun() {
        stop();
        lastError = "";
        synchronized (ready) {
            ready.clear();
        }
        synthFinished = false;
        return ++generation;
    }

    private void pushReady(File f) {
        synchronized (ready) {
            ready.add(f);
        }
    }

    private File snapshotAt(int index) {
        synchronized (ready) {
            return index < ready.size() ? ready.get(index) : null;
        }
    }

    private File cacheDir() {
        File dir = new File(web.getContext().getCacheDir(), "tts");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void releasePlayer() {
        web.post(new Runnable() {
            @Override
            public void run() {
                if (mp != null) {
                    try { mp.stop(); } catch (Exception ignored) { }
                    try { mp.release(); } catch (Exception ignored) { }
                    mp = null;
                }
            }
        });
    }

    /** 播第 index 段；还没下载好就等一会儿再看 */
    private void playFrom(final int gen, final int index) {
        web.post(new Runnable() {
            @Override
            public void run() {
                if (gen != generation) return;
                File f = snapshotAt(index);
                if (f != null) { playOne(gen, f, index); return; }
                if (synthFinished) { done(gen); return; }
                web.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        playFrom(gen, index);
                    }
                }, 120);
            }
        });
    }

    private void playOne(final int gen, final File f, final int index) {
        try {
            if (mp != null) {
                try { mp.release(); } catch (Exception ignored) { }
                mp = null;
            }
            mp = new MediaPlayer();
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    playFrom(gen, index + 1);
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    fail(gen, "音频播放失败");
                    return true;
                }
            });
            mp.prepare();
            mp.start();
        } catch (Exception e) {
            fail(gen, "音频播放失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    /**
     * 流式返回的 WAV 头部长度字段常是占位符（0xFFFFFFFF），播放器会拒绝解码。
     * 这里按真实文件大小把 RIFF 和 data 两处的长度改回去；顺便确认它确实是 WAV。
     */
    private static String prepareWav(File f) {
        RandomAccessFile raf = null;
        try {
            long len = f.length();
            if (len < 44) return "音频太短（" + len + " 字节）";
            raf = new RandomAccessFile(f, "rw");
            byte[] head = new byte[(int) Math.min(len, 4096)];
            raf.readFully(head);
            if (!(head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F')) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 6; i++) {
                    int c = head[i] & 0xff;
                    sb.append(c >= 32 && c < 127 ? (char) c : '.');
                }
                return "返回的不是 WAV（开头：" + sb + "）";
            }
            writeLe32(raf, 4, (int) (len - 8));
            int idx = -1;
            for (int i = 12; i + 8 <= head.length; i++) {
                if (head[i] == 'd' && head[i + 1] == 'a' && head[i + 2] == 't' && head[i + 3] == 'a') {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) writeLe32(raf, idx + 4, (int) (len - (idx + 8)));
            return null;
        } catch (Exception e) {
            return "音频写入失败";
        } finally {
            if (raf != null) {
                try { raf.close(); } catch (Exception ignored) { }
            }
        }
    }

    private static void writeLe32(RandomAccessFile raf, long offset, int value) throws Exception {
        raf.seek(offset);
        raf.write(value & 0xff);
        raf.write((value >> 8) & 0xff);
        raf.write((value >> 16) & 0xff);
        raf.write((value >> 24) & 0xff);
    }

    /** 发一个 JSON 请求，把音频写进 out；成功返回 null，失败返回原因 */
    private String post(String url, String key, JSONObject body, File out) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();

            int code = conn.getResponseCode();
            if (code >= 400) {
                String txt = readAll(conn.getErrorStream());
                if (txt.length() > 150) txt = txt.substring(0, 150);
                return "HTTP " + code + (txt.isEmpty() ? "" : " " + txt);
            }
            InputStream in = conn.getInputStream();
            if (in == null) return "没有返回内容";
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            fos.flush();
            fos.close();
            in.close();
            if (out.length() <= 1000) return "返回的音频为空";
            return null;
        } catch (InterruptedIOException e) {
            return "请求超时";
        } catch (Exception e) {
            return "网络错误：" + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void done(int gen) {
        if (gen != generation) return;
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript("window.__ttsDone&&window.__ttsDone()", null);
                } catch (Exception ignored) { }
            }
        });
    }

    private void fail(final int gen, final String msg) {
        if (gen != generation) return;
        lastError = msg;
        web.post(new Runnable() {
            @Override
            public void run() {
                if (gen != generation) return;
                try {
                    web.evaluateJavascript(
                            "window.__ttsError&&window.__ttsError(" + JSONObject.quote(msg) + ")", null);
                } catch (Exception ignored) { }
            }
        });
    }

    private static List<String> split(String text, int max) {
        List<String> out = new ArrayList<>();
        String rest = text == null ? "" : text.trim();
        while (rest.length() > 0) {
            if (rest.length() <= max) {
                out.add(rest);
                break;
            }
            int cut = -1;
            for (int i = Math.min(max, rest.length() - 1); i > max / 2; i--) {
                char c = rest.charAt(i);
                if (c == '。' || c == '！' || c == '？' || c == '\n' || c == '.' || c == '!' || c == '?') {
                    cut = i + 1;
                    break;
                }
            }
            if (cut <= 0) cut = max;
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut).trim();
        }
        return out;
    }
}
