package ai.koudai.chat;

import android.media.MediaPlayer;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 云端神经 TTS：把文字发给 OpenAI 兼容的 /audio/speech 接口，拿回音频再播放。
 * 放在 Java 里做，一是绕开 WebView 的跨域限制，二是能边下边播。
 */
public class CloudTts {

    private final WebView web;
    private MediaPlayer mp;
    private Thread worker;
    private volatile boolean cancelled = false;

    public CloudTts(WebView web) {
        this.web = web;
    }

    /**
     * DeepSeek 官方语音：POST {base}/v1/tools/tts，返回 24kHz WAV。
     * 用用户已经在用的那个 Key，不需要额外服务。
     */
    @JavascriptInterface
    public boolean speakDeepSeek(String baseUrl, String apiKey, String voice, String text) {
        stop();
        if (text == null || text.trim().isEmpty()) return false;
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        if (baseUrl == null || baseUrl.trim().isEmpty()) return false;

        String base = baseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/v1")) base = base.substring(0, base.length() - 3);
        final String url = base + "/v1/tools/tts";
        final String key = apiKey.trim();
        final String vc = (voice == null || voice.trim().isEmpty()) ? "stella" : voice.trim();

        final List<String> chunks = split(text, 900);
        if (chunks.isEmpty()) return false;

        final File dir = new File(web.getContext().getCacheDir(), "tts");
        if (!dir.exists()) dir.mkdirs();

        cancelled = false;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                List<File> files = new ArrayList<>();
                try {
                    for (int i = 0; i < chunks.size(); i++) {
                        if (cancelled) return;
                        JSONObject body = new JSONObject();
                        body.put("text", chunks.get(i));
                        body.put("voice_id", vc);
                        body.put("format", "wav");
                        File out = new File(dir, "ds_" + i + ".wav");
                        if (!post(url, key, body, out)) { playError(); return; }
                        files.add(out);
                    }
                } catch (Exception e) {
                    playError();
                    return;
                }
                if (cancelled) return;
                playList(files, 0);
            }
        });
        worker.start();
        return true;
    }

    @JavascriptInterface
    public boolean speak(String baseUrl, String apiKey, String model, String voice, String text, float rate) {
        stop();
        if (text == null || text.trim().isEmpty()) return false;
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        if (baseUrl == null || baseUrl.trim().isEmpty()) return false;

        final String base = baseUrl.trim();
        final String key = apiKey.trim();
        final String mdl = model == null || model.trim().isEmpty() ? "FunAudioLLM/CosyVoice2-0.5B" : model.trim();
        final String vc = voice == null || voice.trim().isEmpty() ? "FunAudioLLM/CosyVoice2-0.5B:claire" : voice.trim();
        final List<String> chunks = split(text, 260);
        if (chunks.isEmpty()) return false;

        final File dir = new File(web.getContext().getCacheDir(), "tts");
        if (!dir.exists()) dir.mkdirs();

        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                List<File> files = new ArrayList<>();
                try {
                    for (int i = 0; i < chunks.size(); i++) {
                        if (cancelled) return;
                        File out = new File(dir, "part_" + i + ".mp3");
                        if (!fetch(base, key, mdl, vc, chunks.get(i), rate, out)) {
                            playError();
                            return;
                        }
                        files.add(out);
                    }
                } catch (Exception e) {
                    playError();
                    return;
                }
                if (cancelled) return;
                playList(files, 0);
            }
        });
        worker.start();
        return true;
    }

    @JavascriptInterface
    public void stop() {
        cancelled = true;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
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

    private boolean fetch(String base, String key, String model, String voice,
                          String text, float rate, File out) {
        try {
            String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
            String url = b.endsWith("/audio/speech") ? b : b + "/audio/speech";

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("input", text);
            body.put("voice", voice);
            body.put("response_format", "mp3");
            if (rate > 0) body.put("speed", Math.min(2.0, Math.max(0.5, rate)));

            return post(url, key, body, out);
        } catch (Exception e) {
            return false;
        }
    }

    /** 发一个 JSON 请求，把返回的音频写进 out */
    private boolean post(String url, String key, JSONObject body, File out) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(90000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();

            if (conn.getResponseCode() >= 400) return false;
            InputStream in = conn.getInputStream();
            if (in == null) return false;
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            fos.flush();
            fos.close();
            in.close();
            return out.length() > 1000;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void playList(final List<File> files, final int index) {
        web.post(new Runnable() {
            @Override
            public void run() {
                if (cancelled) return;
                if (index >= files.size()) {
                    done();
                    return;
                }
                try {
                    if (mp != null) {
                        try { mp.release(); } catch (Exception ignored) { }
                        mp = null;
                    }
                    mp = new MediaPlayer();
                    mp.setDataSource(files.get(index).getAbsolutePath());
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override
                        public void onCompletion(MediaPlayer m) {
                            playList(files, index + 1);
                        }
                    });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                        @Override
                        public boolean onError(MediaPlayer m, int what, int extra) {
                            playError();
                            return true;
                        }
                    });
                    mp.prepare();
                    mp.start();
                } catch (Exception e) {
                    playError();
                }
            }
        });
    }

    private void done() {
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript("window.__ttsDone&&window.__ttsDone()", null);
                } catch (Exception ignored) { }
            }
        });
    }

    private void playError() {
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript("window.__ttsError&&window.__ttsError()", null);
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
