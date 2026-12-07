package io.github.jahn2007.yktcheckin;

record Account(String id, Server server, String login, String password, String alias,
               String session, String uid, String name, long checkedAt, boolean signedOut, String csrf) {

    enum Server {
        STANDARD("雨课堂", "www.yuketang.cn"),
        PRO("专业版", "pro.yuketang.cn"),
        CHANGJIANG("长江雨课堂", "changjiang.yuketang.cn"),
        HUANGHE("黄河雨课堂", "huanghe.yuketang.cn");

        final String label;
        final String host;

        Server(String label, String host) {
            this.label = label;
            this.host = host;
        }

        @Override public String toString() {
            return label + " · " + host;
        }
    }

    String label() {
        if (!alias.isEmpty()) return alias;
        if (!name.isEmpty()) return name;
        if (login.length() < 5) return "账号 " + id.substring(0, 6);
        return "账号 · " + login.substring(login.length() - 4);
    }

    Account authenticated(String sid, String csrf, RainApi.Profile profile) {
        return new Account(id, server, login, password, alias, sid, profile.uid(),
                profile.name(), System.currentTimeMillis(), false, csrf);
    }

    Account withoutSession() {
        return withSession("", "", signedOut);
    }

    Account withSession(String sid, String csrf, boolean signedOut) {
        return new Account(id, server, login, password, alias, sid, uid, name, 0, signedOut, csrf);
    }

    boolean hasCredentials() { return !login.isEmpty() && !password.isEmpty(); }
}
