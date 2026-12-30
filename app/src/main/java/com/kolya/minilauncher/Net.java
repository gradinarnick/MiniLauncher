package com.kolya.minilauncher;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;

/** Системные настройки, которые «Фокус» держит сам (нужно разрешение WRITE_SECURE_SETTINGS через adb). */
final class Net {
    private Net() {}

    /** Фильтр видео — NextDNS (профиль «Фокус»), подключённый как «Частный DNS». VPN не нужен. */
    static final String NEXTDNS = "b7f741.dns.nextdns.io";
    /** Тот же фильтр, но Instagram разрешён: включается на время кнопки «Instagram». */
    static final String NEXTDNS_IG = "1bf3b9.dns.nextdns.io";

    /** Включён ли «Частный DNS» с фильтром NextDNS. */
    static boolean dnsFilterOn(Context c) {
        try {
            ContentResolver cr = c.getContentResolver();
            return "hostname".equals(Settings.Global.getString(cr, "private_dns_mode"))
                    && (NEXTDNS.equalsIgnoreCase(Settings.Global.getString(cr, "private_dns_specifier"))
                    || NEXTDNS_IG.equalsIgnoreCase(Settings.Global.getString(cr, "private_dns_specifier")));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * С разрешением с компьютера «Фокус» сам держит «Частный DNS»: фильтр включён, пока действует блок видео,
     * и выключен на время открытого доступа или режима банка.
     */
    /** Строка для экрана «Фокуса»: что сейчас с «Частным DNS» и правами (чтобы видеть причину блокировки). */
    static String dnsStatus(Context c) {
        String mode = "?", spec = "?";
        try {
            ContentResolver cr = c.getContentResolver();
            mode = String.valueOf(Settings.Global.getString(cr, "private_dns_mode"));
            spec = String.valueOf(Settings.Global.getString(cr, "private_dns_specifier"));
        } catch (Exception ignored) {}
        return "DNS: " + mode + " " + spec + " · права: " + (Guard.canControlSystem(c) ? "да" : "нет")
                + " · браузер: " + Lists.mainBrowser;
    }

    static void enforcePrivateDns(Context c) {
        if (Guard.RETIRED || !Guard.canControlSystem(c)) return;
        try {
            Prefs p = new Prefs(c);
            boolean want = p.videoBlock() && !Guard.temp(p, "all") && !Guard.temp(p, "video") && !Guard.temp(p, "bank");
            ContentResolver cr = c.getContentResolver();
            String target = Guard.temp(p, "ig") ? NEXTDNS_IG : NEXTDNS;
            boolean right = "hostname".equals(Settings.Global.getString(cr, "private_dns_mode"))
                    && target.equalsIgnoreCase(Settings.Global.getString(cr, "private_dns_specifier"));
            if (want && !right) {
                Settings.Global.putString(cr, "private_dns_specifier", target);
                Settings.Global.putString(cr, "private_dns_mode", "hostname");
            } else if (!want && dnsFilterOn(c)) {
                Settings.Global.putString(cr, "private_dns_mode", "opportunistic");
            }
        } catch (Exception ignored) {}
    }

    /** Если защиту в «Специальных возможностях» выключили — включает её обратно. */
    static void ensureAccessibility(Context c) {
        if (Guard.RETIRED) return;
        if (!Guard.canControlSystem(c)) return;
        if (Guard.temp(new Prefs(c), "bank")) return; // идёт «режим банка» — защита выключена на время
        try {
            ContentResolver cr = c.getContentResolver();
            String full = new ComponentName(c, GuardService.class).flattenToString();
            String shortName = new ComponentName(c, GuardService.class).flattenToShortString();
            String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) cur = "";
            if (!cur.contains(full) && !cur.contains(shortName)) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        cur.isEmpty() ? full : cur + ":" + full);
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            }
        } catch (Exception ignored) {}
    }
}
