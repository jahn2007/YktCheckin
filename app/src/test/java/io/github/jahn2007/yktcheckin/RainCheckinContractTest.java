package io.github.jahn2007.yktcheckin;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Replays the supplied exchanges with entirely synthetic values. */
public class RainCheckinContractTest {
    private static final String LESSON_ID = "9000000000000000001";
    private static final String MOBILE_SESSION = "fixture-app-session";
    private static final String WEB_SESSION = "fixture-web-session";
    private static final String USER_INFO = """
            {"data":{"user_profile":{"user_id":123,"name":"Fixture"}}}
            """;

    private final Account account = new Account("fixture", Account.Server.CHANGJIANG, "fixture",
            "fixture", "", "", "123", "", 0, false, "");
    private MockWebServer server;
    private RainApi api;

    @Before public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        api = new RainApi((stage, id, http, code, elapsed) -> {},
                new OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build(), region -> {
                    assertEquals(Account.Server.CHANGJIANG, region);
                    return server.url("/");
                });
    }

    @After public void tearDown() throws Exception {
        server.shutdown();
    }

    @Test public void appLoginScanAndCheckinMatchReportedSuccessfulExchange() throws Exception {
        server.enqueue(json("{\"code\":0}").addHeader("Set-Cookie", "sessionid=" + MOBILE_SESSION + "; Path=/"));
        server.enqueue(json(USER_INFO));
        enqueueScan();
        server.enqueue(json("""
                {"code":0,"msg":"OK","data":{
                  "role":5,"lessonId":"%s","lessonToken":"fixture-response-token",
                  "identityId":"fixture-classroom-identity","identityName":"Fixture","identityNumber":"TEST"
                }}
                """.formatted(LESSON_ID)).addHeader("Set-Auth", "fixture-response-token"));

        RainApi.Login login = api.login(account, new RainApi.Proof("fixture-proof", "fixture-rand"));
        Account signedIn = account.authenticated(login.session(), login.csrf(), login.profile());
        String lesson = api.scan(signedIn, "fixture-qr");
        assertEquals(RainApi.Admission.ADMITTED, api.checkIn(signedIn, lesson, "fixture-qr"));

        RecordedRequest loginRequest = request("POST", "/api/v3/user/login/app");
        assertNull(loginRequest.getHeader("Cookie"));
        JSONObject loginBody = new JSONObject(loginRequest.getBody().readUtf8());
        assertEquals(1, loginBody.getInt("type"));
        assertEquals("fixture-proof", loginBody.getString("ticket"));
        assertEquals("fixture-rand", loginBody.getString("rand"));
        assertSession(request("GET", "/v/course_meta/user_info"), MOBILE_SESSION);
        assertScanAndCheckin(MOBILE_SESSION);
        assertEquals(4, server.getRequestCount());
    }

    @Test public void webSessionCanParseQrAndStillBeRejectedByCheckin() throws Exception {
        server.enqueue(json(USER_INFO));
        enqueueScan();
        server.enqueue(json("{\"code\":50000,\"msg\":\"UNAUTHENTICATED\",\"data\":\"\"}"));
        server.enqueue(json(USER_INFO));

        RainApi.Login login = api.acceptSession(account, WEB_SESSION, "fixture-csrf");
        Account signedIn = account.authenticated(login.session(), login.csrf(), login.profile());
        String lesson = api.scan(signedIn, "fixture-qr");
        RainApi.Problem refusal = assertThrows(RainApi.Problem.class,
                () -> api.checkIn(signedIn, lesson, "fixture-qr"));
        assertEquals(RainApi.Failure.CHECKIN_AUTH, refusal.kind);
        assertTrue(refusal.getMessage().contains("UNAUTHENTICATED"));
        assertEquals("123", api.probe(signedIn).uid());

        assertSession(request("GET", "/v/course_meta/user_info"), WEB_SESSION);
        RecordedRequest submit = assertScanAndCheckin(WEB_SESSION);
        assertEquals("fixture-csrf", submit.getHeader("X-CSRFToken"));
        assertEquals("https://changjiang.yuketang.cn", submit.getHeader("Origin"));
        assertSession(request("GET", "/v/course_meta/user_info"), WEB_SESSION);
        assertEquals(4, server.getRequestCount());
    }

    private RecordedRequest assertScanAndCheckin(String session) throws Exception {
        RecordedRequest scan = request("POST", "/api/v3/app/scan");
        assertSession(scan, session);
        assertEquals("fixture-qr", new JSONObject(scan.getBody().readUtf8()).getString("url"));

        RecordedRequest submit = request("POST", "/api/v3/lesson/checkin");
        assertSession(submit, session);
        assertEquals("Android", submit.getHeader("User-Agent"));
        assertEquals("client=app&tag=1.3.6&platform=Android", submit.getHeader("xtua"));
        assertEquals("ykt", submit.getHeader("xtbz"));
        assertEquals("app", submit.getHeader("x-client"));
        assertEquals("application/json", submit.getHeader("Accept"));
        assertEquals("application/json", submit.getHeader("Content-Type"));
        assertNull(submit.getHeader("Set-Auth"));
        assertNull(submit.getHeader("Authorization"));
        JSONObject body = new JSONObject(submit.getBody().readUtf8());
        assertEquals(3, body.length());
        assertEquals(21, body.get("source"));
        assertEquals(LESSON_ID, body.get("lessonId"));
        assertEquals(Boolean.TRUE, body.get("joinIfNotIn"));
        return submit;
    }

    private void assertSession(RecordedRequest request, String session) {
        String cookie = session.equals(WEB_SESSION)
                ? "sessionid=" + session + "; csrftoken=fixture-csrf" : "sessionid=" + session;
        assertEquals(cookie, request.getHeader("Cookie"));
        assertEquals(session, request.getHeader("sessionid"));
        assertEquals("123", request.getHeader("x-uid"));
    }

    private RecordedRequest request(String method, String path) throws InterruptedException {
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(method, request.getMethod());
        assertEquals(path, request.getPath());
        return request;
    }

    private void enqueueScan() {
        server.enqueue(json("""
                {"code":0,"data":{"type":"checkin","value":"%s"}}
                """.formatted(LESSON_ID)));
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }
}
