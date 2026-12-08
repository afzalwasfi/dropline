package com.dropline.autodj;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final String TAG = "DropLine";
    private static final int REQ_FILES = 41;
    private static final int REQ_NOTIF = 42;
    private static final long START_TIMEOUT_MS = 90_000;

    private static WeakReference<MainActivity> current = new WeakReference<>(null);

    private FrameLayout root;
    private AudioWebView webView;
    private LinearLayout splash;
    private TextView status;
    private ProgressBar progress;
    private Button retry;
    private ValueCallback<Uri[]> fileCallback;
    private volatile boolean destroyed = false;

    static void finishIfRunning() {
        MainActivity a = current.get();
        if (a != null) a.runOnUiThread(a::finishAndRemoveTask);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        getWindow().setStatusBarColor(Color.parseColor("#07070c"));
        getWindow().setNavigationBarColor(Color.parseColor("#07070c"));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#07070c"));
        webView = createWebView();
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        splash = buildSplash();
        root.addView(splash, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        requestNotificationPermission();
        startForegroundService(new Intent(this, DropLineService.class));
        waitForServerThenLoad();
    }

    // ------------------------------------------------------------------ WebView

    private AudioWebView createWebView() {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);  // chrome://inspect
        }
        AudioWebView wv = new AudioWebView(this);
        wv.setBackgroundColor(Color.parseColor("#07070c"));
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        // Everything is served from http://127.0.0.1, so no mixed content is needed.
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Keep the renderer at high priority even when the app is in the background.
        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String host = u.getHost();
                if ("127.0.0.1".equals(host) || "localhost".equals(host)) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && url.startsWith("http://127.0.0.1")) splash.setVisibility(View.GONE);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Don't let a killed/crashed renderer take the whole app down; rebuild the view.
                Log.w(TAG, "WebView renderer gone (crash=" + detail.didCrash() + "), recreating");
                root.removeView(webView);
                webView.destroy();
                webView = createWebView();
                root.addView(webView, 0, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                if (DropLineService.port > 0) webView.loadUrl(serverUrl());
                return true;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                return openFileChooser(callback, params);
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "js: " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        return wv;
    }

    private static String serverUrl() {
        return "http://127.0.0.1:" + DropLineService.port + "/";
    }

    // ------------------------------------------------------------ file chooser

    private boolean openFileChooser(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = callback;
        boolean multiple = params == null
                || params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;
        String[] mimes = {"audio/*", "application/ogg", "video/webm", "video/mp4"};

        Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        open.addCategory(Intent.CATEGORY_OPENABLE);
        open.setType("*/*");
        open.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
        open.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        try {
            startActivityForResult(open, REQ_FILES);
            return true;
        } catch (ActivityNotFoundException e) {
            Intent get = new Intent(Intent.ACTION_GET_CONTENT);
            get.addCategory(Intent.CATEGORY_OPENABLE);
            get.setType("audio/*");
            get.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
            try {
                startActivityForResult(Intent.createChooser(get, getString(R.string.pick_audio)), REQ_FILES);
                return true;
            } catch (ActivityNotFoundException e2) {
                fileCallback = null;
                callback.onReceiveValue(null);
                return true;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_FILES) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        ValueCallback<Uri[]> cb = fileCallback;
        fileCallback = null;
        if (cb == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            }
            if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
            if (!uris.isEmpty()) result = uris.toArray(new Uri[0]);
        }
        cb.onReceiveValue(result);
    }

    // --------------------------------------------------------- server startup

    private void waitForServerThenLoad() {
        setStatus(getString(R.string.starting), false);
        new Thread(() -> {
            long deadline = System.currentTimeMillis() + START_TIMEOUT_MS;
            while (!destroyed && System.currentTimeMillis() < deadline) {
                String err = DropLineService.error;
                if (err != null) {
                    runOnUiThread(() -> setStatus(getString(R.string.start_failed) + "\n\n" + err, true));
                    return;
                }
                int p = DropLineService.port;
                if (p > 0 && healthy(p)) {
                    runOnUiThread(() -> {
                        if (destroyed) return;
                        setStatus(getString(R.string.loading), false);
                        webView.loadUrl(serverUrl());
                    });
                    return;
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (!destroyed) runOnUiThread(() -> setStatus(getString(R.string.start_timeout), true));
        }, "dropline-wait").start();
    }

    private static boolean healthy(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/health").openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(3000);
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------------ splash

    private LinearLayout buildSplash() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setBackgroundColor(Color.parseColor("#07070c"));
        int pad = dp(32);
        l.setPadding(pad, pad, pad, pad);
        l.setClickable(true);  // swallow touches while visible

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher_foreground);
        l.addView(logo, new LinearLayout.LayoutParams(dp(160), dp(160)));

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextColor(Color.parseColor("#ecebff"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setGravity(Gravity.CENTER);
        l.addView(title);

        progress = new ProgressBar(this);
        progress.setIndeterminate(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(40), dp(40));
        plp.topMargin = dp(24);
        l.addView(progress, plp);

        status = new TextView(this);
        status.setTextColor(Color.parseColor("#8b8aa8"));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(16);
        l.addView(status, slp);

        retry = new Button(this);
        retry.setText(R.string.retry);
        retry.setVisibility(View.GONE);
        retry.setOnClickListener(v -> {
            // The service's start is idempotent: it retries only if no server is running.
            DropLineService.error = null;
            startForegroundService(new Intent(this, DropLineService.class));
            waitForServerThenLoad();
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(16);
        l.addView(retry, rlp);
        return l;
    }

    private void setStatus(String text, boolean failed) {
        splash.setVisibility(View.VISIBLE);
        status.setText(text);
        progress.setVisibility(failed ? View.GONE : View.VISIBLE);
        retry.setVisibility(failed ? View.VISIBLE : View.GONE);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    // -------------------------------------------------------------- lifecycle

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Keep the mixer alive: go to the background instead of finishing.
        moveTaskToBack(true);
    }

    // NOTE: onPause/onStop intentionally do NOT call webView.onPause() or
    // webView.pauseTimers(), so Web Audio and the JS scheduler keep running.

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (current.get() == this) current = new WeakReference<>(null);
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        if (webView != null) {
            root.removeView(webView);
            webView.destroy();
        }
        super.onDestroy();
    }
}
