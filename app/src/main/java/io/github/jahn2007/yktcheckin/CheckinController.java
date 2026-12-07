package io.github.jahn2007.yktcheckin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Owns the queue and account state on the UI thread. Workers receive immutable account snapshots. */
final class CheckinController {
    private static final int MAX_PENDING = 8;
    private static final int ROUNDS_TO_SHOW = 24;

    enum Status {
        OK("已确认入课"), ALREADY("此前已在课堂"), UNCONFIRMED("入课待确认"),
        FAILED("失败"), SKIPPED("跳过");

        final String label;
        Status(String label) { this.label = label; }
    }

    record Outcome(Status status, String message) {}

    static final class Row {
        Account account;
        boolean busy;
        String sessionStatus;
        String lastResult = "";
        int lastResultRound;
        RainApi.Challenge challenge;
        boolean loginRejected;
        boolean checkinAuthRejected;

        Row(Account account) {
            this.account = account;
            sessionStatus = account.signedOut() ? "已退出登录" : account.session().isEmpty() ? "未登录" : "已保存会话";
        }
    }

    static final class Round {
        final int number;
        final long scannedAt = System.currentTimeMillis();
        final Map<String, Outcome> results = new LinkedHashMap<>();

        Round(int number) { this.number = number; }
    }

    private record Task(Round round, String qr) {}

    static final class Batch {
        final List<String> accounts;
        final Deque<Round> recent = new ArrayDeque<>();
        final Set<String> seen = new HashSet<>();
        final Map<String, Deque<Task>> pending = new LinkedHashMap<>();
        volatile boolean stopped;
        int rounds;
        Task latest;

        Batch(List<String> accounts) {
            this.accounts = Collections.unmodifiableList(new ArrayList<>(accounts));
            for (String id : accounts) pending.put(id, new ArrayDeque<>());
        }
    }

    private interface Work<T> {
        T run() throws Exception;
    }

    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final RainApi api;
    private final Executor workers;
    private final Executor ui;
    private final Runnable changed;
    private final Consumer<List<Account>> save;
    private final Consumer<String> log;
    private Batch batch;
    private boolean closed;

    CheckinController(List<Account> accounts, RainApi api, Executor workers, Executor ui,
                      Runnable changed, Consumer<List<Account>> save, Consumer<String> log) {
        for (Account account : accounts) rows.put(account.id(), new Row(account));
        this.api = api;
        this.workers = workers;
        this.ui = ui;
        this.changed = changed;
        this.save = save;
        this.log = log;
    }

    List<Row> rows() { return new ArrayList<>(rows.values()); }
    Row row(String id) { return rows.get(id); }
    Batch batch() { return batch; }

    boolean put(Account account) {
        Row old = row(account.id());
        if (old != null && old.busy) return false;
        for (Row row : rows.values()) {
            Account other = row.account;
            if (!account.login().isEmpty() && !other.id().equals(account.id()) && account.server() == other.server()
                    && account.login().equals(other.login())) return false;
        }
        rows.put(account.id(), new Row(account));
        persist();
        changed.run();
        return true;
    }

    boolean remove(String id) {
        Row row = row(id);
        if (row == null || row.busy) return false;
        rows.remove(id);
        persist();
        changed.run();
        return true;
    }

    void probe(List<String> ids) {
        for (String id : ids) {
            Row row = row(id);
            if (row == null || row.busy || row.challenge != null) continue;
            if (row.account.session().isEmpty()) {
                row.sessionStatus = row.account.signedOut() ? "已退出登录" : "未登录";
                continue;
            }
            Account account = row.account;
            row.sessionStatus = "正在检查会话";
            run(row, () -> api.probe(account), profile -> {
                row.account = account.authenticated(account.session(), account.csrf(), profile);
                row.sessionStatus = "会话有效";
                persist();
            }, error -> sessionError(row, error));
        }
        changed.run();
    }

