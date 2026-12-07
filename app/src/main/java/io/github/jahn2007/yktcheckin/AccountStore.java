package io.github.jahn2007.yktcheckin;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class AccountStore {
    private final SharedPreferences prefs;

    AccountStore(Context context) {
        prefs = context.getSharedPreferences("accounts", Context.MODE_PRIVATE);
    }

    List<Account> load() {
        List<Account> accounts = new ArrayList<>();
        try {
            JSONArray rows = new JSONArray(prefs.getString("rows", "[]"));
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                accounts.add(new Account(row.getString("id"),
                        Account.Server.valueOf(row.getString("server")), row.getString("login"),
                        row.getString("password"), row.optString("alias"), row.optString("session"),
                        row.optString("uid"), row.optString("name"), row.optLong("checkedAt"),
                        row.optBoolean("signedOut"), row.optString("csrf")));
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // Preserve rows already read if a persisted record is malformed.
        }
        return accounts;
    }

    void save(List<Account> accounts) {
        JSONArray rows = new JSONArray();
        try {
            for (Account account : accounts) {
                rows.put(new JSONObject().put("id", account.id()).put("server", account.server().name())
                        .put("login", account.login()).put("password", account.password())
                        .put("alias", account.alias()).put("session", account.session())
                        .put("uid", account.uid()).put("name", account.name())
                        .put("checkedAt", account.checkedAt()).put("signedOut", account.signedOut())
                        .put("csrf", account.csrf()));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        prefs.edit().putString("rows", rows.toString()).apply();
    }
}
