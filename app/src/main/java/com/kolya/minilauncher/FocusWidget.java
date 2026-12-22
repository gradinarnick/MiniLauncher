package com.kolya.minilauncher;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

/**
 * Виджет «Фокуса» на рабочем столе. Размер меняется: маленький — одна строка
 * (YouTube, Telegram 5 мин, цвет 5 мин), большой — все кнопки по минутам.
 * Каждая кнопка открывает на время без кода; пока открыто — кнопка «Закрыть».
 */
public class FocusWidget extends AppWidgetProvider {
    static final String ACTION = "com.kolya.minilauncher.WIDGET";
    private static final int[] TG = {2, 5, 10, 15};
    private static final int[] GRAY = {2, 5, 10, 15, 20};

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        for (int id : ids) draw(c, m, id);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle options) {
        draw(c, m, id);
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        super.onReceive(c, intent);
        if (!ACTION.equals(intent.getAction())) return;
        String a = intent.getStringExtra("a");
        if (a == null) return;
        Prefs p = new Prefs(c);
        long now = System.currentTimeMillis();
        String msg = null;
        if (a.equals("yt")) {
            if (p.until("video") > now) {
                msg = "YouTube уже открыт";
            } else if (p.freeLeft() == 0) {
                msg = "На сегодня YouTube всё. Завтра снова";
            } else {
                p.useFree();
                p.setUntil("video", now + Prefs.FREE_MINUTES * 60_000L);
                Net.enforcePrivateDns(c);
                msg = "YouTube открыт до " + Guard.clock(p.until("video"));
            }
        } else if (a.equals("yt_close")) {
            p.setUntil("video", 0);
            Net.enforcePrivateDns(c);
            msg = "Видео снова закрыто";
        } else if (a.startsWith("tg") && !a.equals("tg_close")) {
            int min = parse(a.substring(2));
            p.setUntil("tg", now + min * 60_000L);
            msg = "Telegram открыт до " + Guard.clock(p.until("tg"));
            for (String pkg : new String[]{"org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"}) {
                Intent li = c.getPackageManager().getLaunchIntentForPackage(pkg);
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(li); } catch (Exception ignored) { }
                    break;
                }
            }
        } else if (a.equals("tg_close")) {
            p.setUntil("tg", 0);
            msg = "Telegram снова закрыт";
        } else if (a.startsWith("gray") && !a.equals("gray_close")) {
            int min = parse(a.substring(4));
            p.setUntil("gray", now + min * 60_000L);
            Guard.setPhoneGrayscale(c, false);
            msg = "Цвет до " + Guard.clock(p.until("gray"));
        } else if (a.equals("gray_close")) {
            p.setUntil("gray", 0);
            Guard.enforceGrayscale(c, p);
            msg = "Снова чёрно-белый";
        } else if (a.equals("night")) {
            if (Guard.nightNow(p)) {
                p.setUntil("night", now + 2 * 60_000L);
                msg = "Всё открыто до " + Guard.clock(p.until("night"));
            }
        } else if (a.equals("night_close")) {
            p.setUntil("night", 0);
            msg = "Ночной режим снова включён";
        }
        if (msg != null) Toast.makeText(c, msg, Toast.LENGTH_SHORT).show();
        updateAll(c);
    }

    private static int parse(String s) {
        try { return Math.max(1, Math.min(60, Integer.parseInt(s))); } catch (Exception e) { return 2; }
    }

    /** Перерисовать все виджеты (вызывается из службы раз в 30 секунд и после нажатий). */
    static void updateAll(Context c) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        int[] ids = m.getAppWidgetIds(new ComponentName(c, FocusWidget.class));
        for (int id : ids) draw(c, m, id);
    }

    private static void draw(Context c, AppWidgetManager m, int id) {
        Bundle o = m.getAppWidgetOptions(id);
        int h = o == null ? 0 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
        boolean compact = h > 0 && h < 110;
        Prefs p = new Prefs(c);
        long now = System.currentTimeMillis();
        boolean yt = p.until("video") > now;
        boolean tg = p.until("tg") > now;
        boolean gray = p.until("gray") > now;
        boolean night = Guard.nightNow(p);
        boolean nightOpen = p.until("night") > now;

        RemoteViews v = new RemoteViews(c.getPackageName(), compact ? R.layout.widget_compact : R.layout.widget_full);
        show(v, R.id.w_yt, !yt);
        show(v, R.id.w_yt_close, yt);
        click(c, v, R.id.w_yt, "yt");
        click(c, v, R.id.w_yt_close, "yt_close");
        click(c, v, R.id.w_tg_close, "tg_close");
        click(c, v, R.id.w_gray_close, "gray_close");

        if (compact) {
            show(v, R.id.w_tg5, !tg);
            show(v, R.id.w_tg_close, tg);
            show(v, R.id.w_gray5, !gray);
            show(v, R.id.w_gray_close, gray);
            click(c, v, R.id.w_tg5, "tg5");
            click(c, v, R.id.w_gray5, "gray5");
        } else {
            if (!yt) v.setTextViewText(R.id.w_yt, "▶ YouTube " + Prefs.FREE_MINUTES + " мин · осталось " + p.freeLeft());
            else v.setTextViewText(R.id.w_yt_close, "Закрыть YouTube (до " + Guard.clock(p.until("video")) + ")");
            show(v, R.id.w_tg_chips, !tg);
            show(v, R.id.w_tg_close, tg);
            if (tg) v.setTextViewText(R.id.w_tg_close, "Telegram до " + Guard.clock(p.until("tg")) + " · Закрыть");
            show(v, R.id.w_gray_chips, !gray);
            show(v, R.id.w_gray_close, gray);
            if (gray) v.setTextViewText(R.id.w_gray_close, "Цвет до " + Guard.clock(p.until("gray")) + " · Закрыть");
            for (int min : TG) click(c, v, idOf(c, "w_tg" + min), "tg" + min);
            for (int min : GRAY) click(c, v, idOf(c, "w_gray" + min), "gray" + min);
            show(v, R.id.w_night, night && !nightOpen);
            show(v, R.id.w_night_close, night && nightOpen);
            click(c, v, R.id.w_night, "night");
            click(c, v, R.id.w_night_close, "night_close");
            StringBuilder s = new StringBuilder();
            if (night) s.append(nightOpen ? "ночь выкл." : "ночь");
            if (!p.grayscale()) { if (s.length() > 0) s.append(" · "); s.append("цвет всегда"); }
            v.setTextViewText(R.id.w_status, s.length() == 0 ? "защита включена" : s.toString());
        }
        m.updateAppWidget(id, v);
    }

    private static int idOf(Context c, String name) {
        return c.getResources().getIdentifier(name, "id", c.getPackageName());
    }

    private static void show(RemoteViews v, int viewId, boolean on) {
        if (viewId != 0) v.setViewVisibility(viewId, on ? View.VISIBLE : View.GONE);
    }

    private static void click(Context c, RemoteViews v, int viewId, String action) {
        if (viewId == 0) return;
        Intent i = new Intent(c, FocusWidget.class).setAction(ACTION).putExtra("a", action);
        PendingIntent pi = PendingIntent.getBroadcast(c, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(viewId, pi);
    }
}
