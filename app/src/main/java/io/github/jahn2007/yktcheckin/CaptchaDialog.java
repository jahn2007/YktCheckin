package io.github.jahn2007.yktcheckin;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.UUID;
import java.util.function.Consumer;

final class CaptchaDialog {
    private static final String ORIGIN = "https://turing.captcha.qcloud.com";

    static AlertDialog show(Activity activity, String appId, Consumer<RainApi.Proof> verified) {
        WebView web = new WebView(activity);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setMinimumHeight((int) (400 * activity.getResources().getDisplayMetrics().density));
        String nonce = UUID.randomUUID().toString();
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("腾讯人机验证")
                .setView(web).setNegativeButton("暂不验证", null).create();
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                Uri uri = request.getUrl();
                if ("yktcheckin-proof".equals(uri.getScheme()) && "result".equals(uri.getHost())
                        && nonce.equals(uri.getQueryParameter("nonce"))) {
                    String ticket = uri.getQueryParameter("ticket");
                    String rand = uri.getQueryParameter("rand");
                    if (ticket != null && !ticket.isEmpty() && !ticket.startsWith("trerror_")
                            && rand != null && !rand.isEmpty()) {
                        dialog.dismiss();
                        verified.accept(new RainApi.Proof(ticket, rand));
                    }
                }
                return true;
            }
        });
        dialog.setOnDismissListener(ignored -> {
            web.stopLoading();
            web.destroy();
        });
        dialog.show();
        web.loadDataWithBaseURL(ORIGIN, String.format(java.util.Locale.ROOT, """
                <!doctype html><html lang="zh-CN"><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <style>body{font:16px system-ui,sans-serif;color:#172921;margin:20px}
                button{padding:12px 20px;border:0;border-radius:9px;background:#12684d;color:white}</style>
                <p id="status">正在载入验证…</p><div id="captcha"></div>
                <button id="retry" hidden>重新加载验证</button>
                <script>
                const status = document.getElementById('status');
                const retry = document.getElementById('retry');
                const appId = '%s';
                const nonce = '%s';
                function error(text) { status.textContent = text; retry.hidden = false; }
                function openCaptcha() {
                    retry.hidden = true;
                    status.textContent = '请在下方完成人机验证';
                    try {
                        new TencentCaptcha(document.getElementById('captcha'), appId, res => {
                            if (res.ret === 0 && res.ticket && res.randstr && !res.ticket.startsWith('trerror_')) {
                                location.href = 'yktcheckin-proof://result?nonce=' + nonce +
                                    '&ticket=' + encodeURIComponent(res.ticket) + '&rand=' + encodeURIComponent(res.randstr);
                            } else {
                                error('验证未完成，可重新加载');
                            }
                        }, {type:'embed'}).show();
                    } catch (e) { error('验证组件无法打开'); }
                }
                function loadCaptcha() {
                    retry.hidden = true;
                    status.textContent = '正在载入验证…';
                    if (typeof TencentCaptcha === 'function') { openCaptcha(); return; }
                    const script = document.createElement('script');
                    script.src = 'https://turing.captcha.qcloud.com/TCaptcha.js';
                    script.onload = openCaptcha;
                    script.onerror = () => error('验证组件加载失败');
                    document.head.appendChild(script);
                }
                retry.onclick = loadCaptcha;
                loadCaptcha();
                </script></html>
                """, appId, nonce), "text/html", "UTF-8", null);
        return dialog;
    }

    private CaptchaDialog() {}
}
