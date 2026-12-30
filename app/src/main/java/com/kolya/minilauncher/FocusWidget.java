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
    private static final int[] IG = {2, 3, 15, 30};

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
        } else if (a.startsWith("ig") && !a.equals("ig_close")) {
            int min = parse(a.substring(2));
            p.setUntil("ig", now + min * 60_000L);
            Net.enforcePrivateDns(c);
            msg = "Instagram открыт до " + Guard.clock(p.until("ig"));
            for (String pkg : new String[]{"com.instagram.android", "com.instagram.lite"}) {
                Intent li = c.getPackageManager().getLaunchIntentForPackage(pkg);
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(li); } catch (Exception ignored) { }
                    break;
                }
            }
        } else if (a.equals("all5")) {
            p.setUntil("all", now + 5 * 60_000L);
            if (Guard.canControlSystem(c)) Guard.setPhoneGrayscale(c, false);
            Net.enforcePrivateDns(c);
            msg = "Всё открыто до " + Guard.clock(p.until("all"));
        } else if (a.equals("all_close")) {
            p.setUntil("all", 0);
            Net.enforcePrivateDns(c);
            msg = "Всё снова закрыто";
        } else if (a.equals("ig_close")) {
            p.setUntil("ig", 0);
            Net.enforcePrivateDns(c);
            msg = "Instagram снова закрыт";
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
        } else if (a.equals("bank_close")) {
            p.setUntil("bank", 0);
            Net.ensureAccessibility(c);
            Net.enforcePrivateDns(c);
            msg = "Защита снова включена";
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

    private static final int SMALL = 0, MEDIUM = 1, LARGE = 2, WIDE = 3;

    private static void draw(Context c, AppWidgetManager m, int id) {
        RemoteViews v;
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            // Android сам выбирает разметку по размеру, который тянет пользователь.
            java.util.Map<android.util.SizeF, RemoteViews> map = new java.util.HashMap<>();
            map.put(new android.util.SizeF(110f, 50f), build(c, SMALL));
            map.put(new android.util.SizeF(300f, 50f), build(c, WIDE));
            map.put(new android.util.SizeF(240f, 150f), build(c, MEDIUM));
            map.put(new android.util.SizeF(250f, 250f), build(c, LARGE));
            v = new RemoteViews(map);
        } else {
            Bundle o = m.getAppWidgetOptions(id);
            int w = o == null ? 250 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250);
            int h = o == null ? 110 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 110);
            v = build(c, h < 150 ? (w >= 300 ? WIDE : SMALL) : w < 240 ? SMALL : h >= 250 && w >= 250 ? LARGE : MEDIUM);
        }
        m.updateAppWidget(id, v);
    }

    private static RemoteViews build(Context c, int size) {
        if (size == SMALL || size == WIDE) return buildTiles(c, size);
        // Средний и большой: компактный пульт, по строке на функцию, кнопки минут прямо в строке.
        RemoteViews v = new RemoteViews(c.getPackageName(), size == MEDIUM ? R.layout.widget_medium : R.layout.widget_large);
        Prefs p = new Prefs(c);
        long now = System.currentTimeMillis();

        long allUntil = p.until("all");
        boolean all = allUntil > now;
        if (!row(c, v, "al", all, allUntil, "all_close")) {
            v.setTextViewText(R.id.c_al, "Снять всё на 5 мин");
            click(c, v, R.id.c_al, "all5");
        }
        long ytUntil = p.until("video");
        boolean yt = ytUntil > now;
        int left = p.freeLeft();
        if (!row(c, v, "yt", yt, ytUntil, "yt_close")) {
            v.setTextViewText(R.id.c_yt, left > 0 ? "Смотреть " + Prefs.FREE_MINUTES + " мин · ещё " + left : "На сегодня всё");
            click(c, v, R.id.c_yt, "yt");
        }
        long tgUntil = p.until("tg"), igUntil = p.until("ig");
        boolean tg = tgUntil > now, ig = igUntil > now;
        if (!row(c, v, "tg", tg, tgUntil, "tg_close")) for (int m : TG) click(c, v, idOf(c, "c_tg" + m), "tg" + m);
        if (!row(c, v, "ig", ig, igUntil, "ig_close")) for (int m : IG) click(c, v, idOf(c, "c_ig" + m), "ig" + m);
        if (size == MEDIUM) return v;

        long grUntil = p.until("gray"), bkUntil = p.until("bank");
        boolean gr = grUntil > now, bk = bkUntil > now;
        if (!row(c, v, "gr", gr, grUntil, "gray_close")) for (int m : GRAY) click(c, v, idOf(c, "c_gr" + m), "gray" + m);
        if (!row(c, v, "bk", bk, bkUntil, "bank_close")) {
            String bankName = p.bankApp() != null ? AppRepository.label(c, p.bankApp()) : "банк";
            v.setTextViewText(R.id.c_bk, "Открыть " + bankName + " на 10 мин");
            Intent bi = new Intent(c, MainActivity.class).putExtra("page", "bank")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            v.setOnClickPendingIntent(R.id.c_bk, PendingIntent.getActivity(c, 7301, bi,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        boolean night = Guard.nightNow(p);
        long ntUntil = p.until("night");
        boolean nightOpen = ntUntil > now;
        show(v, R.id.r_nt, night);
        if (night && !row(c, v, "nt", nightOpen, ntUntil, "night_close")) {
            v.setTextViewText(R.id.c_nt, "Открыть всё на 2 мин");
            click(c, v, R.id.c_nt, "night");
        }
        String status = all ? "всё открыто на 5 мин" : bk ? "защита выключена для банка" : yt || tg || ig || gr || nightOpen ? "открыто на время" : night ? "ночной режим" : "всё под защитой";
        v.setTextViewText(R.id.w_status, status);
        return v;
    }

    /** Строка пульта. Открыто — вместо кнопок минут одна плашка «до 14:20 · закрыть». Возвращает open. */
    private static boolean row(Context c, RemoteViews v, String key, boolean open, long until, String closeAction) {
        int chips = idOf(c, "r_" + key + "_chips"), state = idOf(c, "r_" + key + "_state");
        show(v, chips, !open);
        show(v, state, open);
        if (open) {
            v.setTextViewText(state, "до " + Guard.clock(until) + " · закрыть");
            click(c, v, state, closeAction);
        }
        return open;
    }

    private static RemoteViews buildTiles(Context c, int size) {
        int layout = size == SMALL ? R.layout.widget_small : R.layout.widget_wide;
        RemoteViews v = new RemoteViews(c.getPackageName(), layout);
        Prefs p = new Prefs(c);
        long now = System.currentTimeMillis();

        // YouTube
        long ytUntil = p.until("video");
        boolean yt = ytUntil > now;
        int left = p.freeLeft();
        // Открытая плитка: крестик + «до 14:20». В узком ряду подписи нет — время встаёт вместо названия.
        boolean w = size == WIDE;
        tile(c, v, "yt", yt, yt && w ? "до " + Guard.clock(ytUntil) : "YouTube", yt ? "до " + Guard.clock(ytUntil) : left > 0 ? Prefs.FREE_MINUTES + " мин · ещё " + left : "на сегодня всё",
                R.drawable.wg_tile_yt, R.drawable.wg_dot_yt, R.drawable.wg_ic_play, yt ? "yt_close" : "yt");
        if (size == SMALL) return v;

        long tgUntil = p.until("tg"), grUntil = p.until("gray");
        boolean tg = tgUntil > now, gr = grUntil > now;
        tile(c, v, "tg", tg, tg && w ? "до " + Guard.clock(tgUntil) : "Telegram", tg ? "до " + Guard.clock(tgUntil) : "5 мин",
                R.drawable.wg_tile_tg, R.drawable.wg_dot_tg, R.drawable.wg_ic_send, tg ? "tg_close" : "tg5");
        tile(c, v, "gr", gr, gr && w ? "до " + Guard.clock(grUntil) : "Цвет", gr ? "до " + Guard.clock(grUntil) : "5 мин",
                R.drawable.wg_tile_gr, R.drawable.wg_dot_gr, R.drawable.wg_ic_palette, gr ? "gray_close" : "gray5");
        // Банк: «Фокус» выключается на 10 минут и открывает приложение банка (как кнопка на главном экране).
        long bkUntil = p.until("bank");
        boolean bk = bkUntil > now;
        String bankName = p.bankApp() != null ? AppRepository.label(c, p.bankApp()) : "Банк";
        tile(c, v, "bk", bk, bk && w ? "до " + Guard.clock(bkUntil) : bankName, bk ? "до " + Guard.clock(bkUntil) : "10 мин",
                R.drawable.wg_tile_bk, R.drawable.wg_dot_bk, R.drawable.wg_ic_bank, bk ? "bank_close" : null);
        if (!bk) {
            Intent bi = new Intent(c, MainActivity.class).putExtra("page", "bank")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            v.setOnClickPendingIntent(R.id.t_bk, PendingIntent.getActivity(c, 7301, bi,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        return v;
    }

    /** Плитка: закрыто — свой цвет и иконка; открыто — зелёная, крестик, «до 14:20», нажатие закрывает. */
    private static void tile(Context c, RemoteViews v, String key, boolean open, String title, String sub,
                             int tint, int dot, int icon, String action) {
        int t = idOf(c, "t_" + key), ic = idOf(c, "t_" + key + "_ic");
        v.setInt(t, "setBackgroundResource", open ? R.drawable.wg_tile_open : tint);
        v.setInt(ic, "setBackgroundResource", open ? R.drawable.wg_dot_open : dot);
        v.setImageViewResource(ic, open ? R.drawable.wg_ic_close : icon);
        int ti = idOf(c, "t_" + key + "_title"), su = idOf(c, "t_" + key + "_sub");
        v.setTextViewText(ti, title);
        v.setTextViewText(su, sub);
        textColor(c, v, ti, open ? R.color.wg_on_open : R.color.wg_text);
        textColor(c, v, su, open ? R.color.wg_on_open_sub : R.color.wg_muted);
        if (action != null) click(c, v, t, action);
    }

    /** Цвет текста из ресурса: на Android 12+ его подставляет сам рабочий стол (светлая/тёмная тема). */
    private static void textColor(Context c, RemoteViews v, int id, int colorRes) {
        if (id == 0) return;
        if (android.os.Build.VERSION.SDK_INT >= 31) v.setColorStateList(id, "setTextColor", colorRes);
        else v.setTextColor(id, c.getColor(colorRes));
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
