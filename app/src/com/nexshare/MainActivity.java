package com.nexshare;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings.Secure;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;

public class MainActivity extends Activity {

    private static final int BLUE = 0xFF1E6FD9;
    private TextView status, urlHost, urlIp, davUrl, davHint, permNote, bgStatus;
    private Button toggle, permBtn, bgBtn;
    private Switch davSwitch;
    private Switch tunSwitch;
    private TextView tunStatus, tunUrl, tunDav, tunDesc;
    private Button tunCopy, tunShare, tunDiag;
    private RadioGroup authGroup;
    private LinearLayout authDetail;
    private boolean openingBrowser;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        public void run() {
            refresh();
            handler.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BLUE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFEEF3F9);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(BLUE);
        header.setPadding(dp(24), dp(28), dp(24), dp(28));
        TextView title = text("NexShare", 28, Color.WHITE, true);
        TextView sub = text("Share phone files via web browser on the same Wi-Fi", 14, 0xDDFFFFFF, false);
        status = text("", 15, Color.WHITE, true);
        status.setPadding(0, dp(14), 0, 0);
        header.addView(title);
        header.addView(sub);
        header.addView(status);
        root.addView(header);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(16), dp(16), dp(24));
        root.addView(body);

        // Language selector: Portuguese is the default for new installs.
        LinearLayout languageCard = card(body);
        languageCard.addView(text("Idioma / Language", 15, 0xFF1D2733, true));
        RadioGroup languageGroup = new RadioGroup(this);
        RadioButton portuguese = new RadioButton(this);
        portuguese.setText(tr("Português (Brasil)"));
        portuguese.setTag("pt-BR");
        portuguese.setChecked("pt-BR".equals(Settings.uiLanguage(this)));
        languageGroup.addView(portuguese);
        RadioButton english = new RadioButton(this);
        english.setText(tr("English"));
        english.setTag("en");
        english.setChecked("en".equals(Settings.uiLanguage(this)));
        languageGroup.addView(english);
        languageGroup.setOnCheckedChangeListener((group, id) -> {
            View selected = group.findViewById(id);
            if (selected == null) return;
            Settings.setUiLanguage(this, (String) selected.getTag());
            recreate();
        });
        languageCard.addView(languageGroup);

        toggle = new Button(this);
        toggle.setAllCaps(false);
        toggle.setTextSize(17);
        toggle.setTextColor(Color.WHITE);
        toggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (ServerService.running) stopService(new Intent(MainActivity.this, ServerService.class));
                else startServer();
                handler.postDelayed(new Runnable() {
                    public void run() {
                        refresh();
                    }
                }, 400);
            }
        });
        body.addView(toggle, new LinearLayout.LayoutParams(-1, dp(56)));

        Button browserButton = new Button(this);
        browserButton.setAllCaps(false);
        browserButton.setTextSize(16);
        browserButton.setText(tr("Open built-in browser"));
        browserButton.setOnClickListener(v -> openEmbeddedBrowser());
        LinearLayout.LayoutParams browserLp = new LinearLayout.LayoutParams(-1, dp(50));
        browserLp.topMargin = dp(8);
        body.addView(browserButton, browserLp);

        LinearLayout card = card(body);
        card.addView(text("Open from a computer or other phone on the same Wi-Fi", 13, 0xFF6B7785, false));
        urlHost = link(card);
        urlIp = link(card);
        TextView hint = text("If nexshare.local does not open, use the IP address link instead", 12, 0xFF8A96A3, false);
        hint.setPadding(0, dp(8), 0, 0);
        card.addView(hint);

        LinearLayout authCard = card(body);
        authCard.addView(text("Login Mode", 15, 0xFF1D2733, true));
        authGroup = new RadioGroup(this);
        String[] modes = {Settings.MODE_PIN, Settings.MODE_PASSWORD, Settings.MODE_NONE};
        String[] labels = {"Random 6-digit PIN", "Username + Password", "No login required"};
        for (int i = 0; i < modes.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(tr(labels[i]));
            rb.setTextSize(15);
            rb.setId(View.generateViewId());
            rb.setTag(modes[i]);
            rb.setChecked(modes[i].equals(Settings.authMode(this)));
            authGroup.addView(rb);
        }
        authGroup.setOnCheckedChangeListener((g, id) -> {
            View rb = g.findViewById(id);
            if (rb == null) return;
            Settings.setAuthMode(this, (String) rb.getTag());
            applyAuthMode();
            if (ServerService.running) startServer(); // re-apply (tunnel may force auth)
        });
        authCard.addView(authGroup);
        authDetail = new LinearLayout(this);
        authDetail.setOrientation(LinearLayout.VERTICAL);
        authDetail.setPadding(0, dp(8), 0, 0);
        authCard.addView(authDetail);

        LinearLayout screenCard = card(body);
        Switch screenSwitch = new Switch(this);
        screenSwitch.setText(tr("Keep screen on while sharing"));
        screenSwitch.setTextSize(15);
        screenSwitch.setChecked(Settings.keepScreenOn(this));
        screenSwitch.setOnCheckedChangeListener((v, on) -> {
            Settings.setKeepScreenOn(this, on);
            applyKeepScreen();
            if (ServerService.running) startServer(); // re-apply svc power stayon for root
        });
        screenCard.addView(screenSwitch);
        screenCard.addView(text(Flavor.ROOT ? "Root edition: Screen stays on across other apps (svc power stayon)" : "Screen stays on only while this app is open", 12, 0xFF8A96A3, false));

        LinearLayout bgCard = card(body);
        bgCard.addView(text("Background & Screen Off", 15, 0xFF1D2733, true));
        bgStatus = text("", 13, 0xFF6B7785, false);
        bgCard.addView(bgStatus);
        bgBtn = new Button(this);
        bgBtn.setAllCaps(false);
        bgBtn.setText(tr("Allow Unrestricted Background"));
        bgBtn.setOnClickListener(v -> requestBatteryExemption());
        bgCard.addView(bgBtn);

        Switch backgroundSwitch = new Switch(this);
        backgroundSwitch.setText(tr("Keep server running in background (screen off / app closed)"));
        backgroundSwitch.setTextSize(14);
        backgroundSwitch.setChecked(Settings.backgroundRunEnabled(this));
        bgCard.addView(backgroundSwitch);

        Switch bootSwitch = new Switch(this);
        bootSwitch.setText(tr("Start server automatically on device boot"));
        bootSwitch.setTextSize(14);
        bootSwitch.setChecked(Settings.bootStartEnabled(this) && Settings.backgroundRunEnabled(this));
        bootSwitch.setEnabled(Settings.backgroundRunEnabled(this));
        bootSwitch.setOnCheckedChangeListener((v, on) -> Settings.setBootStartEnabled(this, on));
        bgCard.addView(bootSwitch);

        backgroundSwitch.setOnCheckedChangeListener((v, on) -> {
            Settings.setBackgroundRunEnabled(this, on);
            bootSwitch.setEnabled(on);
            if (!on) {
                Settings.setBootStartEnabled(this, false);
                bootSwitch.setChecked(false);
                if (ServerService.running) stopService(new Intent(this, ServerService.class));
                Toast.makeText(this, tr("Servidor em segundo plano desativado"), Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, tr("Servidor em segundo plano ativado"), Toast.LENGTH_SHORT).show();
                if (!ServerService.running) startServer();
            }
        });
        bgCard.addView(text("Desligue as duas opções para o NexShare não iniciar sozinho.", 12, 0xFF8A96A3, false));

        LinearLayout davCard = card(body);
        davCard.addView(text("WebDAV (Windows Network Drive)", 15, 0xFF1D2733, true));
        davSwitch = new Switch(this);
        davSwitch.setText(tr("Enable WebDAV Server"));
        davSwitch.setTextSize(15);
        davSwitch.setChecked(Settings.webdavEnabled(this));
        davSwitch.setOnCheckedChangeListener((v, on) -> {
            if (on) Settings.requireLogin(this);
            Settings.setWebdavEnabled(this, on);
            applyAuthMode();
            refresh();
        });
        davCard.addView(davSwitch);
        davUrl = link(davCard);
        davHint = text("", 12, 0xFF8A96A3, false);
        davHint.setPadding(0, dp(6), 0, 0);
        davCard.addView(davHint);

        LinearLayout tunCard = card(body);
        tunCard.addView(text("Remote Access / Internet (Cloudflare)", 15, 0xFF1D2733, true));
        tunSwitch = new Switch(this);
        tunSwitch.setText(tr("Enable 1-Click Internet Tunnel"));
        tunSwitch.setTextSize(15);
        tunSwitch.setChecked(TunnelManager.get(this).state() != TunnelManager.State.OFF);
        tunCard.addView(tunSwitch);

        tunStatus = text("", 13, 0xFF6B7785, false);
        tunStatus.setPadding(0, dp(4), 0, 0);
        tunCard.addView(tunStatus);

        tunUrl = link(tunCard);
        tunUrl.setVisibility(View.GONE);

        LinearLayout tunBtns = new LinearLayout(this);
        tunBtns.setOrientation(LinearLayout.HORIZONTAL);
        tunBtns.setPadding(0, dp(6), 0, 0);

        tunCopy = new Button(this);
        tunCopy.setAllCaps(false);
        tunCopy.setText(tr("Copy Public Link"));
        tunCopy.setVisibility(View.GONE);
        tunBtns.addView(tunCopy, new LinearLayout.LayoutParams(0, -2, 1f));

        tunShare = new Button(this);
        tunShare.setAllCaps(false);
        tunShare.setText(tr("Share"));
        tunShare.setVisibility(View.GONE);
        LinearLayout.LayoutParams shareLp = new LinearLayout.LayoutParams(0, -2, 1f);
        shareLp.setMarginStart(dp(8));
        tunBtns.addView(tunShare, shareLp);
        tunCard.addView(tunBtns);

        tunSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            if (isChecked) {
                Settings.requireLogin(this);
                applyAuthMode();
                new Thread(() -> {
                    try {
                        // Reuse a saved named-tunnel token; otherwise a throwaway quick tunnel.
                        String savedToken = Settings.tunnelToken(MainActivity.this);
                        boolean named = savedToken != null && !savedToken.isEmpty();
                        TunnelManager.get(MainActivity.this).start(named ? "named" : "quick", named ? savedToken : null);
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(MainActivity.this, tr("Error: ") + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }).start();
            } else {
                TunnelManager.get(MainActivity.this).stop();
            }
            refresh();
        });

        tunCopy.setOnClickListener(v -> {
            String u = TunnelManager.get(MainActivity.this).url();
            if (u != null && !u.isEmpty()) {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("NexShare Public URL", u));
                Toast.makeText(MainActivity.this, tr("Link copied: ") + u, Toast.LENGTH_SHORT).show();
            }
        });

        tunShare.setOnClickListener(v -> {
            String u = TunnelManager.get(MainActivity.this).url();
            if (u != null && !u.isEmpty()) {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, u);
                startActivity(Intent.createChooser(send, "Share Public Link"));
            }
        });

        tunDav = text("", 12, 0xFF7C3AED, true);
        tunDav.setPadding(0, dp(8), 0, 0);
        tunDav.setVisibility(View.GONE);
        tunDav.setOnClickListener(v -> {
            Object url = v.getTag();
            if (url == null) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("NexShare WebDAV", url.toString()));
            Toast.makeText(this, tr("WebDAV URL copied"), Toast.LENGTH_SHORT).show();
        });
        tunCard.addView(tunDav);

        tunDiag = new Button(this);
        tunDiag.setAllCaps(false);
        tunDiag.setText(tr("Tunnel diagnostics"));
        tunDiag.setOnClickListener(v -> showTunnelDiagnostics());
        tunCard.addView(tunDiag);

        tunDesc = text("Works from anywhere (schools, restricted networks, 4G/5G) without opening router ports. With WebDAV on, you also get a public HTTPS network-drive URL.", 12, 0xFF8A96A3, false);
        tunDesc.setPadding(0, dp(6), 0, 0);
        tunCard.addView(tunDesc);

        LinearLayout permCard = card(body);
        permNote = text("", 14, 0xFF1D2733, false);
        permCard.addView(permNote);
        permBtn = new Button(this);
        permBtn.setAllCaps(false);
        permBtn.setText(tr("Grant All Files Access"));
        permBtn.setOnClickListener(v -> requestFileAccess());
        permCard.addView(permBtn);

        if (Flavor.ROOT) {
            LinearLayout rootCard = card(body);
            TextView rootState = text("", 14, 0xFF1D2733, false);
            rootCard.addView(text("NexShare Root Edition", 15, 0xFF1D2733, true));
            rootCard.addView(rootState);
            Button rootBtn = new Button(this);
            rootBtn.setAllCaps(false);
            rootBtn.setText(tr("Request root permission"));
            rootBtn.setOnClickListener(v -> new Thread(() -> {
                RootShell.resetCheck();
                boolean ok = RootShell.available();
                runOnUiThread(() -> rootState.setText(tr(ok ? "✓ Root access granted — Terminal, screen mirror and package installer enabled" : "Root not granted (tap Allow in KernelSU/Magisk/APatch/SuperSU)")));
            }).start());
            rootCard.addView(rootBtn);
            new Thread(() -> {
                boolean ok = RootShell.available();
                runOnUiThread(() -> rootState.setText(tr(ok ? "✓ Root access granted — Terminal, screen mirror and package installer enabled" : "Root not granted (tap button below to request)")));
            }).start();
        }

        LinearLayout updateCard = card(body);
        updateCard.addView(text("App Version & Updates", 15, 0xFF1D2733, true));
        TextView verText = text(tr("Installed: v") + Flavor.VERSION + (Flavor.ROOT ? tr(" (Root Edition)") : tr(" (Standard)")), 13, 0xFF6B7785, false);
        verText.setPadding(0, dp(2), 0, dp(6));
        updateCard.addView(verText);

        Switch autoUpdateSwitch = new Switch(this);
        autoUpdateSwitch.setText(tr("Auto-update in background (idle only)"));
        autoUpdateSwitch.setChecked(Settings.autoUpdateEnabled(this));
        autoUpdateSwitch.setPadding(0, dp(4), 0, dp(6));
        autoUpdateSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            Settings.setAutoUpdateEnabled(this, isChecked);
            if (isChecked) AutoUpdater.get(this).triggerCheck();
        });
        updateCard.addView(autoUpdateSwitch);

        TextView autoUpdateHint = text("Silently updates when no files are being transferred", 11, 0xFF8A95A5, false);
        autoUpdateHint.setPadding(0, 0, 0, dp(8));
        updateCard.addView(autoUpdateHint);

        TextView updateStatus = text("", 13, 0xFF1D2733, false);
        updateStatus.setVisibility(View.GONE);
        updateCard.addView(updateStatus);

        Button checkUpdateBtn = new Button(this);
        checkUpdateBtn.setAllCaps(false);
        checkUpdateBtn.setText(tr("Check for updates"));
        updateCard.addView(checkUpdateBtn);

        Button installUpdateBtn = new Button(this);
        installUpdateBtn.setAllCaps(false);
        installUpdateBtn.setText(tr("Download & Install Update"));
        installUpdateBtn.setVisibility(View.GONE);
        updateCard.addView(installUpdateBtn);

        checkUpdateBtn.setOnClickListener(v -> {
            checkUpdateBtn.setEnabled(false);
            checkUpdateBtn.setText(tr("Checking for updates..."));
            updateStatus.setVisibility(View.VISIBLE);
            updateStatus.setText(tr("Connecting to GitHub..."));
            new Thread(() -> {
                try {
                    GitHubRelease.Release rel = GitHubRelease.latest();
                    String latestVer = rel.version;
                    String dlUrl = rel.downloadUrl;
                    boolean hasUpdate = AutoUpdater.isNewerVersion(latestVer, Flavor.VERSION)
                        && dlUrl != null && !dlUrl.isEmpty();
                    final String finalDlUrl = dlUrl == null ? "" : dlUrl;
                    final String finalLatestVer = latestVer;
                    final boolean finalHasUpdate = hasUpdate;
                    runOnUiThread(() -> {
                        checkUpdateBtn.setEnabled(true);
                        checkUpdateBtn.setText(tr("Check for updates"));
                        if (finalHasUpdate) {
                            updateStatus.setText(tr("🎉 New version available: v") + finalLatestVer);
                            installUpdateBtn.setVisibility(View.VISIBLE);
                            installUpdateBtn.setText(tr("Download & Install Update") + " v" + finalLatestVer);
                            installUpdateBtn.setOnClickListener(iv -> downloadAndInstall(finalDlUrl, installUpdateBtn, updateStatus));
                        } else if (!finalDlUrl.isEmpty()) {
                            updateStatus.setText(tr("✓ App is up to date (v") + Flavor.VERSION + ")");
                            installUpdateBtn.setVisibility(View.VISIBLE);
                            installUpdateBtn.setText(tr("Reinstall v") + Flavor.VERSION);
                            installUpdateBtn.setOnClickListener(iv -> downloadAndInstall(finalDlUrl, installUpdateBtn, updateStatus));
                        } else {
                            updateStatus.setText(tr("✓ App is up to date (v") + Flavor.VERSION + ")");
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        checkUpdateBtn.setEnabled(true);
                        checkUpdateBtn.setText(tr("Check for updates"));
                        updateStatus.setText(tr("Error: ") + e.getMessage());
                    });
                }
            }).start();
        });

        applyAuthMode();
        applyKeepScreen();
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        if (Build.VERSION.SDK_INT >= 23 && isBatteryOptimized()) requestBatteryExemption();
        if (!hasFileAccess()) requestFileAccess();
        else if (!ServerService.running && Settings.backgroundRunEnabled(this)) startServer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        openingBrowser = false;
        if (Settings.backgroundRunEnabled(this) && hasFileAccess() && !ServerService.running && !startedOnce) startServer();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Background sharing is off: stop as soon as the app stops being visible, so the
        // foreground service/wake locks cannot keep the phone active behind the user.
        if (!isChangingConfigurations() && !openingBrowser
                && !Settings.backgroundRunEnabled(this) && ServerService.running) {
            stopService(new Intent(this, ServerService.class));
        }
    }

    private boolean startedOnce;

    /** Rebuilds the login-mode detail area. Not called from the periodic refresh (keeps text fields stable). */
    private void applyAuthMode() {
        authDetail.removeAllViews();
        String mode = Settings.authMode(this);
        if (Settings.MODE_PIN.equals(mode)) {
            TextView pin = text(Settings.pin(this), 34, 0xFF1D2733, true);
            pin.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            pin.setLetterSpacing(0.15f);
            pin.setPadding(0, dp(4), 0, dp(4));
            authDetail.addView(pin);
            Button newPin = new Button(this);
            newPin.setAllCaps(false);
            newPin.setText(tr("Generate new PIN"));
            newPin.setOnClickListener(v -> applyAuthModeAfter(() -> Settings.regeneratePin(this)));
            authDetail.addView(newPin);
            authDetail.addView(text("Enter this PIN when opening the web UI from other devices", 12, 0xFF8A96A3, false));
        } else if (Settings.MODE_PASSWORD.equals(mode)) {
            EditText user = new EditText(this);
            user.setHint(tr("Username"));
            user.setText(Settings.username(this));
            user.setTextSize(15);
            user.setSingleLine(true);
            authDetail.addView(user);
            EditText pass = new EditText(this);
            pass.setHint(Settings.hasPassword(this) ? tr("New password (leave blank = unchanged)") : tr("Set password"));
            pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            pass.setTextSize(15);
            pass.setSingleLine(true);
            authDetail.addView(pass);
            TextView st = text("", 13, 0xFF2FB36B, false);
            st.setPadding(0, dp(6), 0, 0);
            Button save = new Button(this);
            save.setAllCaps(false);
            save.setText(tr("Save"));
            save.setOnClickListener(v -> {
                Settings.setUsername(this, user.getText().toString());
                String pw = pass.getText().toString();
                if (!pw.isEmpty()) Settings.setPassword(this, pw);
                pass.setText(tr(""));
                boolean ready = Settings.hasPassword(this);
                st.setText(ready ? tr("✓ Saved") : tr("⚠ Password not set"));
                st.setTextColor(ready ? 0xFF2FB36B : 0xFFE5484D);
                Toast.makeText(this, tr("Saved"), Toast.LENGTH_SHORT).show();
            });
            authDetail.addView(save);
            if (!Settings.hasPassword(this)) {
                st.setText(tr("⚠ Password not set — set one to enable login"));
                st.setTextColor(0xFFE5484D);
            }
            authDetail.addView(st);
        } else {
            authDetail.addView(text("⚠ No login required: Anyone on the same network can access your files", 13, 0xFFB5651D, false));
        }
    }

    /** Shows what the tunnel preflight found (binary, DNS, reachability) plus the last log lines. */
    private void showTunnelDiagnostics() {
        TunnelManager tm = TunnelManager.get(this);
        StringBuilder sb = new StringBuilder();
        try {
            org.json.JSONObject d = tm.diagnose();
            sb.append("cloudflared: ").append(d.optBoolean("supported") ? "ok" : "ausente").append(" (")
              .append(d.optString("arch", "?")).append(")\n")
              .append("Executável: ").append(d.optBoolean("executable") ? "sim" : "não").append("\n")
              .append("Internet: ").append(d.optBoolean("internet") ? "sim" : "NÃO").append("\n")
              .append("DNS do celular: ").append(d.optString("dns", "-")).append("\n")
              .append("api.trycloudflare.com: ").append(d.optString("api", "-")).append("\n")
              .append("region1.v2.argotunnel.com: ").append(d.optString("edge", "-")).append("\n")
              .append("Estado: ").append(d.optString("state", "-")).append(" · tentativa ")
              .append(d.optInt("attempt", 0) + 1).append("/3\n");
            String why = d.optString("explain", "");
            if (!why.isEmpty()) sb.append("\nDiagnóstico: ").append(why).append("\n");
        } catch (Exception e) {
            sb.append("Falha no diagnóstico: ").append(e.getMessage()).append("\n");
        }
        String logs = tm.logTail();
        if (logs != null && !logs.isEmpty()) sb.append("\nÚltimos logs:\n").append(logs);
        new android.app.AlertDialog.Builder(this)
            .setTitle(tr("Tunnel diagnostics"))
            .setMessage(sb.toString())
            .setPositiveButton(tr("Close"), null)
            .show();
    }

    private void applyAuthModeAfter(Runnable r) {
        r.run();
        applyAuthMode();
    }

    private void applyKeepScreen() {
        if (Settings.keepScreenOn(this)) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** Opens the NexShare web panel inside this APK instead of launching Chrome. */
    private void openEmbeddedBrowser() {
        if (!hasFileAccess()) {
            Toast.makeText(this, tr("Grant file access before opening the panel"), Toast.LENGTH_LONG).show();
            requestFileAccess();
            return;
        }
        if (ServerService.running) {
            openingBrowser = true;
            startActivity(new Intent(this, BrowserActivity.class));
            return;
        }

        Toast.makeText(this, tr("Starting NexShare server..."), Toast.LENGTH_SHORT).show();
        startServer();
        final long deadline = System.currentTimeMillis() + 12_000L;
        handler.post(new Runnable() {
            @Override public void run() {
                if (ServerService.running) {
                    openingBrowser = true;
                    startActivity(new Intent(MainActivity.this, BrowserActivity.class));
                } else if (System.currentTimeMillis() < deadline) {
                    handler.postDelayed(this, 250L);
                } else {
                    Toast.makeText(MainActivity.this,
                        tr("The local server could not be started"), Toast.LENGTH_LONG).show();
                    refresh();
                }
            }
        });
    }

    private void startServer() {
        startedOnce = true;
        Intent i = new Intent(this, ServerService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == 1 && Settings.backgroundRunEnabled(this) && hasFileAccess() && !ServerService.running) startServer();
        refresh();
    }

    private void refresh() {
        boolean on = ServerService.running;
        Inet4Address ip = MdnsResponder.lanAddress();
        if (on) {
            boolean eco = ServerService.isEcoMode();
            double temp = WebApi.readCpuTemp();
            if (temp <= 0) {
                Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (bat != null) temp = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
            }
            String tempStr = temp > 0 ? " · " + (Math.round(temp * 10.0) / 10.0) + "°C" : "";
            status.setText(("pt-BR".equals(Settings.uiLanguage(this)) ? "● Em execução (" : "● Running (") + tr(eco ? "🌱 Eco" : "⚡ Active") + tempStr + ")");
        }
        else if (ServerService.lastError != null) status.setText(tr("● Failed to start: ") + ServerService.lastError);
        else status.setText(tr("○ Stopped"));
        toggle.setText(tr(on ? "Stop Sharing" : "Start Sharing"));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(on ? 0xFFE5484D : BLUE);
        toggle.setBackground(bg);

        String host = "http://" + MdnsResponder.HOST + ":" + ServerService.PORT + "  |  https://" + MdnsResponder.HOST + ":" + ServerService.HTTPS_PORT;
        urlHost.setText(host);
        urlHost.setTag("http://" + MdnsResponder.HOST + ":" + ServerService.PORT);
        if (ip != null) {
            String ipUrl = "http://" + ip.getHostAddress() + ":" + ServerService.PORT + "\nhttps://" + ip.getHostAddress() + ":" + ServerService.HTTPS_PORT;
            urlIp.setText(ipUrl);
            urlIp.setTag("http://" + ip.getHostAddress() + ":" + ServerService.PORT);
        } else {
            urlIp.setText(tr("Not connected to Wi-Fi / Hotspot"));
            urlIp.setTag(null);
        }
        urlHost.setAlpha(on ? 1f : 0.4f);
        urlIp.setAlpha(on ? 1f : 0.4f);

        boolean davOn = Settings.webdavEnabled(this);
        if (davSwitch != null) davSwitch.setChecked(davOn);
        if (davUrl != null) {
            String dUrl = (ip != null ? "http://" + ip.getHostAddress() + ":" + ServerService.PORT : "http://" + MdnsResponder.HOST + ":" + ServerService.PORT) + "/dav/";
            davUrl.setText(dUrl);
            davUrl.setTag(dUrl);
            davUrl.setAlpha(davOn && on ? 1f : 0.4f);
        }
        if (davHint != null) {
            String mode = Settings.authMode(this);
            String phoneIp = ip != null ? ip.getHostAddress() : MdnsResponder.HOST;
            if (Settings.MODE_PASSWORD.equals(mode)) {
                String u = Settings.username(this);
                davHint.setText("pt-BR".equals(Settings.uiLanguage(this))
                    ? "WebDAV: Usuário: " + u + " | Senha: (senha configurada)\nSem computador: map-drive.ps1 -PhoneIP " + phoneIp + " -Key <API key>"
                    : "WebDAV: User: " + u + " | Password: (configured password)\nNo PC: map-drive.ps1 -PhoneIP " + phoneIp + " -Key <API key>");
            } else if (Settings.MODE_PIN.equals(mode)) {
                davHint.setText("pt-BR".equals(Settings.uiLanguage(this))
                    ? "WebDAV: Usuário: nexshare | Senha: PIN (" + Settings.pin(this) + ")\nSem computador: map-drive.ps1 -PhoneIP " + phoneIp + " -Pin " + Settings.pin(this)
                    : "WebDAV: User: nexshare | Password: PIN (" + Settings.pin(this) + ")\nNo PC: map-drive.ps1 -PhoneIP " + phoneIp + " -Pin " + Settings.pin(this));
            } else {
                davHint.setText("pt-BR".equals(Settings.uiLanguage(this))
                    ? "WebDAV: Sem login (acesso anônimo na rede local)\nSem computador: map-drive.ps1 -PhoneIP " + phoneIp
                    : "WebDAV: No login required (anonymous LAN access)\nNo PC: map-drive.ps1 -PhoneIP " + phoneIp);
            }
            davHint.setAlpha(davOn && on ? 1f : 0.4f);
        }

        if (tunSwitch != null && tunStatus != null) {
            TunnelManager tm = TunnelManager.get(this);
            TunnelManager.State ts = tm.state();
            tunSwitch.setChecked(ts != TunnelManager.State.OFF);
            if (ts == TunnelManager.State.CONNECTED) {
                tunStatus.setText(tr("✓ Connected to the internet (Cloudflare)"));
                tunStatus.setTextColor(0xFF16A34A);
                String u = tm.url();
                if (u != null && !u.isEmpty()) {
                    tunUrl.setText(u);
                    tunUrl.setTag(u);
                    tunUrl.setVisibility(View.VISIBLE);
                    tunCopy.setVisibility(View.VISIBLE);
                    tunShare.setVisibility(View.VISIBLE);
                    boolean davPublic = Settings.webdavEnabled(this);
                    tunDav.setText(davPublic ? tr("WebDAV: ") + u + "/dav/  (" + tr("tap to copy") + ")" : "");
                    tunDav.setTag(davPublic ? u + "/dav/" : null);
                    tunDav.setVisibility(davPublic ? View.VISIBLE : View.GONE);
                }
            } else if (ts == TunnelManager.State.STARTING) {
                tunStatus.setText(tr("Connecting Cloudflare tunnel..."));
                tunStatus.setTextColor(0xFFD97706);
                tunUrl.setVisibility(View.GONE);
                tunCopy.setVisibility(View.GONE);
                tunShare.setVisibility(View.GONE);
                if (tunDav != null) tunDav.setVisibility(View.GONE);
            } else if (ts == TunnelManager.State.ERROR) {
                String why = tm.explain();
                if (why == null || why.isEmpty()) why = tm.error();
                tunStatus.setText("⚠ " + why);
                tunStatus.setTextColor(0xFFE5484D);
                tunUrl.setVisibility(View.GONE);
                tunCopy.setVisibility(View.GONE);
                tunShare.setVisibility(View.GONE);
                if (tunDav != null) tunDav.setVisibility(View.GONE);
            } else {
                tunStatus.setText(tr("Off — local Wi-Fi only."));
                tunStatus.setTextColor(0xFF6B7785);
                tunUrl.setVisibility(View.GONE);
                tunCopy.setVisibility(View.GONE);
                tunShare.setVisibility(View.GONE);
                if (tunDav != null) tunDav.setVisibility(View.GONE);
            }
        }

        boolean access = hasFileAccess();
        permNote.setText(access ? tr("✓ All files access granted") : tr("Storage permission not granted. Web UI will not be able to browse folders."));
        permBtn.setVisibility(access ? View.GONE : View.VISIBLE);

        if (bgStatus != null) {
            boolean opt = isBatteryOptimized();
            if (opt) {
                bgStatus.setText(tr("⚠️ Battery optimization active: Android may stop server when screen is off."));
                bgStatus.setTextColor(0xFFD97706);
                bgBtn.setVisibility(View.VISIBLE);
            } else {
                bgStatus.setText(tr("✓ Unrestricted background execution active — Server stays alive with screen turned off."));
                bgStatus.setTextColor(0xFF16A34A);
                bgBtn.setVisibility(View.GONE);
            }
        }
    }

    private boolean isBatteryOptimized() {
        if (Build.VERSION.SDK_INT >= 23) {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        return false;
    }

    private void requestBatteryExemption() {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                Intent intent = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                try {
                    Intent intent = new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    startActivity(intent);
                } catch (Exception ignored) { }
            }
        }
    }

    /** Returns the selected UI translation. PT-BR is the default language. */
    private String tr(String value) {
        if (!"pt-BR".equals(Settings.uiLanguage(this)) || value == null) return value;
        switch (value) {
                case "Open built-in browser": return "Abrir navegador integrado";
                case "Grant file access before opening the panel": return "Conceda acesso aos arquivos antes de abrir o painel";
                case "Starting NexShare server...": return "Iniciando o servidor NexShare...";
                case "The local server could not be started": return "Não foi possível iniciar o servidor local";
                case "Share phone files via web browser on the same Wi-Fi": return "Compartilhe arquivos do celular pelo navegador na mesma rede Wi-Fi";
                case "Open from a computer or other phone on the same Wi-Fi": return "Acesse de um computador ou outro celular na mesma rede Wi-Fi";
                case "If nexshare.local does not open, use the IP address link instead": return "Se nexshare.local não abrir, use o endereço IP abaixo.";
                case "Login Mode": return "Modo de acesso";
                case "Random 6-digit PIN": return "PIN aleatório de 6 dígitos";
                case "Username + Password": return "Usuário e senha";
                case "No login required": return "Não exigir login";
                case "Keep screen on while sharing": return "Manter a tela ligada durante o compartilhamento";
                case "Root edition: Screen stays on across other apps (svc power stayon)": return "Edição Root: mantém a tela ligada mesmo em outros aplicativos";
                case "Screen stays on only while this app is open": return "A tela fica ligada somente enquanto este aplicativo estiver aberto";
                case "Background & Screen Off": return "Segundo plano e tela desligada";
                case "Allow Unrestricted Background": return "Permitir execução sem restrições em segundo plano";
                case "Keep server running in background (screen off / app closed)": return "Manter o servidor em segundo plano (tela apagada / aplicativo fechado)";
                case "Start server automatically on device boot": return "Iniciar o servidor automaticamente ao ligar o celular";
                case "WebDAV (Windows Network Drive)": return "WebDAV (unidade de rede do Windows)";
                case "Enable WebDAV Server": return "Ativar servidor WebDAV";
                case "Remote Access / Internet (Cloudflare)": return "Acesso remoto / Internet (Cloudflare)";
                case "Enable 1-Click Internet Tunnel": return "Ativar túnel de Internet com um toque";
                case "Copy Public Link": return "Copiar link público";
                case "Share": return "Compartilhar";
                case "Link copied: ": return "Link copiado: ";
                case "Share Public Link": return "Compartilhar link público";
                case "WebDAV URL copied": return "Endereço WebDAV copiado";
                case "Tunnel diagnostics": return "Diagnóstico do túnel";
                case "Works from anywhere (schools, restricted networks, 4G/5G) without opening router ports. With WebDAV on, you also get a public HTTPS network-drive URL.": return "Funciona de qualquer lugar (escolas, redes restritas, 4G/5G), sem abrir portas no roteador. Com o WebDAV ativado, você também recebe um endereço HTTPS público para a unidade de rede.";
                case "Grant All Files Access": return "Permitir acesso a todos os arquivos";
                case "NexShare Root Edition": return "NexShare — Edição Root";
                case "Request root permission": return "Solicitar permissão Root";
                case "✓ Root access granted — Terminal, screen mirror and package installer enabled": return "✓ Acesso Root concedido — Terminal, espelhamento de tela e instalador de pacotes ativados";
                case "Root not granted (tap Allow in KernelSU/Magisk/APatch/SuperSU)": return "Acesso Root não concedido (autorize no KernelSU, Magisk ou APatch)";
                case "Root not granted (tap button below to request)": return "Acesso Root não concedido (toque no botão abaixo para solicitar)";
                case "App Version & Updates": return "Versão do aplicativo e atualizações";
                case "Installed: v": return "Instalado: v";
                case "(Root Edition)": return "(Edição Root)";
                case "(Standard)": return "(Padrão)";
                case "Auto-update in background (idle only)": return "Atualizar automaticamente em segundo plano (quando estiver ocioso)";
                case "Silently updates when no files are being transferred": return "Atualiza automaticamente quando não houver transferências de arquivos";
                case "Check for updates": return "Verificar atualizações";
                case "Download & Install Update": return "Baixar e instalar atualização";
                case "Checking for updates...": return "Verificando atualizações...";
                case "Connecting to GitHub...": return "Conectando ao GitHub...";
                case "🎉 New version available: v": return "🎉 Nova versão disponível: v";
                case "✓ App is up to date (v": return "✓ O aplicativo está atualizado (v";
                case "Reinstall v": return "Reinstalar v";
                case "Error: ": return "Erro: ";
                case "Generate new PIN": return "Gerar novo PIN";
                case "Enter this PIN when opening the web UI from other devices": return "Digite este PIN ao acessar a interface web por outros dispositivos";
                case "Username": return "Usuário";
                case "New password (leave blank = unchanged)": return "Nova senha (deixe em branco para manter a atual)";
                case "Set password": return "Definir senha";
                case "Save": return "Salvar";
                case "✓ Saved": return "✓ Salvo";
                case "⚠ Password not set": return "⚠ Senha não definida";
                case "Saved": return "Salvo";
                case "⚠ Password not set — set one to enable login": return "⚠ Senha não definida — defina uma para ativar o acesso";
                case "⚠ No login required: Anyone on the same network can access your files": return "⚠ Sem exigência de login: qualquer pessoa na mesma rede pode acessar seus arquivos";
                case "Close": return "Fechar";
                case "🌱 Eco": return "🌱 Econômico";
                case "⚡ Active": return "⚡ Ativo";
                case "● Failed to start: ": return "● Falha ao iniciar: ";
                case "○ Stopped": return "○ Parado";
                case "Stop Sharing": return "Parar compartilhamento";
                case "Start Sharing": return "Iniciar compartilhamento";
                case "Not connected to Wi-Fi / Hotspot": return "Sem conexão Wi-Fi / Roteador portátil";
                case "✓ Connected to the internet (Cloudflare)": return "✓ Conectado à Internet (Cloudflare)";
                case "Connecting Cloudflare tunnel...": return "Conectando ao túnel Cloudflare...";
                case "Off — local Wi-Fi only.": return "Desativado — somente na rede Wi-Fi local.";
                case "✓ All files access granted": return "✓ Acesso a todos os arquivos concedido";
                case "Storage permission not granted. Web UI will not be able to browse folders.": return "Permissão de armazenamento não concedida. A interface web não poderá navegar pelas pastas.";
                case "⚠️ Battery optimization active: Android may stop server when screen is off.": return "⚠️ Otimização de bateria ativa: o Android pode parar o servidor com a tela apagada.";
                case "✓ Unrestricted background execution active — Server stays alive with screen turned off.": return "✓ Execução em segundo plano sem restrições — o servidor continua ativo com a tela apagada.";
                case "Link copied to clipboard": return "Link copiado para a área de transferência";
                case "Downloading APK...": return "Baixando APK...";
                case "Downloading update...": return "Baixando atualização...";
                case "Waiting for active file transfers to complete before updating...": return "Aguardando o fim das transferências antes de atualizar...";
                case "Download failed: HTTP ": return "Falha no download: HTTP ";
                case "Installing via Root...": return "Instalando via Root...";
                case "✓ Updated successfully!": return "✓ Atualização instalada com sucesso!";
                case "Updated successfully!": return "Atualizado com sucesso!";
                case "Root install failed: ": return "Falha na instalação Root: ";
                case "Opening package installer...": return "Abrindo instalador de pacotes...";
                case "Update error: ": return "Erro na atualização: ";
                case "tap to copy": return "toque para copiar";
                case "WebDAV: ": return "WebDAV: ";
            default: return value;
        }
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(Color.WHITE);
        c.setBackground(bg);
        c.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        parent.addView(c, lp);
        return c;
    }

    private TextView link(LinearLayout parent) {
        final TextView t = text("", 18, BLUE, true);
        t.setPadding(0, dp(10), 0, 0);
        t.setOnClickListener(v -> {
            Object url = v.getTag();
            if (url == null) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("NexShare", url.toString()));
            Toast.makeText(this, tr("Link copied to clipboard"), Toast.LENGTH_SHORT).show();
        });
        parent.addView(t);
        return t;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(tr(s));
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.START);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void downloadAndInstall(String downloadUrl, Button btn, TextView statusView) {
        btn.setEnabled(false);
        btn.setText(tr("Downloading APK..."));
        statusView.setText(tr("Downloading update..."));

        new Thread(() -> {
            while (TransferTracker.isBusy(this)) {
                runOnUiThread(() -> statusView.setText(tr("Waiting for active file transfers to complete before updating...")));
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) { }
            }

            java.io.File apkDir = new java.io.File(getCacheDir(), "apk");
            apkDir.mkdirs();
            java.io.File apk = new java.io.File(apkDir, "update.apk");

            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(downloadUrl).openConnection();
                conn.setRequestProperty("User-Agent", "NexShare/" + Flavor.VERSION);
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(45000);
                int code = conn.getResponseCode();
                if (code >= 400) {
                    runOnUiThread(() -> {
                        btn.setEnabled(true);
                        btn.setText(tr("Download & Install Update"));
                        statusView.setText(tr("Download failed: HTTP ") + code);
                    });
                    return;
                }
                try (java.io.InputStream in = conn.getInputStream(); java.io.OutputStream out = new java.io.FileOutputStream(apk)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }

                if (Flavor.ROOT && RootShell.available()) {
                    runOnUiThread(() -> statusView.setText(tr("Installing via Root...")));
                    String out = RootShell.main().exec("pm install -r -g " + RootShell.q(apk.getAbsolutePath()), 180000);
                    apk.delete();
                    runOnUiThread(() -> {
                        btn.setEnabled(true);
                        btn.setText(tr("Download & Install Update"));
                        if (out.toLowerCase(java.util.Locale.ROOT).contains("success")) {
                            statusView.setText(tr("✓ Updated successfully!"));
                            Toast.makeText(this, tr("Updated successfully!"), Toast.LENGTH_LONG).show();
                            try {
                                RootShell.main().exec("am start-foreground-service -n com.nexshare/.ServerService", 5000);
                            } catch (Exception ignored) { }
                        } else {
                            statusView.setText(tr("Root install failed: ") + out.trim());
                        }
                    });
                } else {
                    runOnUiThread(() -> {
                        btn.setEnabled(true);
                        btn.setText(tr("Download & Install Update"));
                        statusView.setText(tr("Opening package installer..."));
                    });
                    if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                        try {
                            Intent allowIntent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                            allowIntent.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(allowIntent);
                        } catch (Exception ignored) { }
                    }
                    Uri uri = NexFileProvider.uriFor(this, apk);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                }
            } catch (Exception e) {
                apk.delete();
                runOnUiThread(() -> {
                    btn.setEnabled(true);
                    btn.setText(tr("Download & Install Update"));
                    statusView.setText(tr("Update error: ") + e.getMessage());
                });
            }
        }).start();
    }
}
