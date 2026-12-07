package io.github.jahn2007.yktcheckin;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class WebLoginDialog {
    private static final String LOGIN_PATH = "/v2/web";

    static Dialog show(Activity activity, Account.Server server, Consumer<RainApi.WebSession> finished) {
        String origin = "https://" + server.host;
        String loginUrl = origin + LOGIN_PATH;
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        Handler handler = new Handler(Looper.getMainLooper());
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar);
        WebView web = new WebView(activity);
        cookies.setAcceptThirdPartyCookies(web, true);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setSupportZoom(true);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        web.getSettings().setUseWideViewPort(true);
        web.getSettings().setLoadWithOverviewMode(true);

        RainApi.WebSession[] accepted = new RainApi.WebSession[1];
        Runnable acceptIfReady = () -> {
            if (!dialog.isShowing()) return;
            String header = cookies.getCookie(loginUrl);
            String session = cookieValue(header, "sessionid");
            if (session.isEmpty()) return;
            accepted[0] = new RainApi.WebSession(session, cookieValue(header, "csrftoken"));
            dialog.dismiss();
        };
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() && !sameOrigin(request.getUrl(), server);
            }

            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                Uri uri = Uri.parse(url);
                if (sameOrigin(uri, server) && (LOGIN_PATH + "/index").equals(uri.getPath())) {
                    // The official page can update the route before its session cookie is committed.
                    handler.postDelayed(acceptIfReady, 350);
                }
            }
        });

        TextView status = new TextView(activity);
        status.setTextColor(Color.rgb(20, 41, 35));
        status.setTextSize(15);
        status.setPadding(18, 10, 18, 8);
        status.setText("雨课堂官方登录 · " + server.host + "\n请用微信扫码，或切换到账号密码登录并完成验证。");
        Button accept = new Button(activity);
        accept.setText("已完成登录");
        accept.setOnClickListener(view -> {
            acceptIfReady.run();
            if (dialog.isShowing()) status.setText("还未收到登录会话。请先在下方完成扫码或验证码验证。");
        });
        Button close = new Button(activity);
        close.setText("返回");
        close.setOnClickListener(view -> dialog.dismiss());
        LinearLayout bar = new LinearLayout(activity);
        bar.addView(accept, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(close, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(status);
        layout.addView(bar);
        layout.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(layout);
        dialog.setOnDismissListener(ignored -> {
            handler.removeCallbacksAndMessages(null);
            web.stopLoading();
            layout.removeView(web);
            web.destroy();
            // WebView is only the interactive login surface. Background requests use the assigned account.
            cookies.removeAllCookies(null);
            finished.accept(accepted[0]);
        });
        dialog.show();
        cookies.removeAllCookies(ignored -> {
            if (dialog.isShowing()) {
                android.webkit.WebStorage.getInstance().deleteOrigin(origin);
                web.loadUrl(loginUrl);
            }
        });
        return dialog;
    }

    private static boolean sameOrigin(Uri uri, Account.Server server) {
        return "https".equals(uri.getScheme()) && server.host.equals(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    static String cookieValue(String header, String name) {
        if (header == null) return "";
        String prefix = name + "=";
        for (String pair : header.split(";")) {
            String cookie = pair.trim();
            if (cookie.startsWith(prefix)) return cookie.substring(prefix.length());
        }
        return "";
    }

    private WebLoginDialog() {}
}
