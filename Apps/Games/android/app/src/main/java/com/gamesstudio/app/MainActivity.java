package com.gamesstudio.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Single Games Studio Android host app containing all current and future games.
 * Serves bundled assets from https://appassets.androidplatform.net/assets/games/
 * so Web Workers, WebAssembly (Stockfish), Web Audio, localStorage, and cookies
 * work reliably 100% offline.
 */
public class MainActivity extends Activity {

    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String HUB_PATH = "/assets/games/index.html";
    private static final String START_URL = "https://" + ASSET_HOST + HUB_PATH;
    private static final int HUB_BG_COLOR = Color.parseColor("#0b0f19");
    private static final long BACK_PRESS_EXIT_WINDOW_MS = 2000L;

    private static final Map<String, String> MIME_TYPES;

    static {
        Map<String, String> m = new HashMap<>();
        m.put("html", "text/html");
        m.put("htm", "text/html");
        m.put("css", "text/css");
        m.put("js", "application/javascript");
        m.put("mjs", "application/javascript");
        m.put("wasm", "application/wasm");
        m.put("json", "application/json");
        m.put("svg", "image/svg+xml");
        m.put("png", "image/png");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("webp", "image/webp");
        m.put("gif", "image/gif");
        m.put("ico", "image/x-icon");
        m.put("mp3", "audio/mpeg");
        m.put("wav", "audio/wav");
        m.put("ogg", "audio/ogg");
        m.put("woff2", "font/woff2");
        m.put("woff", "font/woff");
        m.put("ttf", "font/ttf");
        MIME_TYPES = Collections.unmodifiableMap(m);
    }

    private final Map<String, Integer> gameOrientations = new HashMap<>();

    private FrameLayout rootContainer;
    private WebView webView;
    private View customFullscreenView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private WebViewAssetLoader assetLoader;
    private AppUpdater appUpdater;
    private long lastBackPressMs = 0L;
    private boolean shownBackHint = false;
    private int currentOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        loadGameOrientations();

        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(HUB_BG_COLOR);

        webView = new WebView(this);
        webView.setBackgroundColor(HUB_BG_COLOR);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        rootContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        setContentView(rootContainer);

