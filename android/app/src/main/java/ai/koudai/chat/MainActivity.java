package ai.koudai.chat;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

/**
 * 外壳：全屏 WebView 加载打包在 assets 里的对话界面。
 * 界面通过 KoudaiNative 桥把数据写进 App 私有目录，不经过浏览器存储。
 */
public class MainActivity extends Activity {

    private static final String DOMAIN = "appassets.androidplatform.net";
    private static final int REQ_FILE = 1001;

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private TtsBridge tts;
    private CloudTts cloudTts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .setDomain(DOMAIN)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });

        // 让 <input type="file"> 在 WebView 里能真正打开选图/选文件界面
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;

                Intent intent = params.createIntent();
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                try {
                    startActivityForResult(intent, REQ_FILE);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });

        web.addJavascriptInterface(new StoreBridge(this), "KoudaiNative");

        // 语音朗读：系统 TTS（离线）+ 云端神经 TTS
        tts = new TtsBridge(web);
        tts.init(this);
        web.addJavascriptInterface(tts, "KoudaiTTS");

        cloudTts = new CloudTts(web);
        web.addJavascriptInterface(cloudTts, "KoudaiCloudTTS");

        // 主动消息：定时 + 通知
        NotifyBridge.ensureChannel(this);
        web.addJavascriptInterface(new NotifyBridge(this), "KoudaiNotify");
        scheduleProactive();

        web.loadUrl("https://" + DOMAIN + "/assets/index.html");
    }

    /** 每小时唤醒一次，让 Proactive 自己判断要不要说话（用系统 JobScheduler，零依赖） */
    private void scheduleProactive() {
        try {
            android.app.job.JobScheduler js =
                    (android.app.job.JobScheduler) getSystemService(android.content.Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            for (android.app.job.JobInfo info : js.getAllPendingJobs()) {
                if (info.getId() == 1001) return;   // 已经排过了
            }
            android.app.job.JobInfo job =
                    new android.app.job.JobInfo.Builder(
                            1001,
                            new android.content.ComponentName(this, ProactiveJobService.class))
                            .setPeriodic(60L * 60L * 1000L)
                            .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY)
                            .setPersisted(true)
                            .build();
            js.schedule(job);
        } catch (Throwable ignored) {
            // 系统不支持就算了，不影响正常聊天
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (filePathCallback != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    if (data.getClipData() != null) {
                        int n = data.getClipData().getItemCount();
                        results = new Uri[n];
                        for (int i = 0; i < n; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (web == null) {
            super.onBackPressed();
            return;
        }
        // 先让页面处理（关弹层/抽屉），没处理掉才退出
        web.evaluateJavascript(
                "(function(){try{return window.__koudaiBack?!!window.__koudaiBack():false}catch(e){return false}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("true".equals(value)) return;
                        if (web != null && web.canGoBack()) {
                            web.goBack();
                            return;
                        }
                        finish();
                    }
                });
    }

    @Override
    protected void onDestroy() {
        if (cloudTts != null) {
            cloudTts.stop();
            cloudTts = null;
        }
        if (tts != null) {
            tts.shutdown();
            tts = null;
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