    void repair(List<String> ids) {
        for (String id : ids) {
            Row row = row(id);
            if (row == null || row.busy || row.challenge != null || !row.account.session().isEmpty()
                    || !row.account.hasCredentials()) continue;
            login(row, null);
        }
    }

    void login(String id) {
        Row row = row(id);
        if (row != null && !row.busy && row.challenge == null && row.account.hasCredentials()) login(row, null);
    }

    boolean beginWebLogin(String id) {
        Row row = row(id);
        if (row == null || row.busy) return false;
        row.busy = true;
        changed.run();
        return true;
    }

    void finishWebLogin(String id, RainApi.WebSession session) {
        Row row = row(id);
        if (closed || row == null) return;
        row.busy = false;
        if (session == null) {
            changed.run();
            return;
        }
        Account account = row.account;
        row.sessionStatus = "正在验证网页会话";
        run(row, () -> api.acceptSession(account, session.session(), session.csrf()), result -> saveLogin(row, result), error -> {
            row.sessionStatus = "网页会话未保存 · " + errorText(error);
            row.loginRejected = true;
            if (row.challenge == null) finishWaiting(row, row.sessionStatus);
        });
    }

    void logout(String id) {
        Row row = row(id);
        if (row == null || row.busy || row.account.session().isEmpty()) return;
        Account account = row.account;
        row.sessionStatus = "正在退出登录";
        run(row, () -> { api.logout(account); return true; }, ignored -> saveLogout(row, "已退出登录"),
                error -> saveLogout(row, "已退出本地 · " + errorText(error)));
    }

    private void saveLogout(Row row, String status) {
        row.account = row.account.withSession("", "", true);
        row.sessionStatus = status;
        row.challenge = null;
        row.loginRejected = false;
        finishWaiting(row, "账号已退出登录");
        persist();
        log.accept("退出登录 / " + shortId(row.account.id()) + " / " + status);
    }

    void completeChallenge(String id, RainApi.Challenge expected, RainApi.Proof proof) {
        Row row = row(id);
        if (row == null || row.busy || row.challenge != expected) return;
        row.challenge = null;
        login(row, proof);
    }

    private void login(Row row, RainApi.Proof proof) {
        Account account = row.account;
        row.loginRejected = false;
        row.sessionStatus = "正在登录";
        run(row, () -> api.login(account, proof), login -> saveLogin(row, login), error -> {
            row.sessionStatus = errorText(error);
            if (error instanceof RainApi.Problem problem) row.challenge = problem.challenge;
            if (row.challenge == null) {
                row.loginRejected = error instanceof RainApi.Problem;
                finishWaiting(row, errorText(error));
            }
        });
    }

    private void saveLogin(Row row, RainApi.Login login) {
        Account account = row.account;
        for (Row other : rows.values()) {
            if (other != row && other.account.server() == account.server()
                    && other.account.uid().equals(login.profile().uid())) {
                row.sessionStatus = "该服务器已有相同 UID 的账号";
                row.loginRejected = true;
                finishWaiting(row, row.sessionStatus);
                return;
            }
        }
        row.challenge = null;
        row.loginRejected = false;
        row.account = account.authenticated(login.session(), login.csrf(), login.profile());
        row.checkinAuthRejected = false;
        row.sessionStatus = "会话有效";
        persist();
        useLatestPending(row, "登录完成后使用最新码");
    }

    private void sessionError(Row row, Exception error) {
        row.sessionStatus = errorText(error);
        if (error instanceof RainApi.Problem p) {
            row.challenge = p.challenge;
            if (p.kind == RainApi.Failure.EXPIRED || p.kind == RainApi.Failure.IDENTITY) {
                row.account = row.account.withoutSession();
                persist();
            }
        }
    }

    void start(List<String> ids) {
        batch = new Batch(ids);
        for (String id : ids) {
            Row row = row(id);
            row.lastResult = "";
            row.lastResultRound = 0;
        }
        log.accept("开始扫描，选中账号 " + ids.size());
        changed.run();
    }