        applyImmersiveMode();
        registerPredictiveBack();

        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(ASSET_HOST)
                .addPathHandler("/assets/", this::serveAsset)
                .build();

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setTextZoom(100);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.addJavascriptInterface(new GamesStudioBridge(), "GamesStudioApp");
        webView.setWebViewClient(new GameWebViewClient());
        webView.setWebChromeClient(new GameWebChromeClient());

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }

        appUpdater = new AppUpdater(this);
        // Check silently for a newer GitHub Release build shortly after launch.
        webView.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed() && appUpdater != null) {
                appUpdater.checkForUpdates(false);
            }
        }, 1800L);
    }

    private void loadGameOrientations() {
        try (InputStream in = getAssets().open("games/games.json");
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            JSONArray array = new JSONArray(sb.toString());
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) continue;
                String folder = obj.optString("folder", "").trim().toLowerCase(Locale.US);
                String orient = obj.optString("orientation", "auto").trim().toLowerCase(Locale.US);
                if (!folder.isEmpty()) {
                    gameOrientations.put(folder, mapOrientation(orient));
                }
            }
        } catch (Exception ignored) {
            // Fall back to unspecified orientation for all games if metadata cannot be read.
        }
    }

    private static int mapOrientation(String name) {
        if ("landscape".equals(name)) {
            return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        }
        if ("portrait".equals(name)) {
            return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    private void applyOrientationForUrl(@Nullable String url) {
        if (url == null) return;
        Uri uri = Uri.parse(url);
        if (!ASSET_HOST.equalsIgnoreCase(uri.getHost())) return;
        String path = uri.getPath();
        if (path == null) return;

        int target = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        String prefix = "/assets/games/";
        if (path.startsWith(prefix)) {
            String rest = path.substring(prefix.length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                String folder = rest.substring(0, slash).toLowerCase(Locale.US);
                Integer mapped = gameOrientations.get(folder);
                if (mapped != null) {
                    target = mapped;
                }
                if (!shownBackHint) {
                    shownBackHint = true;
                    Toast.makeText(
                            this,
                            "Press Back to return to Games Studio",
                            Toast.LENGTH_SHORT
                    ).show();
                }
            }
        }
        setOrientationSafe(target);
    }

    private void setOrientationSafe(int orientation) {
        if (currentOrientation != orientation) {
            currentOrientation = orientation;
            setRequestedOrientation(orientation);
        }
    }

    private boolean isOnHub(@Nullable String url) {
        if (url == null) return true;
        Uri uri = Uri.parse(url);
        if (!ASSET_HOST.equalsIgnoreCase(uri.getHost())) return false;
        String path = uri.getPath();
        return path == null || path.equals(HUB_PATH) || path.equals("/assets/games/") || path.equals("/assets/games");
    }

    @Nullable
    private WebResourceResponse serveAsset(@NonNull String path) {
        try {
            InputStream stream = getAssets().open(path);
            String mime = resolveMimeType(path);
            String encoding = isTextMime(mime) ? "UTF-8" : null;
            WebResourceResponse response = new WebResourceResponse(mime, encoding, stream);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            response.setResponseHeaders(headers);
            return response;
        } catch (IOException e) {
            return null;
        }
    }

    private static String resolveMimeType(String path) {
        int queryIdx = path.indexOf('?');
        String clean = queryIdx >= 0 ? path.substring(0, queryIdx) : path;
        int hashIdx = clean.indexOf('#');
        clean = hashIdx >= 0 ? clean.substring(0, hashIdx) : clean;
        int dot = clean.lastIndexOf('.');
        if (dot >= 0 && dot < clean.length() - 1) {
            String ext = clean.substring(dot + 1).toLowerCase(Locale.US);
            String mime = MIME_TYPES.get(ext);
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
                || mime.equals("application/javascript")
                || mime.equals("application/json")
                || mime.equals("image/svg+xml");
    }

    private void registerPredictiveBack() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::handleBackAction
            );
        }
    }

    private void handleBackAction() {
        if (customFullscreenView != null) {
            exitCustomFullscreenView();
            return;
        }
        if (webView != null) {
            String currentUrl = webView.getUrl();
            if (!isOnHub(currentUrl)) {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    webView.loadUrl(START_URL);
                }
                return;
            }
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackPressMs <= BACK_PRESS_EXIT_WINDOW_MS) {
            finish();
        } else {
            lastBackPressMs = now;
            Toast.makeText(
                    this,
                    "Press back again to exit Games Studio",
                    Toast.LENGTH_SHORT
            ).show();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            handleBackAction();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            handleBackAction();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void exitCustomFullscreenView() {
        if (customFullscreenView == null) {
            return;
        }
        rootContainer.removeView(customFullscreenView);
        customFullscreenView = null;
        if (webView != null) {
            webView.setVisibility(View.VISIBLE);
        }
        if (customViewCallback != null) {
            customViewCallback.onCustomViewHidden();
            customViewCallback = null;
        }
        applyImmersiveMode();
    }

    private void applyImmersiveMode() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                );
            }
        } else {
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN;
            window.getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    protected void onPause() {
        CookieManager.getInstance().flush();
        if (webView != null) {
            webView.onPause();
            webView.pauseTimers();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.resumeTimers();
            webView.onResume();
        }
        applyImmersiveMode();
        if (appUpdater != null) {
            appUpdater.onResume();
        }
    }

    @Override
    protected void onDestroy() {
        if (appUpdater != null) {
            appUpdater.shutdown();
            appUpdater = null;
        }
        if (webView != null) {
            webView.stopLoading();
            rootContainer.removeView(webView);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private final class GamesStudioBridge {
        @JavascriptInterface
        public void setOrientation(String mode) {
            runOnUiThread(() -> setOrientationSafe(mapOrientation(
                    mode == null ? "auto" : mode.trim().toLowerCase(Locale.US)
            )));
        }

        @JavascriptInterface
        public void goHome() {
            runOnUiThread(() -> {
                if (webView != null) {
                    webView.loadUrl(START_URL);
                }
            });
        }

        @JavascriptInterface
        public void checkForUpdates() {
            runOnUiThread(() -> {
                if (appUpdater != null) {
                    appUpdater.checkForUpdates(true);
                }
            });
        }

        @JavascriptInterface
        public String getAppVersion() {
            return "v" + BuildConfig.VERSION_NAME + " (#" + BuildConfig.VERSION_CODE + ")";
        }
    }

    private final class GameWebViewClient extends WebViewClient {
        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return assetLoader.shouldInterceptRequest(request.getUrl());
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            super.doUpdateVisitedHistory(view, url, isReload);
            applyOrientationForUrl(url);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            applyOrientationForUrl(url);
            applyImmersiveMode();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            String scheme = url.getScheme();
            String host = url.getHost();
            if ("https".equalsIgnoreCase(scheme) && ASSET_HOST.equalsIgnoreCase(host)) {
                return false;
            }
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (Exception ignored) {
                    // No browser available
                }
                return true;
            }
            return true;
        }
    }

    private final class GameWebChromeClient extends WebChromeClient {
        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customFullscreenView != null) {
                callback.onCustomViewHidden();
                return;
            }
            customFullscreenView = view;
            customViewCallback = callback;
            if (webView != null) {
                webView.setVisibility(View.GONE);
            }
            rootContainer.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));
            applyImmersiveMode();
        }

        @Override
        public void onHideCustomView() {
            exitCustomFullscreenView();
        }
    }
}
