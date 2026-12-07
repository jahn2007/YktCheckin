package io.github.jahn2007.yktcheckin;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import okhttp3.Cookie;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

final class RainApi {
    private static final MediaType JSON = MediaType.get("application/json");
    private static final int NO_CODE = Integer.MIN_VALUE;
    private static final int CAPTCHA_ERROR = 50046;
    private static final int USER_INFO_SESSION_ERROR = 50000;
    private static final String DYNAMIC_QR_PATH = "/api/v3/lesson/check-in/dynamic-qr-code";

    interface Trace {
        void response(String stage, String accountId, int http, Integer code, long milliseconds);
    }

    enum Failure { EXPIRED, IDENTITY, CHALLENGE, CHECKIN_AUTH, REJECTED, RESPONSE }
    enum Admission { ADMITTED, ALREADY_ADMITTED, SUBMITTED, ALREADY_SIGNED }

    record Profile(String uid, String name) {}
    record Login(String session, String csrf, Profile profile) {}
    record WebSession(String session, String csrf) {}
    record Proof(String ticket, String rand) {}
    record Challenge(String appId) {}

    static final class Problem extends Exception {
        final Failure kind;
        final Challenge challenge;

        Problem(Failure kind, String message) {
            this(kind, message, null);
        }

        Problem(Failure kind, String message, Challenge challenge) {
            super(message);
            this.kind = kind;
            this.challenge = challenge;
        }
    }

    private record Reply(Response response, JSONObject json) {
        JSONObject data() { return json.optJSONObject("data"); }
        int code() { return json.optInt("code", NO_CODE); }

        String message() {
            return json.optString("msg", json.optString("message", ""));
        }

        String statusWithReason() {
            // Only known messages enter shareable logs. Arbitrary response text can contain user data.
            String reason = switch (message()) {
                case "验证码错误", "密码错误", "账号或密码错误", "账号不存在", "二维码过期", "二维码已过期",
                     "LESSON_END", "UNAUTHENTICATED", "PERMISSION_DENIED", "QR_CODE_NOT_FOUND",
                     "DYNAMIC QR CHECK IN REFUSED" -> " / " + message();
                default -> "";
            };
            return status() + (reason.isEmpty() && code() == USER_INFO_SESSION_ERROR && message().trim().isEmpty()
                    ? " / 无错误说明" : reason);
        }

        boolean ok() { return response.isSuccessful() && code() == 0; }

        boolean expired() {
            String text = message();
            return response.code() == 401 || code() == 401 || "UNAUTHENTICATED".equals(text) || text.contains("未登录")
                    || text.contains("请登录") || text.contains("重新登录") || text.contains("会话失效");
        }

        String status() {
            return "HTTP " + response.code() + (code() == NO_CODE ? "" : " / 业务码 " + code());
        }
    }

    private final Trace trace;
    private final OkHttpClient client;
    private final Function<Account.Server, HttpUrl> origin;
    private final Map<String, String> deviceHeaders;

    RainApi(Trace trace, Map<String, String> deviceHeaders) {
        this(trace, new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(12, TimeUnit.SECONDS).build(),
                server -> new HttpUrl.Builder().scheme("https").host(server.host).build(), deviceHeaders);
    }

    RainApi(Trace trace, OkHttpClient client, Function<Account.Server, HttpUrl> origin) {
        this(trace, client, origin, Collections.emptyMap());
    }

    RainApi(Trace trace, OkHttpClient client, Function<Account.Server, HttpUrl> origin,
            Map<String, String> deviceHeaders) {
        this.trace = trace;
        this.client = client;
        this.origin = origin;
        this.deviceHeaders = new java.util.LinkedHashMap<>(deviceHeaders);
    }

    void cancel() {
        client.dispatcher().cancelAll();
    }

