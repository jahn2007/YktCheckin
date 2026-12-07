package io.github.jahn2007.yktcheckin;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.ResultPoint;
import com.journeyapps.barcodescanner.BarcodeCallback;
import com.journeyapps.barcodescanner.BarcodeResult;
import com.journeyapps.barcodescanner.BarcodeView;
import com.journeyapps.barcodescanner.CameraPreview;
import com.journeyapps.barcodescanner.DefaultDecoderFactory;
import com.journeyapps.barcodescanner.ViewfinderView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int CAMERA_PERMISSION = 7;
    private static final int BACKGROUND = 0xfff3f7f4;
    private static final int SURFACE = 0xffffffff;
    private static final int INK = 0xff142923;
    private static final int MUTED = 0xff50655c;
    private static final int ACCENT = 0xff12684d;
    private static final int SOFT = 0xffe0eee7;

    private final Set<String> selected = new LinkedHashSet<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(5);
    private CheckinController controller;
    private Diagnostics diagnostics;
    private LinearLayout accountList;
    private TextView overview;
    private TextView scanSummary;
    private TextView cameraStatus;
    private Button scanButton;
    private Button selectButton;
    private BarcodeView camera;
    private AlertDialog humanDialog;
    private Dialog webLoginDialog;
    private boolean showingScan;
    private boolean startingScan;
    private boolean cameraFailed;
    private boolean refreshPending;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AccountStore store = new AccountStore(this);
        diagnostics = new Diagnostics(this);
        java.util.Map<String, String> deviceHeaders = new java.util.LinkedHashMap<>();
        deviceHeaders.put("brand", Build.BRAND + " " + Build.MODEL);
        deviceHeaders.put("systemversion", Build.VERSION.RELEASE);
        deviceHeaders.put("incremental", Build.VERSION.INCREMENTAL);
        RainApi api = new RainApi((stage, id, http, code, ms) -> diagnostics.write(stage + " / "
                + CheckinController.shortId(id) + " / HTTP " + http
                + (code == null ? "" : " / 业务码 " + code) + " / " + ms + " ms"), deviceHeaders);
        controller = new CheckinController(store.load(), api, workers, this::runOnUiThread,
                this::scheduleRefresh, store::save, diagnostics::write);
        if (savedInstanceState != null) {
            ArrayList<String> restored = savedInstanceState.getStringArrayList("selection");
            if (restored != null) selected.addAll(restored);
        }
        showHome();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putStringArrayList("selection", new ArrayList<>(selected));
    }

    private void showHome() {
        releaseCamera();
        showingScan = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = root();
        root.addView(title("雨课堂签到测试", 28));
        overview = caption("");
        root.addView(overview, spaced(-1, -2, 2, 18));

        LinearLayout top = horizontal();
        top.addView(button("添加账号", true, () -> edit(null)), half(0));
        top.addView(button("详细日志", false, this::showLogs), half(8));
        root.addView(top);

        LinearLayout actions = horizontal();
        actions.addView(button("检查会话", false, this::chooseProbe), half(0));
        actions.addView(button("补登失效", false, () -> {
            List<String> targets = selected.isEmpty() ? allIds() : new ArrayList<>(selected);
            controller.repair(targets);
            if (targets.isEmpty()) toast("请先添加账号");
        }), half(8));
        root.addView(actions, spaced(-1, -2, 8, 14));

        LinearLayout heading = horizontal();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(title("测试账号", 19), new LinearLayout.LayoutParams(0, -2, 1));
        selectButton = button("全选", false, () -> {
            List<String> ids = allIds();
            if (selected.containsAll(ids)) selected.clear();
            else selected.addAll(ids);
            refresh();
        });
        heading.addView(selectButton);
        root.addView(heading);
        accountList = scrollList(root);
        CheckinController.Batch last = controller.batch();
        if (last != null && last.rounds > 0) {
            root.addView(button("查看上次轮次结果", false, this::showResults), spaced(-1, -2, 8, 0));
        }
        scanButton = button("开始连续扫码", true, this::requestScan);
        root.addView(scanButton, spaced(-1, -2, 8, 0));
        setContentView(root);
        refresh();
    }

    private void showScan() {
        showingScan = true;
        cameraFailed = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = root();
        root.addView(title("连续扫码", 25));
        scanSummary = caption("");
        root.addView(scanSummary, spaced(-1, -2, 4, 10));
        FrameLayout preview = new FrameLayout(this);
        preview.setBackgroundColor(0xff143128);
        camera = new BarcodeView(this);
        camera.setDecoderFactory(new DefaultDecoderFactory(Collections.singletonList(BarcodeFormat.QR_CODE)));
        preview.addView(camera, new FrameLayout.LayoutParams(-1, -1));
        ViewfinderView finder = new ViewfinderView(this, null);
        finder.setCameraPreview(camera);
        preview.addView(finder, new FrameLayout.LayoutParams(-1, -1));
        cameraStatus = text("将课堂二维码对准取景框", 13, Color.WHITE);
        cameraStatus.setGravity(Gravity.CENTER);
        cameraStatus.setBackgroundColor(0xd9143128);
        FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-1, dp(34), Gravity.BOTTOM);
        preview.addView(cameraStatus, label);
        root.addView(preview, spaced(-1, dp(260), 0, 12));
        camera.addStateListener(new CameraPreview.StateListener() {
            @Override public void previewSized() {}
            @Override public void previewStarted() {}
            @Override public void previewStopped() {}
            @Override public void cameraClosed() {}
            @Override public void cameraError(Exception error) {
                cameraFailed = true;
                cameraStatus.setText("相机无法启动，结束后可重新打开");
                diagnostics.write("相机启动失败 / " + error.getClass().getSimpleName());
            }
        });
        camera.decodeContinuous(new BarcodeCallback() {
            @Override public void barcodeResult(BarcodeResult result) { controller.scanned(result.getText()); }
            @Override public void possibleResultPoints(List<ResultPoint> points) {
                for (ResultPoint point : points) finder.addPossibleResultPoint(point);
            }
        });
        accountList = scrollList(root);
        LinearLayout bottom = horizontal();
        bottom.addView(button("轮次结果", false, this::showResults), half(0));
        bottom.addView(button("结束扫描", true, this::finishScan), half(8));
        root.addView(bottom, spaced(-1, -2, 8, 0));
        setContentView(root);
        refresh();
        camera.resume();
    }

    private void scheduleRefresh() {
        if (refreshPending) return;
        refreshPending = true;
        getWindow().getDecorView().postDelayed(() -> {
            refreshPending = false;
            if (!isDestroyed()) refresh();
        }, 80);
    }

    private void refresh() {
        if (accountList == null) return;
        accountList.removeAllViews();
        if (showingScan) {
            CheckinController.Batch batch = controller.batch();
            scanSummary.setText(batch.accounts.size() + " 个账号 · 已识别 " + batch.rounds + " 轮");
            if (!cameraFailed && batch.latest != null) {
                cameraStatus.setText("最近识别 " + time(batch.recent.getFirst().scannedAt) + " · 继续采集");
            }
            for (String id : batch.accounts) {
                CheckinController.Row row = controller.row(id);
                if (row != null) accountList.addView(accountCard(row, true));
            }
            return;
        }
        List<CheckinController.Row> rows = controller.rows();
        int sessions = 0;
        for (CheckinController.Row row : rows) {
            if (selected.contains(row.account.id()) && !row.account.session().isEmpty()) sessions++;
            accountList.addView(accountCard(row, false));
        }
        overview.setText(rows.size() + " 个账号 · 已选 " + selected.size() + " 个 · " + sessions + " 个有会话");
        selectButton.setEnabled(!rows.isEmpty());
        selectButton.setText(!rows.isEmpty() && selected.size() == rows.size() ? "取消全选" : "全选");
        scanButton.setEnabled(!selected.isEmpty());
        if (rows.isEmpty()) {
            TextView empty = caption("还没有账号。添加账号后可批量登录并开始扫码。");
            empty.setPadding(dp(12), dp(30), dp(12), dp(12));
            accountList.addView(empty);
        }
    }

    private View accountCard(CheckinController.Row row, boolean scanPage) {
        Account account = row.account;
        LinearLayout card = vertical();
        card.setBackground(shape(SURFACE, 14));
        card.setPadding(dp(12), dp(7), dp(12), dp(9));
        card.setLayoutParams(spaced(-1, -2, 6, 2));
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        if (scanPage) {
            header.addView(title(account.label(), 15), new LinearLayout.LayoutParams(0, -2, 1));
        } else {
            CheckBox check = new CheckBox(this);
            check.setText(account.label());
            check.setTextSize(16);
            check.setTextColor(INK);
            check.setChecked(selected.contains(account.id()));
            check.setOnCheckedChangeListener((view, checked) -> {
                if (checked) selected.add(account.id());
                else selected.remove(account.id());
                scheduleRefresh();
            });
            header.addView(check, new LinearLayout.LayoutParams(0, -2, 1));
            Button edit = button("编辑", false, () -> edit(row));
            edit.setEnabled(!row.busy);
            header.addView(edit);
        }
        card.addView(header);
        String identity = account.server().host + " · " + row.sessionStatus;
        if (!scanPage && account.checkedAt() > 0) identity += " · " + time(account.checkedAt());
        card.addView(caption(identity), spaced(-1, -2, 4, 0));
        if (scanPage && !row.lastResult.isEmpty()) card.addView(caption(row.lastResult), spaced(-1, -2, 4, 0));
        if (!scanPage || account.session().isEmpty() || row.challenge != null || row.checkinAuthRejected) {
            LinearLayout loginActions = horizontal();
            if (row.challenge != null) {
                Button verify = button("去验证", true, () -> verify(row));
                verify.setEnabled(!row.busy);
                loginActions.addView(verify, half(0));
            } else if (account.hasCredentials() && account.session().isEmpty()) {
                Button login = button("账密登录", false, () -> controller.login(account.id()));
                login.setEnabled(!row.busy);
                loginActions.addView(login, half(0));
            }
            if (account.session().isEmpty() || row.challenge != null) {
                Button scanLogin = button("扫码登录", false, () -> openWebLogin(account));
                scanLogin.setEnabled(!row.busy);
                loginActions.addView(scanLogin, half(loginActions.getChildCount() == 0 ? 0 : 8));
            } else if (!scanPage) {
                Button logout = button("退出登录", false, () -> controller.logout(account.id()));
                logout.setEnabled(!row.busy);
                loginActions.addView(logout, half(0));
            }
            if (row.checkinAuthRejected && !account.session().isEmpty() && row.challenge == null) {
                Button loginAgain = button("重新网页登录", false, () -> openWebLogin(account));
                loginAgain.setEnabled(!row.busy);
                loginActions.addView(loginAgain, half(loginActions.getChildCount() == 0 ? 0 : 8));
            }
            card.addView(loginActions, spaced(-1, -2, 6, 0));
        }
        return card;
    }

    private void requestScan() {
        if (selected.isEmpty()) return;
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            toast("此设备没有可用相机");
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            startingScan = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        } else {
            beginScan();
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != CAMERA_PERMISSION || !startingScan) return;
        startingScan = false;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) beginScan();
        else toast("需要授予相机权限才能扫码");
    }

    private void beginScan() {
        controller.start(new ArrayList<>(selected));
        showScan();
    }

    private void finishScan() {
        controller.stop();
        showHome();
    }

    private void edit(CheckinController.Row row) {
        Account old = row == null ? null : row.account;
        LinearLayout form = vertical();
        form.setPadding(dp(20), dp(8), dp(20), dp(5));
        EditText user = field("手机号", InputType.TYPE_CLASS_PHONE, old == null ? "" : old.login());
        EditText password = field("密码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                old == null ? "" : old.password());
        EditText alias = field("备注（可选）", InputType.TYPE_CLASS_TEXT, old == null ? "" : old.alias());
        form.addView(user);
        form.addView(password);
        form.addView(alias);
        form.addView(caption("服务器"), spaced(-1, -2, 10, 0));
        Spinner server = new Spinner(this, Spinner.MODE_DIALOG);
        ArrayAdapter<Account.Server> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, Account.Server.values());
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        server.setAdapter(options);
        if (old != null) server.setSelection(old.server().ordinal());
        form.addView(server, spaced(-1, dp(48), 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(old == null ? "添加账号" : "编辑账号")
                .setView(form).setPositiveButton("保存", null).setNegativeButton("取消", null);
        if (old != null) builder.setNeutralButton("删除", (dialog, which) -> new AlertDialog.Builder(this)
                .setTitle("删除此账号？").setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    if (controller.remove(old.id())) {
                        selected.remove(old.id());
                        refresh();
                    } else toast("此账号正在处理，请稍后再试");
                }).show());
        else builder.setNeutralButton("扫码登录", (dialog, which) -> {
            Account.Server chosen = (Account.Server) server.getSelectedItem();
            Account account = new Account(UUID.randomUUID().toString(), chosen, "", "",
                    alias.getText().toString().trim(), "", "", "", 0, false, "");
            if (controller.put(account)) {
                selected.add(account.id());
                openWebLogin(account);
            }
        });
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String login = user.getText().toString().trim();
            String pwd = password.getText().toString();
            boolean qrOnly = old != null && old.login().isEmpty() && login.isEmpty() && pwd.isEmpty();
            if (!qrOnly && login.isEmpty()) { user.setError("请输入手机号"); return; }
            if (!qrOnly && pwd.isEmpty()) { password.setError("请输入密码"); return; }
            Account.Server chosen = (Account.Server) server.getSelectedItem();
            boolean same = old != null && old.server() == chosen && old.login().equals(login);
            boolean keepSession = same && old.password().equals(pwd);
            Account account = new Account(old == null ? UUID.randomUUID().toString() : old.id(), chosen, login,
                    pwd, alias.getText().toString().trim(), keepSession ? old.session() : "",
                    same ? old.uid() : "", same ? old.name() : "", keepSession ? old.checkedAt() : 0,
                    same && old.signedOut(), keepSession ? old.csrf() : "");
            if (!controller.put(account)) { toast("账号已存在或正在处理"); return; }
            if (old == null) selected.add(account.id());
            dialog.dismiss();
            refresh();
        });
    }

    private void chooseProbe() {
        List<String> ids = allIds();
        if (ids.isEmpty()) { toast("请先添加账号"); return; }
        new AlertDialog.Builder(this).setTitle("检查会话")
                .setItems(new String[]{"检查选中（" + selected.size() + "）", "检查全部（" + ids.size() + "）"},
                        (dialog, which) -> controller.probe(which == 0 ? new ArrayList<>(selected) : ids))
                .show();
    }

    private void verify(CheckinController.Row row) {
        RainApi.Challenge expected = row.challenge;
        if (expected == null || loginDialogOpen()) return;
        if (expected.appId().isEmpty()) {
            openWebLogin(row.account);
            return;
        }
        humanDialog = CaptchaDialog.show(this, expected.appId(), proof ->
                controller.completeChallenge(row.account.id(), expected, proof));
    }

    private boolean loginDialogOpen() {
        return humanDialog != null && humanDialog.isShowing()
                || webLoginDialog != null && webLoginDialog.isShowing();
    }

    private void openWebLogin(Account account) {
        if (loginDialogOpen() || !controller.beginWebLogin(account.id())) return;
        webLoginDialog = WebLoginDialog.show(this, account.server(), session -> {
            webLoginDialog = null;
            controller.finishWebLogin(account.id(), session);
        });
    }

    private void showResults() {
        CheckinController.Batch batch = controller.batch();
        if (batch == null || batch.recent.isEmpty()) { toast("还没有扫码结果"); return; }
        List<CheckinController.Round> rounds = new ArrayList<>(batch.recent);
        String[] labels = new String[rounds.size()];
        for (int i = 0; i < labels.length; i++) {
            CheckinController.Round round = rounds.get(i);
            int confirmed = 0;
            for (CheckinController.Outcome result : round.results.values()) {
                if (result.status() == CheckinController.Status.OK || result.status() == CheckinController.Status.ALREADY) confirmed++;
            }
            labels[i] = "第 " + round.number + " 轮 · " + time(round.scannedAt) + " · 已确认 " + confirmed
                    + " / " + batch.accounts.size() + " · 已处理 " + round.results.size();
        }
        new AlertDialog.Builder(this).setTitle("最近轮次")
                .setItems(labels, (dialog, index) -> showRound(batch, rounds.get(index), labels[index]))
                .setNegativeButton("关闭", null).show();
    }

    private void showRound(CheckinController.Batch batch, CheckinController.Round round, String title) {
        StringBuilder results = new StringBuilder();
        for (String id : batch.accounts) {
            CheckinController.Row row = controller.row(id);
            CheckinController.Outcome outcome = round.results.get(id);
            results.append(row == null ? CheckinController.shortId(id) : row.account.label()).append("\n");
            if (outcome != null) results.append(outcome.status().label).append(" · ").append(outcome.message());
            else {
                String waiting = row == null ? "" : CheckinController.waitingForLogin(row);
                results.append(waiting.isEmpty() ? "处理中" : waiting);
            }
            results.append("\n\n");
        }
        new AlertDialog.Builder(this).setTitle(title).setMessage(results.toString().trim())
                .setPositiveButton("关闭", null).show();
    }

    private void showLogs() {
        LinearLayout panel = vertical();
        panel.setPadding(dp(18), dp(6), dp(18), dp(8));
        Switch toggle = new Switch(this);
        toggle.setText("记录详细日志");
        toggle.setTextSize(16);
        toggle.setChecked(diagnostics.enabled());
        panel.addView(toggle, spaced(-1, dp(48), 0, 4));
        TextView body = text("", 12, INK);
        body.setTextIsSelectable(true);
        body.setTypeface(Typeface.MONOSPACE);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        panel.addView(scroll, spaced(-1, dp(245), 2, 8));
        Runnable load = () -> {
            String logs = diagnostics.read();
            body.setText(logs.isEmpty() ? "暂无记录" : logs);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        };
        toggle.setOnCheckedChangeListener((button, checked) -> {
            diagnostics.setEnabled(checked);
            load.run();
        });
        LinearLayout actions = horizontal();
        actions.addView(button("复制", false, () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("签到详细日志", diagnostics.read()));
            toast("已复制日志");
        }), half(0));
        actions.addView(button("分享", false, () -> {
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain");
            share.putExtra(Intent.EXTRA_TEXT, diagnostics.read());
            startActivity(Intent.createChooser(share, "分享测试日志"));
        }), half(6));
        actions.addView(button("清空", false, () -> {
            diagnostics.clear();
            load.run();
        }), half(6));
        panel.addView(actions);
        new AlertDialog.Builder(this).setTitle("详细日志").setView(panel)
                .setPositiveButton("关闭", null).show();
        load.run();
    }

    @Override protected void onPause() {
        if (camera != null) camera.pause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (camera != null && !cameraFailed) camera.resume();
    }

    @Override public void onBackPressed() {
        if (showingScan) finishScan();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (humanDialog != null && humanDialog.isShowing()) humanDialog.dismiss();
        if (webLoginDialog != null && webLoginDialog.isShowing()) webLoginDialog.dismiss();
        releaseCamera();
        controller.close();
        workers.shutdownNow();
        super.onDestroy();
    }

    private void releaseCamera() {
        if (camera == null) return;
        camera.stopDecoding();
        camera.pause();
        camera = null;
    }

    private List<String> allIds() {
        List<String> ids = new ArrayList<>();
        for (CheckinController.Row row : controller.rows()) ids.add(row.account.id());
        return ids;
    }

    private LinearLayout root() {
        LinearLayout root = vertical();
        root.setPadding(dp(18), dp(16), dp(18), dp(14));
        root.setBackgroundColor(BACKGROUND);
        return root;
    }

    private LinearLayout scrollList(LinearLayout root) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout list = vertical();
        scroll.addView(list);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, 0, 1);
        size.topMargin = dp(2);
        root.addView(scroll, size);
        return list;
    }

    private LinearLayout vertical() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout horizontal() { return new LinearLayout(this); }

    private TextView title(String label, int size) {
        TextView title = text(label, size, INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return title;
    }

    private TextView caption(String label) { return text(label, 13, MUTED); }

    private TextView text(String value, int size, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private EditText field(String hint, int inputType, String value) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setHint(hint);
        field.setText(value);
        return field;
    }

    private Button button(String label, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(42));
        button.setMinimumHeight(dp(42));
        button.setPadding(dp(10), dp(4), dp(10), dp(4));
        button.setStateListAnimator(null);
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{0xff8e9d95, primary ? Color.WHITE : ACCENT}));
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, shape(0xffe6ebe7, 10));
        background.addState(new int[0], new RippleDrawable(ColorStateList.valueOf(0x30093020),
                shape(primary ? ACCENT : SOFT, 10), null));
        button.setBackground(background);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private LinearLayout.LayoutParams spaced(int width, int height, int top, int bottom) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(width, height);
        size.topMargin = dp(top);
        size.bottomMargin = dp(bottom);
        return size;
    }

    private LinearLayout.LayoutParams half(int left) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
        size.leftMargin = dp(left);
        return size;
    }

    private int dp(int amount) { return Math.round(amount * getResources().getDisplayMetrics().density); }

    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show(); }

    private static String time(long date) {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(date));
    }
}
