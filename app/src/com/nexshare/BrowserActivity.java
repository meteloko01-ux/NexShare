package com.nexshare;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.SafeBrowsingResponse;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Full-screen browser embedded in the NexShare APK.
 *
 * It opens the local NexShare panel at 127.0.0.1, but also supports normal HTTP/HTTPS
 * browsing without handing navigation to an external browser. WebView cookies are kept
 * by Android so the panel's login session survives closing and reopening this screen.
 */
public final class BrowserActivity extends Activity {

    private static final String HOME_URL = "http://127.0.0.1:8080/";
    private static final int FILE_PICKER_REQUEST = 4812;
    private static final int BLUE = 0xFF1E6FD9;

    private WebView webView;
    private EditText address;
    private TextView pageTitle;
    private ProgressBar progress;
    private Button backButton;
    private Button forwardButton;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean filePickerOpen;
    private boolean externalActivityOpen;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BLUE);
        getWindow().setNavigationBarColor(Color.BLACK);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(dp(4), dp(4), dp(4), dp(2));

        backButton = actionButton("‹", v -> goBack());
        backButton.setContentDescription("Voltar");
        actions.addView(backButton, actionParams());
        forwardButton = actionButton("›", v -> goForward());
        forwardButton.setContentDescription("Avançar");
        actions.addView(forwardButton, actionParams());
        Button home = actionButton("⌂", v -> loadHome());
        home.setContentDescription("Início");
        actions.addView(home, actionParams());
        Button reload = actionButton("↻", v -> {
            if (webView != null) webView.reload();
        });
        reload.setContentDescription("Recarregar");
        actions.addView(reload, actionParams());
        root.addView(actions);

        LinearLayout addressRow = new LinearLayout(this);
        addressRow.setOrientation(LinearLayout.HORIZONTAL);
        addressRow.setGravity(Gravity.CENTER_VERTICAL);
        addressRow.setPadding(dp(8), dp(2), dp(8), dp(4));

        address = new EditText(this);
        address.setSingleLine(true);
        address.setTextSize(14);
        address.setHint("Digite um endereço ou pesquise");
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT
            | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setSelectAllOnFocus(true);
        addressRow.addView(address, new LinearLayout.LayoutParams(0, dp(46), 1f));

        Button go = actionButton("Ir", v -> navigateFromAddress());
        addressRow.addView(go, new LinearLayout.LayoutParams(dp(56), dp(44)));
        root.addView(addressRow);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);
        root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));

        pageTitle = new TextView(this);
        pageTitle.setTextColor(0xFF657181);
        pageTitle.setTextSize(12);
        pageTitle.setSingleLine(true);
        pageTitle.setPadding(dp(12), dp(5), dp(12), dp(5));
        pageTitle.setText("NexShare");
        root.addView(pageTitle);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.WHITE);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        if (Build.VERSION.SDK_INT >= 26) settings.setSafeBrowsingEnabled(true);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(url);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                address.setText(url);
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(5);
                updateNavigationButtons();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                address.setText(url);
                pageTitle.setText(view.getTitle() == null ? url : view.getTitle());
                progress.setProgress(100);
                progress.setVisibility(View.GONE);
                updateNavigationButtons();
                cookies.flush();
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                // Never bypass certificate errors inside the embedded browser.
                handler.cancel();
                Toast.makeText(BrowserActivity.this,
                    "Certificado HTTPS inválido; conexão bloqueada.", Toast.LENGTH_LONG).show();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                if (request.isForMainFrame()) {
                    progress.setVisibility(View.GONE);
                    pageTitle.setText("Falha ao carregar: " + error.getDescription());
                }
            }

            @Override
            public void onSafeBrowsingHit(WebView view, WebResourceRequest request,
                    int threatType, SafeBrowsingResponse response) {
                if (Build.VERSION.SDK_INT >= 27) response.backToSafety(true);
                else super.onSafeBrowsingHit(view, request, threatType, response);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title != null && !title.isEmpty()) pageTitle.setText(title);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    filePickerOpen = true;
                    startActivityForResult(intent, FILE_PICKER_REQUEST);
                    return true;
                } catch (Exception e) {
                    filePickerOpen = false;
                    filePathCallback = null;
                    Toast.makeText(BrowserActivity.this,
                        "Não foi possível abrir o seletor de arquivos.", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                try {
                    android.app.DownloadManager manager =
                        (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    android.app.DownloadManager.Request request =
                        new android.app.DownloadManager.Request(Uri.parse(url));
                    request.setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    request.setTitle(android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType));
                    request.setDescription("Download iniciado pelo navegador NexShare");
                    request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                        android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType));
                    String cookie = CookieManager.getInstance().getCookie(url);
                    if (cookie != null && !cookie.isEmpty()) request.addRequestHeader("Cookie", cookie);
                    if (userAgent != null) request.addRequestHeader("User-Agent", userAgent);
                    manager.enqueue(request);
                    Toast.makeText(BrowserActivity.this, "Download iniciado.", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(BrowserActivity.this,
                        "Falha no download: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });

        root.addView(webView, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);

        address.setOnEditorActionListener((v, actionId, event) -> {
            boolean goAction = actionId == EditorInfo.IME_ACTION_GO
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN);
            if (goAction) {
                navigateFromAddress();
                return true;
            }
            return false;
        });

        String initial = getIntent().getStringExtra("url");
        if (initial == null || initial.trim().isEmpty()) initial = HOME_URL;
        webView.loadUrl(initial);
    }

    private Button actionButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(18);
        button.setMinWidth(dp(44));
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setOnClickListener(listener);
        return button;
    }

    private LinearLayout.LayoutParams actionParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        return lp;
    }

    private void navigateFromAddress() {
        String value = address.getText().toString().trim();
        if (value.isEmpty()) return;
        if (!value.matches("(?i)^https?://.*")) {
            boolean local = value.startsWith("localhost") || value.startsWith("127.")
                || value.endsWith(".local") || value.contains(":8080") || value.contains(":8443")
                || value.matches("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$");
            value = (local ? "http://" : "https://") + value;
        }
        webView.loadUrl(value);
        address.clearFocus();
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
            .hideSoftInputFromWindow(address.getWindowToken(), 0);
    }

    private boolean handleNavigation(String url) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) return false;
        if (scheme == null || scheme.isEmpty()) return true;
        try {
            externalActivityOpen = true;
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception e) {
            externalActivityOpen = false;
            Toast.makeText(this, "Nenhum aplicativo pode abrir este endereço.", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    private void goBack() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        updateNavigationButtons();
    }

    private void goForward() {
        if (webView != null && webView.canGoForward()) webView.goForward();
        updateNavigationButtons();
    }

    private void loadHome() {
        if (webView != null) webView.loadUrl(HOME_URL);
    }

    private void updateNavigationButtons() {
        if (backButton != null) backButton.setEnabled(webView != null && webView.canGoBack());
        if (forwardButton != null) forwardButton.setEnabled(webView != null && webView.canGoForward());
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_PICKER_REQUEST) {
            filePickerOpen = false;
            if (filePathCallback != null) {
                Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        externalActivityOpen = false;
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Keep the local server alive while the browser is visible or the file picker
        // is open. If the user backgrounds the app and background mode is disabled,
        // release the foreground server just as MainActivity normally does.
        if (!isChangingConfigurations() && !isFinishing() && !filePickerOpen
                && !externalActivityOpen && !Settings.backgroundRunEnabled(this)
                && ServerService.running) {
            stopService(new Intent(this, ServerService.class));
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (webView != null) {
            webView.stopLoading();
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
