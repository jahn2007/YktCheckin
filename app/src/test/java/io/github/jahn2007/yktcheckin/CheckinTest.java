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

    private CheckinController controller(Account... accounts) {
        return new CheckinController(Arrays.asList(accounts), api, work::addLast, Runnable::run,
                () -> {}, ignored -> {}, ignored -> {});
    }

    private void drain() {
        while (!work.isEmpty()) work.removeFirst().run();
    }

    private static Account account(String id, String sid, String uid) {
        return new Account(id, Account.Server.STANDARD, id, "pw", "", sid, uid, "", 0);
    }

    private void respond(String json) {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(json));
    }

    private void scanSuccess(String lesson) {
        respond("{\"code\":0,\"data\":{\"type\":\"checkin\",\"value\":\"" + lesson + "\"}}");
    }
}
