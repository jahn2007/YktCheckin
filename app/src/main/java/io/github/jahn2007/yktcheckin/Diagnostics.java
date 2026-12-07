package io.github.jahn2007.yktcheckin;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class Diagnostics {
    private static final int LIMIT = 64 * 1024;
    private final SharedPreferences prefs;
    private final File current;
    private final File previous;

    Diagnostics(Context context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        current = new File(context.getFilesDir(), "diagnostics.log");
        previous = new File(context.getFilesDir(), "diagnostics.previous.log");
    }

    synchronized boolean enabled() {
        return prefs.getBoolean("diagnostics", false);
    }

    synchronized void setEnabled(boolean enabled) {
        prefs.edit().putBoolean("diagnostics", enabled).apply();
        if (enabled) write("详细日志已开启");
    }

    synchronized void write(String message) {
        if (!enabled()) return;
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        byte[] line = (time + "  " + message + "\n").getBytes(StandardCharsets.UTF_8);
        if (current.length() + line.length > LIMIT) {
            if (previous.exists()) previous.delete();
            if (!current.renameTo(previous)) current.delete();
        }
        try (FileOutputStream stream = new FileOutputStream(current, true)) {
            stream.write(line);
        } catch (IOException ignored) {
            // The diagnostic file is optional and must not interrupt a batch.
        }
    }

    synchronized String read() {
        return read(previous) + read(current);
    }

    private static String read(File file) {
        if (!file.exists()) return "";
        try (java.io.FileInputStream input = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) out.write(buffer, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException ignored) {
            return "";
        }
    }

    synchronized void clear() {
        current.delete();
        previous.delete();
    }
}
