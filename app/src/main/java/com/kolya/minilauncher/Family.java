package com.kolya.minilauncher;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * «Семья» (просьба Коли, 30.12.2026; Диана знает и согласна): раз в 30 секунд телефон сообщает
 * на страницу семьи, какое приложение открыто и сколько минут сегодня в каждом приложении,
 * и забирает команды: kick — выкинуть из приложения, block — закрыть его на N минут, unblock.
 * Адрес страницы приходит только по ссылке со страницы семьи (fokus://family?u=…), в коде его нет.
 */
final class Family {
    private Family() {}

    private static volatile boolean busy;
    private static long last;

    static String url(Prefs p) { return p.str("fam_url"); }
    static String owner(Prefs p) { String o = p.str("fam_owner"); return o == null ? "Коля" : o; }

    /** Ссылка со страницы семьи: fokus://family?u=https://…/ */
    static boolean join(Context c, Uri data) {
        if (data == null || !"fokus".equals(data.getScheme()) || !"family".equals(data.getHost())) return false;
        String u = data.getQueryParameter("u");
        if (u == null || !u.startsWith("https://")) return false;
        if (!u.endsWith("/")) u += "/";
        Prefs p = new Prefs(c);
        p.putStr("fam_url", u);
        last = 0;
        return true;
    }

    static String deviceId(Context c) {
        Prefs p = new Prefs(c);
        String id = p.str("fam_id");
        if (id == null) {
            id = "a" + Long.toHexString(Double.doubleToLongBits(Math.random())) + Long.toHexString(System.nanoTime());
            if (id.length() > 30) id = id.substring(0, 30);
            p.putStr("fam_id", id);
        }
        return id;
    }

    static String deviceName(Context c) {
        try {
            String n = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
            if (n != null && !n.isEmpty()) return n;
        } catch (Exception ignored) {}
        return Build.MODEL;
    }

    /** Закрыто по команде семьи? */
    static long blockedUntil(Prefs p, String pkg) { return p.famBlock(pkg); }

    interface Kicker { void kick(String pkg); }

    /** Вызывается из службы раз в 3 секунды; сеть — раз в 30 секунд в отдельном потоке. */
    static void tick(Context c, Prefs p, String foreground, long since, Kicker k) {
        String base = url(p);
        long now = System.currentTimeMillis();
        if (base == null || busy || now - last < 30_000) return;
        last = now;
        busy = true;
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                JSONObject b = new JSONObject();
                b.put("id", deviceId(app));
                b.put("name", deviceName(app));
                b.put("owner", owner(p));
                b.put("platform", "android");
                if (foreground != null) {
                    b.put("app", foreground);
                    b.put("label", AppRepository.label(app, foreground));
                    b.put("since", since);
                }
                b.put("day", String.valueOf(Prefs.today()));
                JSONArray use = new JSONArray();
                for (Map.Entry<String, Long> e : p.usageToday().entrySet()) {
                    long min = e.getValue() / 60_000;
                    if (min < 1) continue;
                    use.put(new JSONObject().put("app", e.getKey()).put("label", AppRepository.label(app, e.getKey())).put("min", min));
                }
                b.put("usage", use);
                JSONArray bl = new JSONArray();
                for (Map.Entry<String, Long> e : p.famBlocks().entrySet()) {
                    String pkg = e.getKey();
                    bl.put(new JSONObject().put("app", pkg).put("label", AppRepository.label(app, pkg)).put("until", e.getValue()));
                }
                b.put("blocks", bl);
                JSONObject r = post(base + "report", b);
                JSONArray cmds = r.optJSONArray("cmds");
                if (cmds == null) return;
                List<String> kicks = new ArrayList<>();
                for (int i = 0; i < cmds.length(); i++) {
                    JSONObject m = cmds.getJSONObject(i);
                    String act = m.optString("action"), pkg = m.optString("app");
                    if (pkg.isEmpty()) continue;
                    if ("block".equals(act)) {
                        p.setFamBlock(pkg, System.currentTimeMillis() + Math.max(1, m.optInt("minutes", 15)) * 60_000L);
                        kicks.add(pkg);
                    } else if ("unblock".equals(act)) {
                        p.setFamBlock(pkg, 0);
                    } else if ("kick".equals(act)) {
                        kicks.add(pkg);
                    }
                }
                if (!kicks.isEmpty()) new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    for (String pkg : kicks) k.kick(pkg);
                });
            } catch (Exception ignored) {
            } finally {
                busy = false;
            }
        }).start();
    }

    private static JSONObject post(String u, JSONObject body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
        h.setConnectTimeout(10_000);
        h.setReadTimeout(10_000);
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setRequestProperty("content-type", "application/json");
        try (OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
        try (InputStream in = h.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return new JSONObject(out.toString("UTF-8"));
        } finally {
            h.disconnect();
        }
    }
}