    Profile probe(Account account) throws IOException, Problem {
        if (account.session().isEmpty()) throw new Problem(Failure.EXPIRED, "尚无会话");
        Reply reply = request(account, account.session(), "会话检查", "v/course_meta/user_info", null);
        if (reply.expired() || (reply.response().isSuccessful() && reply.code() == USER_INFO_SESSION_ERROR)) {
            throw new Problem(Failure.EXPIRED, "会话失效（" + reply.status() + "）");
        }
        JSONObject data = reply.data();
        JSONObject profile = data == null ? null : data.optJSONObject("user_profile");
        String uid = profile == null ? "" : string(profile, "user_id");
        if (!reply.response().isSuccessful() || uid.isEmpty()) {
            throw new Problem(Failure.RESPONSE, "会话无法确认（" + reply.status() + "）");
        }
        if (!account.uid().isEmpty() && !account.uid().equals(uid)) {
            throw new Problem(Failure.IDENTITY, "返回的账号身份不匹配");
        }
        return new Profile(uid, string(profile, "name"));
    }

    Login login(Account account, Proof proof) throws IOException, Problem {
        JSONObject body = json("type", 1, "phoneNumber", account.login(), "password", account.password(),
                "email", "", "code", "", "pushDeviceId", "", "ticket", proof == null ? "" : proof.ticket(),
                "rand", proof == null ? "" : proof.rand());
        Reply reply = request(account, "", "账号登录", "api/v3/user/login/app", body);
        if (reply.response().isSuccessful()) {
            for (Cookie cookie : Cookie.parseAll(reply.response().request().url(), reply.response().headers())) {
                if (!cookie.name().equals("sessionid") || cookie.value().isEmpty()
                        || cookie.expiresAt() <= System.currentTimeMillis()) continue;
                String session = cookie.value();
                return acceptSession(account, session, "");
            }
        }

        Challenge challenge = challenge(reply);
        if (challenge != null) {
            throw new Problem(Failure.CHALLENGE, "登录需要人工验证（" + reply.statusWithReason() + "）", challenge);
        }
        throw new Problem(Failure.REJECTED, "未取得登录会话（" + reply.statusWithReason() + "）");
    }

    Login acceptSession(Account account, String session, String csrf) throws IOException, Problem {
        return new Login(session, csrf, probe(account.withSession(session, csrf, false)));
    }

    void logout(Account account) throws IOException, Problem {
        if (account.session().isEmpty()) return;
        Reply reply = request(account, account.session(), "退出登录", "api/v3/user/logout", json());
        if (!reply.expired() && !reply.ok() && reply.response().code() != 204
                && !(reply.response().isSuccessful() && reply.json().optBoolean("success"))) {
            throw new Problem(Failure.REJECTED, "服务端退出未确认（" + reply.statusWithReason() + "）");
        }
    }

    String scan(Account account, String qr) throws IOException, Problem {
        Reply reply = request(account, account.session(), "二维码解析", "api/v3/app/scan", json("url", qr));
        if (reply.expired()) throw new Problem(Failure.EXPIRED, "解析时会话失效");
        if (!reply.ok()) throw new Problem(Failure.REJECTED, "二维码解析失败（" + reply.statusWithReason() + "）");
        JSONObject data = reply.data();
        String value = string(data, "value");
        String type = string(data, "type");
        if (value.isEmpty() || !("checkin".equalsIgnoreCase(type)
                || (type.isEmpty() && value.matches("[0-9]+")))) {
            throw new Problem(Failure.RESPONSE, "二维码没有返回签到课堂");
        }
        return value;
    }

    Admission checkIn(Account account, String lessonId, String qr) throws IOException, Problem {
        HttpUrl qrUrl = HttpUrl.parse(qr);
        HttpUrl base = origin.apply(account.server());
        Reply reply;
        if (qrUrl != null && DYNAMIC_QR_PATH.equals(qrUrl.encodedPath())) {
            if (!qrUrl.isHttps() || !account.server().host.equals(qrUrl.host()) || qrUrl.port() != 443
                    || !qrUrl.username().isEmpty() || !qrUrl.password().isEmpty()) {
                throw new Problem(Failure.REJECTED, "动态签到码与账号服务器不匹配");
            }
            if (!qrUrl.queryParameterNames().containsAll(java.util.Arrays.asList("c", "t", "s"))) {
                throw new Problem(Failure.REJECTED, "动态签到码参数缺失");
            }
            HttpUrl url = base.newBuilder().encodedPath(DYNAMIC_QR_PATH).encodedQuery(qrUrl.encodedQuery()).build();
            reply = request(account, account.session(), "动态码签到提交", url, null);
        } else {
            reply = request(account, account.session(), "课堂签到提交", "api/v3/lesson/checkin",
                    json("source", 21, "lessonId", lessonId, "joinIfNotIn", true));
        }
        if (reply.expired()) {
            throw new Problem(Failure.CHECKIN_AUTH, "签到接口拒绝当前会话（" + reply.statusWithReason() + "）");
        }
        if (reply.ok()) {
            // The reference response carries a classroom token when the server grants admission.
            String token = string(reply.data(), "lessonToken");
            return token.isEmpty() ? Admission.SUBMITTED : Admission.ADMITTED;
        }
        if (reply.response().isSuccessful()) {
            if (reply.message().contains("已参加") || reply.message().contains("已加入课堂")) {
                return Admission.ALREADY_ADMITTED;
            }
            if (reply.message().contains("已签到")) return Admission.ALREADY_SIGNED;
        }
        throw new Problem(Failure.REJECTED, "签到未确认（" + reply.statusWithReason() + "）");
    }