    void stop() {
        if (batch == null || batch.stopped) return;
        batch.stopped = true;
        for (String id : batch.accounts) {
            Deque<Task> queue = batch.pending.get(id);
            Row row = row(id);
            String waiting = waitingForLogin(row);
            String reason = waiting.isEmpty() ? "扫描已结束" : "扫描已结束（" + waiting + "）";
            while (!queue.isEmpty()) result(batch, queue.removeFirst().round(), row, Status.SKIPPED, reason);
        }
        batch.seen.clear();
        batch.latest = null;
        log.accept("结束扫描，共 " + batch.rounds + " 轮");
        changed.run();
    }

    void scanned(String qr) {
        if (batch == null || batch.stopped || qr == null || qr.isEmpty() || !batch.seen.add(digest(qr))) return;
        Round round = new Round(++batch.rounds);
        batch.latest = new Task(round, qr);
        batch.recent.addFirst(round);
        while (batch.recent.size() > ROUNDS_TO_SHOW) batch.recent.removeLast();
        log.accept("识别第 " + round.number + " 轮，派发 " + batch.accounts.size() + " 个账号");
        for (String id : batch.accounts) {
            Row row = row(id);
            Deque<Task> queue = batch.pending.get(id);
            String waiting = waitingForLogin(row);
            if (!waiting.isEmpty()) {
                while (!queue.isEmpty()) {
                    result(batch, queue.removeFirst().round(), row, Status.SKIPPED, waiting);
                }
                log.accept("第 " + round.number + " 轮 / " + shortId(id) + " / " + waiting);
            }
            if (queue.size() >= MAX_PENDING) {
                result(batch, queue.removeFirst().round(), row, Status.SKIPPED, "等待过久，保留后续二维码");
            }
            queue.addLast(batch.latest);
            advance(row);
        }
        changed.run();
    }

    private void advance(Row row) {
        Deque<Task> queue = currentQueue(row);
        if (queue == null || queue.isEmpty() || row.busy || row.challenge != null) return;
        Account account = row.account;
        if (account.session().isEmpty()) {
            if (!row.loginRejected && !account.signedOut() && account.hasCredentials()) login(row, null);
            return;
        }
        Task task = queue.removeFirst();
        Batch active = batch;
        boolean checkSessionOnRejection = !row.checkinAuthRejected;
        run(row, () -> {
            if (active.stopped) return new Outcome(Status.SKIPPED, "扫描已结束");
            String lesson = api.scan(account, task.qr());
            if (active.stopped) return new Outcome(Status.SKIPPED, "扫描已结束");
            try {
                return switch (api.checkIn(account, lesson, task.qr())) {
                    case ADMITTED -> new Outcome(Status.OK, "服务端已返回课堂令牌");
                    case ALREADY_ADMITTED -> new Outcome(Status.ALREADY, "服务端提示已参加课堂");
                    case SUBMITTED -> new Outcome(Status.UNCONFIRMED, "签到已提交，未返回课堂令牌");
                    case ALREADY_SIGNED -> new Outcome(Status.UNCONFIRMED, "服务端提示已签到，入课待确认");
                };
            } catch (RainApi.Problem problem) {
                if (problem.kind != RainApi.Failure.CHECKIN_AUTH || !checkSessionOnRejection || active.stopped) {
                    throw problem;
                }
                try {
                    api.probe(account);
                } catch (RainApi.Problem probeFailure) {
                    if (probeFailure.kind == RainApi.Failure.EXPIRED || probeFailure.kind == RainApi.Failure.IDENTITY) {
                        throw probeFailure;
                    }
                    throw problem;
                } catch (java.io.IOException ignored) {
                    throw problem;
                }
                throw new RainApi.Problem(RainApi.Failure.CHECKIN_AUTH,
                        problem.getMessage() + "；账号会话检查通过");
            } catch (java.io.IOException e) {
                return new Outcome(Status.UNCONFIRMED, "签到请求结果未知（" + e.getClass().getSimpleName() + "）");
            }
        }, outcome -> {
            result(active, task.round(), row, outcome.status(), outcome.message());
            if (batch == active && outcome.status() == Status.UNCONFIRMED) {
                useLatestPending(row, "继续使用最新码");
            }
        }, error -> {
            result(active, task.round(), row, Status.FAILED, errorText(error));
            if (batch == active) useLatestPending(row, "失败后使用最新码重试");
            if (error instanceof RainApi.Problem p && p.kind == RainApi.Failure.CHECKIN_AUTH) {
                row.checkinAuthRejected = true;
                row.sessionStatus = "当前会话被签到接口拒绝";
            } else if (error instanceof RainApi.Problem p && p.kind == RainApi.Failure.EXPIRED) {
                sessionError(row, p);
                if (batch == active && !active.stopped && row.account.hasCredentials()) login(row, null);
            } else if (error instanceof RainApi.Problem p && p.kind == RainApi.Failure.IDENTITY) {
                sessionError(row, p);
            }
        });
    }

