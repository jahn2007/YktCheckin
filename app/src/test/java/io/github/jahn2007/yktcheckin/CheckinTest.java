package io.github.jahn2007.yktcheckin;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.Assert.*;

public class CheckinTest {
    private MockWebServer server;
    private RainApi api;
    private final Deque<Runnable> work = new ArrayDeque<>();

    @Before public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        api = new RainApi((stage, id, http, code, elapsed) -> {}, new OkHttpClient(), ignored -> server.url("/"));
    }

    @After public void tearDown() throws Exception {
        server.shutdown();
    }

    @Test public void eachDistinctCodeDispatchesOncePerSelectedAccount() throws Exception {
        Account a = account("alpha", "session-a", "1");
        Account b = account("bravo", "session-b", "2");
        Account c = account("charlie", "session-c", "3");
        CheckinController controller = controller(a, b, c);
        controller.start(Arrays.asList(a.id(), b.id()));

        scanSuccess("first");
        respond("{\"code\":0,\"data\":{\"lessonToken\":\"admission\"}}");
        respond("{\"code\":42,\"msg\":\"二维码过期\"}");
        controller.scanned("qr-one");
        controller.scanned("qr-one");
        drain();
        assertEquals(3, server.getRequestCount());
        RecordedRequest scanA = server.takeRequest();
        assertEquals("sessionid=session-a", scanA.getHeader("Cookie"));
        assertEquals("1", scanA.getHeader("x-uid"));
        RecordedRequest submitA = server.takeRequest();
        assertTrue(submitA.getBody().readUtf8().contains("\"joinIfNotIn\":true"));
        assertEquals("sessionid=session-b", server.takeRequest().getHeader("Cookie"));
        CheckinController.Round first = controller.batch().recent.getFirst();
        assertEquals(CheckinController.Status.OK, first.results.get(a.id()).status());
        assertEquals(CheckinController.Status.FAILED, first.results.get(b.id()).status());
        assertFalse(first.results.containsKey(c.id()));

        scanSuccess("second");
        respond("{\"code\":25,\"msg\":\"已参加\"}");
        scanSuccess("second");
        respond("{\"code\":0,\"data\":{}}");
        controller.scanned("qr-two");
        drain();
        assertEquals(7, server.getRequestCount());
        CheckinController.Round second = controller.batch().recent.getFirst();
        assertEquals(CheckinController.Status.ALREADY, second.results.get(a.id()).status());
        assertEquals(CheckinController.Status.UNCONFIRMED, second.results.get(b.id()).status());
    }

    @Test public void verifiedAccountResumesWithLatestCodeAndOnlyOwnSession() throws Exception {
        Account a = account("alpha", "", "1");
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        respond("{\"code\":8,\"msg\":\"需要腾讯验证码\",\"data\":{\"captchaAppId\":\"123456789\"}}");
        controller.scanned("old");
        drain();
        RainApi.Challenge challenge = controller.row(a.id()).challenge;
        assertEquals("123456789", challenge.appId());
        controller.scanned("middle");
        controller.scanned("latest");
        assertEquals(1, server.getRequestCount());
        server.enqueue(new MockResponse().setHeader("Set-Cookie", "other=value; Path=/")
                .addHeader("Set-Cookie", "sessionid=fresh; Path=/").setBody("{\"code\":0}"));
        respond("{\"data\":{\"user_profile\":{\"user_id\":1,\"name\":\"Test\"}}}");
        scanSuccess("lesson");
        respond("{\"code\":0,\"data\":{\"lessonToken\":\"token\"}}");
        controller.completeChallenge(a.id(), challenge, new RainApi.Proof("proof", "rand"));
        drain();
        server.takeRequest();
        assertTrue(server.takeRequest().getBody().readUtf8().contains("\"ticket\":\"proof\""));
        server.takeRequest();
        RecordedRequest scan = server.takeRequest();
        assertEquals("sessionid=fresh", scan.getHeader("Cookie"));
        assertEquals("{\"url\":\"latest\"}", scan.getBody().readUtf8());
        assertEquals(CheckinController.Status.OK, controller.batch().recent.getFirst().results.get(a.id()).status());
    }

    @Test public void identityMismatchDoesNotAcceptReplacementSession() throws Exception {
        Account a = account("alpha", "", "1");
        server.enqueue(new MockResponse().setHeader("Set-Cookie", "sessionid=other; Path=/").setBody("{\"code\":0}"));
        respond("{\"data\":{\"user_profile\":{\"user_id\":2}}}");
        RainApi.Problem problem = assertThrows(RainApi.Problem.class, () -> api.login(a, null));
        assertEquals(RainApi.Failure.IDENTITY, problem.kind);
    }

    @Test public void failedAccountRetriesWithNewestAlreadyCapturedCode() throws Exception {
        Account a = account("alpha", "session-a", "1");
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        respond("{\"code\":42,\"msg\":\"二维码过期\"}");
        scanSuccess("lesson");
        respond("{\"code\":0,\"data\":{\"lessonToken\":\"token\"}}");
        controller.scanned("expired");
        controller.scanned("middle");
        controller.scanned("latest");
        drain();
        server.takeRequest();
        assertEquals("{\"url\":\"latest\"}", server.takeRequest().getBody().readUtf8());
        assertEquals(3, server.getRequestCount());
        assertEquals(CheckinController.Status.OK, controller.batch().recent.getFirst().results.get(a.id()).status());
    }

    @Test public void actualCaptchaErrorUsesWebLoginAndResumesLatestRound() throws Exception {
        Account a = account("alpha", "", "1");
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        respond("{\"code\":50046,\"msg\":\"验证码错误\",\"data\":{}}");
        controller.scanned("first");
        drain();
        assertEquals("", controller.row(a.id()).challenge.appId());
        assertTrue(controller.row(a.id()).sessionStatus.contains("验证码错误"));

        assertTrue(controller.beginWebLogin(a.id()));
        controller.scanned("new");
        respond("{\"data\":{\"user_profile\":{\"user_id\":1}}}");
        scanSuccess("lesson");
        respond("{\"code\":0,\"data\":{\"lessonToken\":\"token\"}}");
        controller.finishWebLogin(a.id(), new RainApi.WebSession("web-session", "browser-csrf"));
        drain();

        assertEquals(4, server.getRequestCount());
        server.takeRequest();
        assertEquals("sessionid=web-session; csrftoken=browser-csrf", server.takeRequest().getHeader("Cookie"));
        assertEquals("{\"url\":\"new\"}", server.takeRequest().getBody().readUtf8());
        assertEquals("web-session", controller.row(a.id()).account.session());
        assertEquals("browser-csrf", controller.row(a.id()).account.csrf());
        assertEquals(CheckinController.Status.OK, controller.batch().recent.getFirst().results.get(a.id()).status());
    }

    @Test public void explicitLogoutKeepsCredentialsButDoesNotAutomaticallySignBackIn() throws Exception {
        Account a = account("alpha", "session-a", "1");
        CheckinController controller = controller(a);
        respond("{\"code\":0}");
        controller.logout(a.id());
        drain();
        assertEquals(1, server.getRequestCount());
        RecordedRequest logout = server.takeRequest();
        assertEquals("/api/v3/user/logout", logout.getPath());
        assertEquals("sessionid=session-a", logout.getHeader("Cookie"));
        Account stored = controller.row(a.id()).account;
        assertTrue(stored.signedOut());
        assertEquals("", stored.session());
        assertEquals(a.password(), stored.password());
        controller.start(Arrays.asList(a.id()));
        controller.scanned("code");
        drain();
        assertEquals(1, server.getRequestCount());
    }

    @Test public void userInfoStatus50000ClearsInvalidSession() {
        Account a = account("alpha", "stale", "1");
        CheckinController controller = controller(a);
        respond("{\"msg\":\"\",\"code\":50000,\"data\":{}}");
        controller.probe(Arrays.asList(a.id()));
        drain();
        assertEquals("", controller.row(a.id()).account.session());
        assertTrue(controller.row(a.id()).sessionStatus.contains("会话失效"));
    }

    @Test public void onlySuccessfulScanProducesOneCheckinForTheReturnedLesson() throws Exception {
        Account a = account("alpha", "web-session", "1");
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        respond("{\"code\":0,\"data\":{\"type\":\"login\",\"value\":\"999\"}}");
        controller.scanned("not-a-lesson");
        drain();
        assertEquals(1, server.getRequestCount());
        scanSuccess("123456");
        respond("{\"code\":31,\"msg\":\"DYNAMIC QR CHECK IN REFUSED\"}");
        controller.scanned("lesson-code");
        drain();
        assertEquals(3, server.getRequestCount());
        server.takeRequest();
        server.takeRequest();
        RecordedRequest submit = server.takeRequest();
        assertEquals("/api/v3/lesson/checkin", submit.getPath());
        assertEquals("sessionid=web-session", submit.getHeader("Cookie"));
        assertEquals("123456", new org.json.JSONObject(submit.getBody().readUtf8()).getString("lessonId"));
        assertTrue(controller.batch().recent.getFirst().results.get(a.id()).message().contains("DYNAMIC QR CHECK IN REFUSED"));
    }

    @Test public void dynamicCodePreservesSignedQueryAndUsesOneSubmission() throws Exception {
        Account a = account("alpha", "browser-session", "1").withSession("browser-session", "own-csrf", false);
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        scanSuccess("123");
        respond("{\"code\":0,\"data\":{}}");
        String path = "/api/v3/lesson/check-in/dynamic-qr-code?c=sample%2B1&t=1234&s=sample%3D";
        controller.scanned("https://www.yuketang.cn" + path);
        drain();

        assertEquals(2, server.getRequestCount());
        RecordedRequest parse = server.takeRequest();
        assertEquals("own-csrf", parse.getHeader("X-CSRFToken"));
        RecordedRequest submit = server.takeRequest();
        assertEquals("GET", submit.getMethod());
        assertEquals(path, submit.getPath());
        assertEquals("sessionid=browser-session; csrftoken=own-csrf", submit.getHeader("Cookie"));
        assertEquals(CheckinController.Status.UNCONFIRMED, controller.batch().recent.getFirst().results.get(a.id()).status());
    }

    @Test public void unauthenticatedCheckinIsDistinctFromGeneric50000() throws Exception {
        Account a = account("alpha", "session-a", "1");
        respond("{\"code\":50000,\"msg\":\"\",\"data\":\"\"}");
        RainApi.Problem generic = assertThrows(RainApi.Problem.class, () -> api.checkIn(a, "123", "ordinary"));
        assertEquals(RainApi.Failure.REJECTED, generic.kind);
        respond("{\"code\":50000,\"msg\":\"UNAUTHENTICATED\",\"data\":\"\"}");
        RainApi.Problem unauthenticated = assertThrows(RainApi.Problem.class, () -> api.checkIn(a, "123", "ordinary"));
        assertEquals(RainApi.Failure.CHECKIN_AUTH, unauthenticated.kind);
        assertTrue(unauthenticated.getMessage().contains("UNAUTHENTICATED"));
    }

    @Test public void checkinAuthenticationRejectionKeepsValidSessionAndDoesNotRelogin() {
        Account a = account("alpha", "browser-session", "1");
        CheckinController controller = controller(a);
        controller.start(Arrays.asList(a.id()));
        scanSuccess("123");
        respond("{\"code\":50000,\"msg\":\"UNAUTHENTICATED\",\"data\":\"\"}");
        respond("{\"data\":{\"user_profile\":{\"user_id\":1}}}");
        controller.scanned("qr-one");
        drain();
        assertEquals(3, server.getRequestCount());
        assertEquals("browser-session", controller.row(a.id()).account.session());
        assertTrue(controller.row(a.id()).checkinAuthRejected);
        assertTrue(controller.batch().recent.getFirst().results.get(a.id()).message().contains("账号会话检查通过"));

        scanSuccess("123");
        respond("{\"code\":50000,\"msg\":\"UNAUTHENTICATED\"}");
        controller.scanned("qr-two");
        drain();
        assertEquals(5, server.getRequestCount());
        assertEquals("browser-session", controller.row(a.id()).account.session());
    }

    @Test public void dynamicCodeFromAnotherServerDoesNotSubmit() throws Exception {
        Account a = account("alpha", "session-a", "1");
        String qr = "https://pro.yuketang.cn/api/v3/lesson/check-in/dynamic-qr-code?c=sample&t=1234&s=sample";
        RainApi.Problem problem = assertThrows(RainApi.Problem.class, () -> api.checkIn(a, "123", qr));
        assertEquals(RainApi.Failure.REJECTED, problem.kind);
        assertEquals(0, server.getRequestCount());
    }

    private CheckinController controller(Account... accounts) {
        return new CheckinController(Arrays.asList(accounts), api, work::addLast, Runnable::run,
                () -> {}, ignored -> {}, ignored -> {});
    }

    private void drain() {
        while (!work.isEmpty()) work.removeFirst().run();
    }

    private static Account account(String id, String sid, String uid) {
        return new Account(id, Account.Server.STANDARD, id, "pw", "", sid, uid, "", 0, false, "");
    }

    private void respond(String json) {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(json));
    }

    private void scanSuccess(String lesson) {
        respond("{\"code\":0,\"data\":{\"type\":\"checkin\",\"value\":\"" + lesson + "\"}}");
    }

    @Test public void classroomCheckinSendsJsonAndSuppliedDeviceMetadata() throws Exception {
        java.util.Map<String, String> device = new java.util.LinkedHashMap<>();
        device.put("brand", "Test Device");
        device.put("systemversion", "15");
        device.put("incremental", "test-build");
        RainApi deviceApi = new RainApi((stage, id, http, code, elapsed) -> {}, new OkHttpClient(),
                ignored -> server.url("/"), device);
        respond("{\"code\":0,\"data\":{\"lessonToken\":\"token\"}}");
        assertEquals(RainApi.Admission.ADMITTED,
                deviceApi.checkIn(account("alpha", "session-a", "1"), "123", "ordinary"));
        RecordedRequest request = server.takeRequest();
        assertEquals("application/json", request.getHeader("Content-Type"));
        assertEquals("Test Device", request.getHeader("brand"));
        assertEquals("15", request.getHeader("systemversion"));
        assertEquals("test-build", request.getHeader("incremental"));
        assertNull(request.getHeader("isphysicaldevice"));
    }
}