    private Reply request(Account account, String session, String stage, String path, JSONObject body)
            throws IOException, Problem {
        HttpUrl url = origin.apply(account.server()).newBuilder().addPathSegments(path).build();
        return request(account, session, stage, url, body);
    }

    private Reply request(Account account, String session, String stage, HttpUrl url, JSONObject body)
            throws IOException, Problem {
        Request.Builder request = new Request.Builder().url(url)
                .header("User-Agent", "Android").header("Accept", "application/json")
                .header("xtua", "client=app&tag=1.3.6&platform=Android")
                .header("xtbz", "ykt").header("x-client", "app");
        deviceHeaders.forEach((name, value) -> {
            String ascii = value.replaceAll("[^ -~]", "").trim();
            if (!ascii.isEmpty()) request.header(name, ascii);
        });
        if (!session.isEmpty()) {
            String cookies = "sessionid=" + session;
            if (!account.csrf().isEmpty()) {
                String webOrigin = "https://" + account.server().host;
                cookies += "; csrftoken=" + account.csrf();
                request.header("X-CSRFToken", account.csrf()).header("Referer", webOrigin + "/v2/web/index");
                if (body != null) request.header("Origin", webOrigin);
            }
            request.header("Cookie", cookies).header("sessionid", session);
            if (!account.uid().isEmpty()) request.header("x-uid", account.uid());
        }
        if (body != null) request.post(RequestBody.create(body.toString().getBytes(StandardCharsets.UTF_8), JSON));
        long startedAt = System.nanoTime();
        try (Response response = client.newCall(request.build()).execute()) {
            String responseText = response.body() == null ? "" : response.body().string();
            JSONObject parsed;
            try {
                parsed = new JSONObject(responseText);
            } catch (JSONException ignored) {
                parsed = new JSONObject();
            }
            int code = parsed.optInt("code", NO_CODE);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            trace.response(stage + " / " + account.server().host, account.id(), response.code(),
                    code == NO_CODE ? null : code, elapsed);
            return new Reply(response, parsed);
        }
    }

    private static Challenge challenge(Reply reply) {
        JSONObject data = reply.data();
        JSONObject config = data == null ? null : data.optJSONObject("captcha");
        String appId = captchaAppId(config);
        if (appId.isEmpty()) appId = captchaAppId(data);
        if (appId.isEmpty()) appId = captchaAppId(reply.json());
        if (reply.code() == CAPTCHA_ERROR || !appId.isEmpty() || config != null || reply.message().contains("人机")
                || reply.message().contains("腾讯验证码") || reply.message().contains("图形验证码")
                || (data != null && data.optBoolean("needCaptcha"))) {
            return new Challenge(appId);
        }
        return null;
    }

    private static String captchaAppId(JSONObject obj) {
        for (String key : new String[]{"captchaAppId", "captcha_app_id", "CaptchaAppId", "captchaId", "appId", "appid"}) {
            String value = string(obj, key);
            if (value.matches("[0-9]{5,15}")) return value;
        }
        return "";
    }

    static String string(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return "";
        Object value = object.opt(key);
        return value instanceof String || value instanceof Number ? value.toString() : "";
    }

    private static JSONObject json(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return result;
    }
}