    static String waitingForLogin(Row row) {
        if (row == null) return "";
        if (row.challenge != null) return "等待人工验证";
        Account account = row.account;
        if (account.session().isEmpty() && row.busy) return "等待登录完成";
        if (account.session().isEmpty()
                && (row.loginRejected || account.signedOut() || !account.hasCredentials())) return "等待重新登录";
        return "";
    }

    private void useLatestPending(Row row, String reason) {
        Deque<Task> queue = currentQueue(row);
        if (queue == null) return;
        while (queue.size() > 1) result(batch, queue.removeFirst().round(), row, Status.SKIPPED, reason);
    }

    private void finishWaiting(Row row, String reason) {
        Deque<Task> queue = currentQueue(row);
        if (queue == null) return;
        while (!queue.isEmpty()) result(batch, queue.removeFirst().round(), row, Status.FAILED, reason);
    }

    private Deque<Task> currentQueue(Row row) {
        return batch == null || batch.stopped ? null : batch.pending.get(row.account.id());
    }

    private void result(Batch batch, Round round, Row row, Status status, String reason) {
        if (row == null) return;
        round.results.put(row.account.id(), new Outcome(status, reason));
        if (this.batch == batch && round.number >= row.lastResultRound) {
            row.lastResult = "第 " + round.number + " 轮 · " + reason;
            row.lastResultRound = round.number;
        }
        log.accept("第 " + round.number + " 轮 / " + shortId(row.account.id()) + " / " + status.label + " / " + reason);
    }

    private <T> void run(Row row, Work<T> work, Consumer<T> success, Consumer<Exception> failure) {
        row.busy = true;
        changed.run();
        workers.execute(() -> {
            try {
                T outcome = work.run();
                ui.execute(() -> complete(row, () -> success.accept(outcome)));
            } catch (Exception e) {
                ui.execute(() -> complete(row, () -> {
                    log.accept("账号 " + shortId(row.account.id()) + " / " + errorText(e));
                    failure.accept(e);
                }));
            }
        });
    }

    private void complete(Row row, Runnable update) {
        if (closed) return;
        row.busy = false;
        update.run();
        advance(row);
        changed.run();
    }

    void close() {
        closed = true;
        if (batch != null) batch.stopped = true;
        api.cancel();
    }

    private void persist() {
        List<Account> accounts = new ArrayList<>();
        for (Row row : rows.values()) accounts.add(row.account);
        save.accept(accounts);
    }

    static String errorText(Exception error) {
        if (error instanceof RainApi.Problem) return error.getMessage();
        if (error instanceof java.io.IOException) return "网络请求失败（" + error.getClass().getSimpleName() + "）";
        return "处理失败（" + error.getClass().getSimpleName() + "）";
    }

    static String shortId(String id) { return id.substring(0, Math.min(8, id.length())); }

    private static String digest(String qr) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(qr.getBytes(StandardCharsets.UTF_8));
            return java.util.Arrays.toString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
