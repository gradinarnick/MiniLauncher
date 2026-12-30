package com.kolya.minilauncher;

import android.net.Uri;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ключ из QR-кода Google Authenticator (просьба Коли, 30.12.2026).
 * Понимает экспорт «Перенести аккаунты» (otpauth-migration://offline?data=…, внутри protobuf)
 * и обычный otpauth://totp/…?secret=….
 */
final class KeyImport {
    private KeyImport() {}

    static final class Account {
        final String name, issuer, secret; // secret — base32
        Account(String name, String issuer, String secret) { this.name = name; this.issuer = issuer; this.secret = secret; }
        String title() {
            if (issuer != null && !issuer.isEmpty() && name != null && !name.startsWith(issuer)) return issuer + ": " + name;
            return name == null || name.isEmpty() ? (issuer == null ? "Без имени" : issuer) : name;
        }
        boolean isFokus() {
            String s = ((issuer == null ? "" : issuer) + " " + (name == null ? "" : name)).toLowerCase(Locale.ROOT);
            return s.contains("fokus") || s.contains("фокус") || s.contains("focus");
        }
    }

    static List<Account> parse(String text) {
        List<Account> out = new ArrayList<>();
        if (text == null) return out;
        text = text.trim();
        try {
            if (text.startsWith("otpauth-migration://")) {
                String data = Uri.parse(text).getQueryParameter("data");
                if (data == null) return out;
                byte[] b = Base64.decode(data.replace(' ', '+'), Base64.DEFAULT);
                Pb p = new Pb(b);
                while (p.more()) {
                    int tag = p.varint();
                    if ((tag >>> 3) == 1 && (tag & 7) == 2) out.add(param(new Pb(p.bytes())));
                    else p.skip(tag & 7);
                }
            } else if (text.startsWith("otpauth://")) {
                Uri u = Uri.parse(text);
                if (!"totp".equalsIgnoreCase(u.getHost())) return out;
                String sec = u.getQueryParameter("secret");
                String label = u.getPath() == null ? "" : u.getPath().replaceFirst("^/", "");
                if (sec != null && !sec.isEmpty()) out.add(new Account(label, u.getQueryParameter("issuer"), sec.replace(" ", "").toUpperCase(Locale.ROOT)));
            }
        } catch (Exception ignored) {}
        // только TOTP с ключом
        List<Account> ok = new ArrayList<>();
        for (Account a : out) if (a != null && a.secret != null && a.secret.length() >= 16) ok.add(a);
        return ok;
    }

    /** OtpParameters: 1 secret, 2 name, 3 issuer, 4 algorithm, 5 digits, 6 type (2 = TOTP). */
    private static Account param(Pb p) {
        byte[] secret = null;
        String name = "", issuer = "";
        int type = 2, digits = 1, algo = 1;
        while (p.more()) {
            int tag = p.varint(), f = tag >>> 3, wt = tag & 7;
            if (f == 1 && wt == 2) secret = p.bytes();
            else if (f == 2 && wt == 2) name = new String(p.bytes(), StandardCharsets.UTF_8);
            else if (f == 3 && wt == 2) issuer = new String(p.bytes(), StandardCharsets.UTF_8);
            else if (f == 4 && wt == 0) algo = p.varint();
            else if (f == 5 && wt == 0) digits = p.varint();
            else if (f == 6 && wt == 0) type = p.varint();
            else p.skip(wt);
        }
        // «Фокус» считает только SHA1, 6 цифр, по времени
        if (secret == null || type != 2 || (digits != 1 && digits != 0) || (algo != 1 && algo != 0)) return null;
        return new Account(name, issuer, Totp.base32(secret));
    }

    /** Минимальное чтение protobuf. */
    private static final class Pb {
        private final byte[] b;
        private int i;
        Pb(byte[] b) { this.b = b; }
        boolean more() { return i < b.length; }
        int varint() {
            int r = 0, s = 0;
            while (true) {
                int x = b[i++] & 0xff;
                r |= (x & 0x7f) << s;
                if ((x & 0x80) == 0) return r;
                s += 7;
            }
        }
        byte[] bytes() {
            int n = varint();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(b, i, n);
            i += n;
            return o.toByteArray();
        }
        void skip(int wt) {
            if (wt == 0) varint();
            else if (wt == 2) i += varint();
            else if (wt == 5) i += 4;
            else if (wt == 1) i += 8;
            else i = b.length;
        }
    }
}
