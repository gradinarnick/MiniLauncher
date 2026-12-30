package com.kolya.minilauncher;

import android.app.Activity;
import android.app.Dialog;
import android.app.TimePickerDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Главный экран «Фокуса»: плитки с картинками и экраны настроек. */
public class MainActivity extends Activity {
    private static final int REQ_VPN = 11, REQ_ADMIN = 12;
    private boolean retireAsked;

    private Prefs prefs;
    private FrameLayout host;
    private final ArrayDeque<Runnable> stack = new ArrayDeque<>();
    private Runnable current;
    private List<AppEntry> apps = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Insets insets = Insets.NONE;

    /** Новый ключ, который ещё не подтверждён кодом. */
    private String pendingSecret;
    /** Ключ взят из Google Authenticator по QR (не показываем свой QR, только проверка кода). */
    private boolean pendingImported;
    private String unlockScope = "all";
    private AppEntry unlockApp;
    private int unlockMinutes = 15;

    private final Runnable homePage = this::home;
    private final Runnable videoPage = this::videoPage;
    private final Runnable appsPage = this::appsPage;
    private final Runnable nightPage = this::nightPage;
    private final Runnable grayPage = this::grayPage;
    private final Runnable keyPage = this::keyPage;
    private final Runnable unlockPage = this::unlockPage;
    private final Runnable morePage = this::morePage;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            if (current == homePage || current == unlockPage) render();
            handler.postDelayed(this, 20_000);
        }
    };

    // ================================================================== жизненный цикл

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        getWindow().setDecorFitsSystemWindows(false);
        host = new FrameLayout(this);
        host.setBackgroundColor(Ui.BG);
        host.setOnApplyWindowInsetsListener((v, wi) -> {
            insets = wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            applyInsets();
            return WindowInsets.CONSUMED;
        });
        setContentView(host);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        Lists.refresh(this);
        apps = AppRepository.load(this);
        preset();
        current = homePage;
        if ("unlock".equals(getIntent().getStringExtra("page"))) {
            stack.push(homePage);
            current = unlockPage;
        }
        render();
        if ("bank".equals(getIntent().getStringExtra("page"))) handler.post(this::openBank); // кнопка «Банк» в виджете
        familyJoin(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if ("unlock".equals(intent.getStringExtra("page")) && current != unlockPage) open(unlockPage);
        if ("bank".equals(intent.getStringExtra("page"))) handler.post(this::openBank);
        familyJoin(intent);
    }

    /** Ссылка «Этот телефон» со страницы семьи. */
    private void familyJoin(Intent i) {
        if (i == null || !Family.join(this, i.getData())) return;
        i.setData(null);
        toast("Телефон подключён к «Семье»");
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Guard.RETIRED) {
            Guard.retire(this);
            FilterVpn.start(this);
            GuardService g = GuardService.instance;
            if (g != null) GuardService.pauseForBank(); // выключает службу защиты
            if (!retireAsked) {
                retireAsked = true;
                toast("Защита «Фокуса» снята. Его можно удалить.");
                handler.postDelayed(() -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {}
                }, 1200);
            }
        }
        Net.ensureAccessibility(this);
        Net.enforcePrivateDns(this);
        Guard.enforceGrayscale(this, prefs);
        FilterVpn.start(this);
        apps = AppRepository.load(this);
        render();
        // фильтр мог ещё не успеть запуститься — обновим экран чуть позже
        handler.postDelayed(() -> { if (current == homePage) render(); }, 1500);
        handler.postDelayed(refresher, 20_000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacksAndMessages(null);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        goBack();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_VPN && res == RESULT_OK) FilterVpn.start(this);
        if (req == QrScanActivity.REQ) {
            if (res == RESULT_OK && data != null) keyScanned(data.getStringExtra("text"));
            return;
        }
        handler.postDelayed(this::render, 800);
    }

    /** Первый запуск: Библия доступна ночью, мессенджеры — с паузой 20 секунд. */
    private void preset() {
        // Один раз: Telegram больше без паузы (раньше ставилась пауза 20 секунд).
        if (!prefs.tgFreeDone()) {
            for (AppEntry a : apps) {
                String p = a.pkg.toLowerCase(Locale.ROOT);
                boolean tg = p.contains("telegram") || p.contains("challegram") || p.contains("nekogram")
                        || p.contains("nekox") || p.contains("exteragram");
                if (tg && prefs.rule(a.pkg).startsWith("pause")) prefs.setRule(a.pkg, "allow");
            }
            prefs.setTgFreeDone();
        }
        if (prefs.presetDone()) return;
        Set<String> night = prefs.nightAllowed();
        for (AppEntry a : apps) {
            String l = a.label.toLowerCase(Locale.ROOT), p = a.pkg.toLowerCase(Locale.ROOT);
            if (l.contains("библи") || l.contains("bible") || l.contains("biblia") || l.contains("біблі")
                    || p.contains("bible") || p.contains("biblia")) {
                night.add(a.pkg);
            }
            if (Lists.DISTRACTING.contains(a.pkg) && "allow".equals(prefs.rule(a.pkg))) {
                prefs.setRule(a.pkg, "pause:20");
            }
        }
        prefs.setNightAllowed(night);
        prefs.setPresetDone();
    }

    // ================================================================== навигация

    private void open(Runnable page) {
        stack.push(current);
        current = page;
        render();
    }

    private void goBack() {
        if (stack.isEmpty()) {
            finish();
        } else {
            current = stack.pop();
            render();
        }
    }

    private void render() {
        if (current != null) current.run();
    }

    private void applyInsets() {
        if (host.getChildCount() == 0) return;
        View v = host.getChildAt(0);
        v.setPadding(insets.left, insets.top, insets.right, insets.bottom);
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;

    /** Новая страница: прокрутка + колонка. С заголовком и стрелкой «назад», если title не null. */
    private LinearLayout page(String title) {
        ScrollView sv = new ScrollView(this);
        sv.setClipToPadding(false);
        sv.setFillViewport(true);
        LinearLayout col = Ui.col(this);
        col.setPadding(dp(18), dp(6), dp(18), dp(36));
        sv.addView(col, new FrameLayout.LayoutParams(MATCH, WRAP));
        host.removeAllViews();
        host.addView(sv, new FrameLayout.LayoutParams(MATCH, MATCH));
        applyInsets();
        if (title != null) {
            LinearLayout bar = Ui.row(this);
            bar.setPadding(0, dp(10), 0, dp(10));
            TextView back = Ui.text(this, "←", 26, Ui.INK, false);
            back.setGravity(Gravity.CENTER);
            Ui.clickable(back, 22, this::goBack);
            bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
            TextView t = Ui.text(this, title, 22, Ui.INK, true);
            t.setPadding(dp(6), 0, 0, 0);
            bar.addView(t);
            col.addView(bar);
        }
        return col;
    }

    /** Большая карточка с картинкой сверху страницы. */
    private void hero(LinearLayout col, int ill, int softColor, String title, String text) {
        LinearLayout card = Ui.col(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(20), dp(22), dp(20), dp(22));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{softColor, 0xFFFFFFFF});
        g.setCornerRadius(dp(28));
        card.setBackground(g);
        card.setElevation(dp(1));
        ImageView art = Ui.image(this, ill, 132);
        card.addView(art);
        TextView t = Ui.text(this, title, 22, Ui.INK, true);
        t.setGravity(Gravity.CENTER);
        card.addView(t, Ui.lp(this, WRAP, WRAP, 12));
        if (text != null) {
            TextView s = Ui.text(this, text, 15, Ui.SUB, false);
            s.setGravity(Gravity.CENTER);
            card.addView(s, Ui.lp(this, WRAP, WRAP, 6));
        }
        col.addView(card, Ui.lp(this, MATCH, WRAP, 6));
        art.setAlpha(0f);
        art.setTranslationY(dp(10));
        art.animate().alpha(1f).translationY(0).setDuration(300).start();
    }

    private LinearLayout section(LinearLayout col, String title) {
        if (title != null) {
            TextView h = Ui.text(this, title, 14, Ui.SUB, true);
            h.setPadding(dp(6), 0, 0, 0);
            col.addView(h, Ui.lp(this, WRAP, WRAP, 20));
        }
        LinearLayout card = Ui.card(this);
        col.addView(card, Ui.lp(this, MATCH, WRAP, title != null ? 8 : 14));
        return card;
    }

    private void divider(LinearLayout card) {
        View d = new View(this);
        d.setBackgroundColor(Ui.LINE);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(MATCH, 1);
        p.topMargin = dp(12);
        p.bottomMargin = dp(12);
        card.addView(d, p);
    }

    /** Строка с переключателем. Нажатие — onClick (сам решает, нужен ли код). */
    private void toggleRow(LinearLayout card, int ic, int color, String title, String sub, boolean on, Runnable onClick) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, ic, on ? color : Ui.SUB, 42));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, title, 17, Ui.INK, true));
        if (sub != null) txt.addView(Ui.text(this, sub, 14, Ui.SUB, false), Ui.lp(this, WRAP, WRAP, 2));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        Switch sw = new Switch(this);
        sw.setChecked(on);
        sw.setClickable(false);
        sw.setFocusable(false);
        row.addView(sw);
        row.setPadding(0, dp(4), 0, dp(4));
        Ui.clickable(row, 12, onClick);
        card.addView(row);
    }

    private void statusRow(LinearLayout card, int ic, String title, boolean ok, String okText, String badText, Runnable fix) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, ic, ok ? 0xFF16A34A : 0xFFE11D48, 42));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, title, 16, Ui.INK, true));
        txt.addView(Ui.text(this, ok ? okText : badText, 14, ok ? Ui.SUB : Ui.RED, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!ok && fix != null) {
            TextView b = Ui.button(this, "Включить", Ui.BTN_SOFT);
            b.setPadding(dp(14), dp(8), dp(14), dp(8));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setOnClickListener(v -> fix.run());
            row.addView(b);
        }
        row.setPadding(0, dp(6), 0, dp(6));
        card.addView(row);
    }

    private TextView bullet(String s) {
        TextView t = Ui.text(this, s, 15, Ui.INK, false);
        t.setPadding(0, dp(4), 0, dp(4));
        android.graphics.drawable.Drawable d = getDrawable(R.drawable.ic_check).mutate();
        d.setTint(Ui.ACCENT);
        d.setBounds(0, 0, dp(18), dp(18));
        t.setCompoundDrawablesRelative(d, null, null, null);
        t.setCompoundDrawablePadding(dp(10));
        return t;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ================================================================== код владельца ключа

    /** Выполняет действие только после правильного одноразового кода. Без ключа — сразу. */
    private void requireCode(String why, Runnable ok) {
        if (prefs.secret() == null) {
            ok.run();
            return;
        }
        LinearLayout c = Ui.col(this);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.addView(Ui.image(this, R.drawable.ill_key, 84));
        TextView t = Ui.text(this, "Нужен код", 22, Ui.INK, true);
        c.addView(t, Ui.lp(this, WRAP, WRAP, 10));
        TextView w = Ui.text(this, why + "\nПопроси 6 цифр из Google Authenticator у владельца ключа.", 15, Ui.SUB, false);
        w.setGravity(Gravity.CENTER);
        c.addView(w, Ui.lp(this, WRAP, WRAP, 4));
        EditText et = codeField();
        c.addView(et, Ui.lp(this, MATCH, WRAP, 16));
        TextView err = Ui.text(this, "", 14, Ui.RED, false);
        err.setGravity(Gravity.CENTER);
        err.setVisibility(View.GONE);
        c.addView(err, Ui.lp(this, MATCH, WRAP, 8));
        TextView btn = Ui.button(this, "Подтвердить", Ui.BTN_PRIMARY);
        c.addView(btn, Ui.lp(this, MATCH, WRAP, 14));
        Dialog d = Ui.sheet(this, c);
        if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        et.requestFocus();
        Runnable check = () -> {
            if (Totp.verify(prefs, prefs.secret(), et.getText().toString())) {
                d.dismiss();
                ok.run();
            } else {
                err.setText("Код неверный или уже использован. Попроси новый.");
                err.setVisibility(View.VISIBLE);
                et.setText("");
            }
        };
        btn.setOnClickListener(v -> check.run());
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c2) {}
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c2) {}
            @Override public void afterTextChanged(Editable s) {
                if (s.length() == 6) check.run();
            }
        });
    }

    private EditText codeField() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        et.setLetterSpacing(0.35f);
        et.setGravity(Gravity.CENTER);
        et.setTypeface(Typeface.MONOSPACE);
        et.setTextColor(Ui.INK);
        et.setHint("••••••");
        et.setHintTextColor(0xFFCBD5E1);
        et.setBackground(Ui.round(0xFFFFFFFF, dp(18)));
        et.setPadding(dp(12), dp(14), dp(12), dp(14));
        return et;
    }

    // ================================================================== настройка шагов

    private boolean guardOn() { return GuardService.instance != null; }
    private boolean filterOn() { return Net.dnsFilterOn(this); }
    private boolean keyOn() { return prefs.secret() != null; }

    private ComponentName admin() { return new ComponentName(this, AdminReceiver.class); }

    private boolean adminOn() {
        DevicePolicyManager dpm = getSystemService(DevicePolicyManager.class);
        return dpm != null && dpm.isAdminActive(admin());
    }

    private void startFilter() {
        GuardService.setupBypassUntil = System.currentTimeMillis() + 90_000;
        if (!FilterVpn.USE_VPN) {
            if (Guard.canControlSystem(this)) {
                Net.enforcePrivateDns(this);
                handler.postDelayed(this::render, 800);
                return;
            }
            try {
                android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("dns", Net.NEXTDNS));
            } catch (Exception ignored) {}
            toast("Частный DNS → «Имя хоста» → вставь " + Net.NEXTDNS + " (уже скопировано)");
            try {
                startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            }
            return;
        }
        Intent i = VpnService.prepare(this);
        if (i != null) {
            try {
                startActivityForResult(i, REQ_VPN);
            } catch (Exception e) {
                toast("Не получилось открыть запрос VPN");
            }
        } else {
            FilterVpn.start(this);
            handler.postDelayed(this::render, 800);
        }
    }

    private void requestAdmin() {
        GuardService.setupBypassUntil = System.currentTimeMillis() + 90_000;
        Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin())
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Пока включено, «Фокус» нельзя удалить без кода владельца ключа.");
        try {
            startActivityForResult(i, REQ_ADMIN);
        } catch (Exception e) {
            toast("Не получилось открыть настройку");
        }
    }

    private void openGuardSettings() {
        LinearLayout c = Ui.col(this);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.addView(Ui.image(this, R.drawable.ill_shield, 96));
        c.addView(Ui.text(this, "Включи защиту", 22, Ui.INK, true), Ui.lp(this, WRAP, WRAP, 10));
        TextView s = Ui.text(this,
                "1. Нажми «Открыть настройки».\n"
                        + "2. Найди «Фокус — защита» (иногда в «Установленные приложения»).\n"
                        + "3. Включи и подтверди.\n\n"
                        + "Если переключатель серый: Настройки → Приложения → Фокус → ⋮ (вверху справа) → "
                        + "«Разрешить ограниченные настройки», затем снова сюда.", 15, Ui.SUB, false);
        c.addView(s, Ui.lp(this, MATCH, WRAP, 8));
        TextView b = Ui.button(this, "Открыть настройки", Ui.BTN_PRIMARY);
        c.addView(b, Ui.lp(this, MATCH, WRAP, 16));
        Dialog d = Ui.sheet(this, c);
        b.setOnClickListener(v -> {
            d.dismiss();
            GuardService.setupBypassUntil = System.currentTimeMillis() + 120_000;
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                toast("Открой: Настройки → Специальные возможности");
            }
        });
    }

    private int stepsDone() {
        int n = 0;
        if (keyOn()) n++;
        if (guardOn()) n++;
        if (filterOn()) n++;
        if (adminOn()) n++;
        return n;
    }

    // ================================================================== главная

    private void home() {
        LinearLayout col = page(null);

        LinearLayout head = Ui.row(this);
        head.setPadding(dp(4), dp(18), dp(4), dp(14));
        LinearLayout ht = Ui.col(this);
        ht.addView(Ui.text(this, "Фокус", 32, Ui.INK, true));
        String date = new SimpleDateFormat("EEEE, d MMMM", Locale.forLanguageTag("ru")).format(new Date());
        ht.addView(Ui.text(this, date.substring(0, 1).toUpperCase(Locale.ROOT) + date.substring(1), 15, Ui.SUB, false));
        head.addView(ht, new LinearLayout.LayoutParams(0, WRAP, 1));
        col.addView(head);

        // ---- состояние: большая карточка только пока защита не настроена
        int done = stepsDone();
        boolean ok = done == 4;
        if (ok) {
            LinearLayout st = Ui.row(this);
            st.setGravity(Gravity.CENTER_VERTICAL);
            st.setPadding(dp(16), dp(14), dp(16), dp(14));
            st.setBackground(Ui.round(0xFFECFDF5, dp(20)));
            View dot = new View(this);
            dot.setBackground(Ui.round(0xFF22C55E, dp(6)));
            st.addView(dot, new LinearLayout.LayoutParams(dp(12), dp(12)));
            LinearLayout stt = Ui.col(this);
            stt.setPadding(dp(12), 0, 0, 0);
            stt.addView(Ui.text(this, "Защита включена", 16, 0xFF065F46, true));
            stt.addView(Ui.text(this, summary(), 13, 0xFF047857, false));
            st.addView(stt, new LinearLayout.LayoutParams(0, WRAP, 1));
            col.addView(st);
        }

        // ---- всё на 5 минут без кода, сколько угодно раз (просьба Коли, 30.12.2026)
        allCard(col);

        // ---- главное: YouTube без кода
        if (prefs.videoBlock()) freeVideoCard(col);

        // ---- Telegram на 2/5/10/15 минут без кода
        tgCard(col);
        igCard(col);

        // ---- ночью: всё открыть на 2 минуты без кода
        if (Guard.nightNow(prefs)) nightBreakCard(col);

        // ---- цвет на 2 минуты без кода
        if (prefs.grayscale() && Guard.canControlSystem(this)) colorCard(col);

        // ---- банк: одна кнопка, «Фокус» выключается на 10 минут
        bankHomeCard(col);

        // ---- «Семья»: время в приложениях, выкинуть, закрыть на время (30.12.2026)
        familyCard(col);

        // ---- временный доступ сейчас
        Map<String, Long> active = prefs.activeUnlocks();
        if (!active.isEmpty()) {
            LinearLayout card = section(col, "Сейчас открыто");
            activeUnlocksList(card, active);
        }

        // ---- четыре раздела
        String nightState = !prefs.nightMode() ? "Выключен" : Guard.nightNow(prefs) ? "Сейчас ночь" : Guard.nightRange(prefs);
        int rules = 0;
        for (String r : prefs.rules().values()) if (!"allow".equals(r)) rules++;
        LinearLayout r1 = Ui.row(this);
        tile(r1, R.drawable.ill_moon, 0xFFE0E7FF, "Ночь", nightState, Ui.ACCENT, () -> open(nightPage));
        tile(r1, R.drawable.ill_apps, 0xFFDCFCE7, "Приложения", rules == 0 ? "Нет правил" : rulesText(rules), Ui.GREEN, () -> open(appsPage));
        col.addView(r1, Ui.lp(this, MATCH, WRAP, 18));
        LinearLayout r2 = Ui.row(this);
        tile(r2, R.drawable.ill_unlock, 0xFFE0F2FE, "Открыть по коду", active.isEmpty() ? "Код жены" : "Открыто", 0xFF0369A1, () -> open(unlockPage));
        tile(r2, R.drawable.ill_key, 0xFFF1F5F9, "Ещё", "Банк, сообщения, ключ", Ui.SUB, () -> open(morePage));
        col.addView(r2, Ui.lp(this, MATCH, WRAP, 12));
        // ---- шаги настройки — внизу, чтобы главные кнопки были сверху
        if (!ok) {
            LinearLayout hero = Ui.row(this);
            hero.setPadding(dp(22), dp(22), dp(16), dp(22));
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFFF43F5E, 0xFFF59E0B});
            g.setCornerRadius(dp(28));
            hero.setBackground(g);
            hero.setElevation(dp(3));
            LinearLayout htxt = Ui.col(this);
            htxt.addView(Ui.text(this, "Настрой защиту", 24, 0xFFFFFFFF, true));
            htxt.addView(Ui.text(this, "Готово " + done + " из 4 шагов", 15, 0xE6FFFFFF, false), Ui.lp(this, WRAP, WRAP, 6));
            hero.addView(htxt, new LinearLayout.LayoutParams(0, WRAP, 1));
            hero.addView(Ui.image(this, R.drawable.ill_setup, 92));
            col.addView(hero);

            LinearLayout card = section(col, "Шаги настройки");
            step(card, R.drawable.ic_key, "Ключ Google Authenticator", "Коды для отключения будут только у жены", keyOn(), () -> open(keyPage));
            divider(card);
            step(card, R.drawable.ic_shield, "Защита приложений", "Специальные возможности → «Фокус — защита»", guardOn(), this::openGuardSettings);
            divider(card);
            step(card, R.drawable.ic_video_off, "Фильтр видео", "Закрывает видеосайты в любом браузере", filterOn(), this::startFilter);
            divider(card);
            step(card, R.drawable.ic_trash_guard, "Защита от удаления", "Без кода «Фокус» не удалить", adminOn(), this::requestAdmin);
        }
    }

    /** Ночью можно на 2 минуты открыть все приложения без кода (срочно ответить), потом ночь включится сама. */
    private void nightBreakCard(LinearLayout col) {
        long until = prefs.until("night");
        boolean on = until > System.currentTimeMillis();
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFF22C55E, 0xFF06B6D4} : new int[]{0xFF1E3A8A, 0xFF7C3AED});
        g.setCornerRadius(dp(22));
        row.setBackground(g);
        row.addView(Ui.glyph(this, R.drawable.ic_moon, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, on ? "Всё открыто" : "Открыть всё на 2 минуты", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(until) + ", потом снова ночь"
                : "Срочно ответить. Без кода, потом снова ночь", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!on) {
            TextView b = Ui.text(this, "Открыть", 15, 0xFF7C3AED, true);
            b.setPadding(dp(16), dp(10), dp(16), dp(10));
            float r = dp(18);
            b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
            b.setOnClickListener(v -> {
                prefs.setUntil("night", System.currentTimeMillis() + 2 * 60_000L);
                toast("Всё открыто до " + Guard.clock(prefs.until("night")));
                render();
            });
            row.addView(b);
        }
        else {
            TextView c = Ui.text(this, "Закрыть", 15, 0xFF059669, true);
            c.setPadding(dp(16), dp(10), dp(16), dp(10));
            float rc = dp(18);
            c.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            c.setOnClickListener(v -> {
                prefs.setUntil("night", 0);
                toast("Ночной режим снова включён");
                render();
            });
            row.addView(c);
        }
        col.addView(row, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Чёрно-белый экран можно снять на 2 минуты без кода, потом он включится сам. */
    private void colorCard(LinearLayout col) {
        long until = prefs.until("gray");
        boolean on = until > System.currentTimeMillis();
        LinearLayout card = Ui.col(this);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFF22C55E, 0xFF06B6D4} : new int[]{0xFF6366F1, 0xFFEC4899});
        g.setCornerRadius(dp(22));
        card.setBackground(g);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, R.drawable.ic_palette, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, on ? "Экран цветной" : "Цвет без кода", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(until) + ", потом снова чёрно-белый"
                : "На сколько минут? Потом снова чёрно-белый", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (on) {
            TextView c = Ui.text(this, "Закрыть", 15, 0xFF059669, true);
            c.setPadding(dp(16), dp(10), dp(16), dp(10));
            float rc = dp(18);
            c.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            c.setOnClickListener(v -> {
                prefs.setUntil("gray", 0);
                Guard.enforceGrayscale(this, prefs);
                toast("Снова чёрно-белый");
                render();
            });
            row.addView(c);
        }
        card.addView(row);
        if (!on) {
            // Маленькие кнопки подряд: 2, 5, 10, 15, 20 минут.
            LinearLayout chips = Ui.row(this);
            chips.setPadding(0, dp(12), 0, 0);
            for (int m : new int[]{2, 5, 10, 15, 20}) {
                final int min = m;
                TextView b = Ui.text(this, m + " мин", 14, 0xFF6366F1, true);
                b.setGravity(Gravity.CENTER);
                b.setPadding(0, dp(9), 0, dp(9));
                float r = dp(14);
                b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
                b.setOnClickListener(v -> {
                    prefs.setUntil("gray", System.currentTimeMillis() + min * 60_000L);
                    Guard.setPhoneGrayscale(this, false);
                    toast("Цвет до " + Guard.clock(prefs.until("gray")));
                    render();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
                if (m != 2) lp.leftMargin = dp(6);
                chips.addView(b, lp);
            }
            card.addView(chips);
        }
        col.addView(card, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Снять все блокировки на 5 минут без кода, сколько угодно раз. Потом всё закроется само. */
    private void allCard(LinearLayout col) {
        long until = prefs.until("all");
        boolean on = until > System.currentTimeMillis();
        LinearLayout card = Ui.row(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFF22C55E, 0xFF06B6D4} : new int[]{0xFF334155, 0xFF0F172A});
        g.setCornerRadius(dp(22));
        card.setBackground(g);
        card.addView(Ui.glyph(this, R.drawable.ic_layers, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, on ? "Все блокировки сняты" : "Снять всё на 5 минут", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(until) + ", потом всё закроется само"
                : "Без кода, сколько угодно раз", 13, 0xE6FFFFFF, false));
        card.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView b = Ui.text(this, on ? "Закрыть" : "Снять", 15, on ? 0xFF059669 : 0xFF0F172A, true);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        float rc = dp(18);
        b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
        b.setOnClickListener(v -> {
            if (on) {
                prefs.setUntil("all", 0);
                toast("Всё снова закрыто");
            } else {
                prefs.setUntil("all", System.currentTimeMillis() + 5 * 60_000L);
                if (Guard.canControlSystem(this)) Guard.setPhoneGrayscale(this, false);
                toast("Всё открыто до " + Guard.clock(prefs.until("all")));
            }
            Net.enforcePrivateDns(this);
            FocusWidget.updateAll(this);
            render();
        });
        card.addView(b);
        col.addView(card, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** «Семья»: чей это телефон и кнопка страницы семьи, где видно все устройства. */
    private void familyCard(LinearLayout col) {
        String url = Family.url(prefs);
        LinearLayout card = Ui.col(this);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF6366F1, 0xFFA855F7});
        g.setCornerRadius(dp(22));
        card.setBackground(g);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, R.drawable.ic_family, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, "Семья", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, url == null ? "Открой на этом телефоне ссылку страницы семьи и нажми «Этот телефон»"
                : "Телефон " + (Family.owner(prefs).equals("Диана") ? "Дианы" : "Коли") + " · сколько времени в приложениях, выкинуть, закрыть", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        card.addView(row);
        if (url != null) {
            LinearLayout chips = Ui.row(this);
            chips.setPadding(0, dp(12), 0, 0);
            String[][] opts = {{"Коля", "Мой (Коля)"}, {"Диана", "Дианы"}};
            for (String[] o : opts) {
                boolean sel = Family.owner(prefs).equals(o[0]);
                TextView c = Ui.text(this, o[1], 14, sel ? 0xFF4F46E5 : 0xFFFFFFFF, true);
                c.setGravity(Gravity.CENTER);
                c.setPadding(dp(12), dp(9), dp(12), dp(9));
                float rc = dp(16);
                c.setBackground(Ui.pressable(Ui.round(sel ? 0xFFFFFFFF : 0x33FFFFFF, rc), rc));
                c.setOnClickListener(v -> { prefs.putStr("fam_owner", o[0]); render(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
                lp.setMarginEnd(dp(8));
                chips.addView(c, lp);
            }
            TextView open = Ui.text(this, "Открыть", 14, 0xFF4F46E5, true);
            open.setGravity(Gravity.CENTER);
            open.setPadding(dp(14), dp(9), dp(14), dp(9));
            float rc = dp(16);
            open.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            open.setOnClickListener(v -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                    if (Lists.mainBrowser != null) i.setPackage(Lists.mainBrowser);
                    startActivity(i);
                } catch (Exception e) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); } catch (Exception ignored) { }
                }
            });
            chips.addView(open);
            card.addView(chips);
        }
        col.addView(card, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Telegram закрыт; открыть без кода на 2, 5, 10 или 15 минут, потом закроется сам. */
    private void tgCard(LinearLayout col) {
        long until = prefs.until("tg");
        boolean on = until > System.currentTimeMillis();
        LinearLayout card = Ui.col(this);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFF22C55E, 0xFF06B6D4} : new int[]{0xFF0EA5E9, 0xFF2563EB});
        g.setCornerRadius(dp(22));
        card.setBackground(g);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, R.drawable.ic_send, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, on ? "Telegram открыт" : "Telegram", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(until) + ", потом закроется сам"
                : "На сколько минут? Без кода", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (on) {
            TextView c = Ui.text(this, "Закрыть", 15, 0xFF059669, true);
            c.setPadding(dp(16), dp(10), dp(16), dp(10));
            float rc = dp(18);
            c.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            c.setOnClickListener(v -> {
                prefs.setUntil("tg", 0);
                toast("Telegram снова закрыт");
                render();
            });
            row.addView(c);
        }
        card.addView(row);
        if (!on) {
            LinearLayout chips = Ui.row(this);
            chips.setPadding(0, dp(12), 0, 0);
            for (int m : new int[]{2, 5, 10, 15}) {
                final int min = m;
                TextView b = Ui.text(this, m + " мин", 14, 0xFF2563EB, true);
                b.setGravity(Gravity.CENTER);
                b.setPadding(0, dp(9), 0, dp(9));
                float r = dp(14);
                b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
                b.setOnClickListener(v -> {
                    prefs.setUntil("tg", System.currentTimeMillis() + min * 60_000L);
                    toast("Telegram открыт до " + Guard.clock(prefs.until("tg")));
                    Intent li = null;
                    for (String p : new String[]{"org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"}) {
                        li = getPackageManager().getLaunchIntentForPackage(p);
                        if (li != null) break;
                    }
                    if (li != null) {
                        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { startActivity(li); } catch (Exception ignored) { }
                    }
                    render();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
                if (m != 2) lp.leftMargin = dp(6);
                chips.addView(b, lp);
            }
            card.addView(chips);
        }
        col.addView(card, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Instagram закрыт; открыть без кода на 2, 3, 15 или 30 минут, потом закроется сам (фильтр переключается на профиль с Instagram). */
    private void igCard(LinearLayout col) {
        long until = prefs.until("ig");
        boolean on = until > System.currentTimeMillis();
        LinearLayout card = Ui.col(this);
        card.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFF22C55E, 0xFF06B6D4} : new int[]{0xFFF43F5E, 0xFF8B5CF6});
        g.setCornerRadius(dp(22));
        card.setBackground(g);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, R.drawable.ic_camera, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, on ? "Instagram открыт" : "Instagram", 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(until) + ", потом закроется сам"
                : "На сколько минут? Без кода", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (on) {
            TextView c = Ui.text(this, "Закрыть", 15, 0xFF059669, true);
            c.setPadding(dp(16), dp(10), dp(16), dp(10));
            float rc = dp(18);
            c.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            c.setOnClickListener(v -> {
                prefs.setUntil("ig", 0);
                Net.enforcePrivateDns(this);
                toast("Instagram снова закрыт");
                render();
            });
            row.addView(c);
        }
        card.addView(row);
        if (!on) {
            LinearLayout chips = Ui.row(this);
            chips.setPadding(0, dp(12), 0, 0);
            for (int m : new int[]{2, 3, 15, 30}) {
                final int min = m;
                TextView b = Ui.text(this, m + " мин", 14, 0xFFDB2777, true);
                b.setGravity(Gravity.CENTER);
                b.setPadding(0, dp(9), 0, dp(9));
                float r = dp(14);
                b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
                b.setOnClickListener(v -> {
                    prefs.setUntil("ig", System.currentTimeMillis() + min * 60_000L);
                    Net.enforcePrivateDns(this);
                    toast("Instagram открыт до " + Guard.clock(prefs.until("ig")));
                    Intent li = null;
                    for (String p : new String[]{"com.instagram.android", "com.instagram.lite"}) {
                        li = getPackageManager().getLaunchIntentForPackage(p);
                        if (li != null) break;
                    }
                    if (li != null) {
                        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { startActivity(li); } catch (Exception ignored) { }
                    }
                    render();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
                if (m != 2) lp.leftMargin = dp(6);
                chips.addView(b, lp);
            }
            card.addView(chips);
        }
        col.addView(card, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Всё редкое — на одной странице «Ещё». */
    private void morePage() {
        LinearLayout col = page("Ещё");
        LinearLayout card = section(col, "Настройки");
        boolean vf = Guard.videoFilterActive(prefs);
        navRow(card, R.drawable.ic_video_off, 0xFFE11D48, "Видео", vf ? "Заблокировано" : prefs.videoBlock() ? "Открыто временно" : "Выключено", () -> open(videoPage));
        divider(card);
        navRow(card, R.drawable.ic_contrast, 0xFF475569, "Чёрно-белый экран", prefs.grayscale() ? "Включён" : "Выключен", () -> open(grayPage));
        divider(card);
        navRow(card, R.drawable.ic_key, 0xFFD97706, "Ключ Google Authenticator", keyOn() ? "Настроен" : "Не настроен", () -> open(keyPage));

        bankCard(col);
        inboxCard(col);

        TextView foot = Ui.text(this, "Ужесточить можно всегда. Ослабить — только по коду жены или кнопкой «YouTube 10 минут».",
                13, Ui.SUB, false);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(dp(16), 0, dp(16), 0);
        col.addView(foot, Ui.lp(this, MATCH, WRAP, 22));
        TextView diag = Ui.text(this, Net.dnsStatus(this), 11, Ui.SUB, false);
        diag.setGravity(Gravity.CENTER);
        diag.setAlpha(0.7f);
        col.addView(diag, Ui.lp(this, MATCH, WRAP, 10));
    }

    private void navRow(LinearLayout card, int ic, int color, String title, String sub, Runnable click) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, ic, color, 42));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, title, 16, Ui.INK, true));
        txt.addView(Ui.text(this, sub, 13, Ui.SUB, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        row.addView(Ui.text(this, "›", 24, Ui.SUB, false));
        row.setPadding(0, dp(8), 0, dp(8));
        Ui.clickable(row, 12, click);
        card.addView(row);
    }

    /** Видео без кода: 5 раз в день по 10 минут. Яркая карточка на главном экране и в «Доступе». */
    private void freeVideoCard(LinearLayout col) {
        int left = prefs.freeLeft();
        long until = prefs.until("video");
        boolean open = until > System.currentTimeMillis();

        LinearLayout card = Ui.col(this);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        int[] colors = open ? new int[]{0xFF10B981, 0xFF0EA5E9}
                : left == 0 ? new int[]{0xFF94A3B8, 0xFF64748B}
                : new int[]{0xFFFF0050, 0xFFFF7A00};
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        g.setCornerRadius(dp(28));
        card.setBackground(g);
        card.setElevation(dp(4));

        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView art = Ui.image(this, R.drawable.ill_play, 68);
        top.addView(art);
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(14), 0, 0, 0);
        txt.addView(Ui.text(this, open ? "YouTube открыт" : "YouTube " + Prefs.FREE_MINUTES + " минут", 22, 0xFFFFFFFF, true));
        String sub = open ? "до " + Guard.clock(until) + ", потом закроется сам"
                : left == 0 ? "На сегодня всё. Завтра снова " + Prefs.FREE_TIMES + " раз"
                : "Осталось " + left + " из " + Prefs.FREE_TIMES + " сегодня · без кода";
        txt.addView(Ui.text(this, sub, 14, 0xE6FFFFFF, false), Ui.lp(this, WRAP, WRAP, 2));
        top.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1f));
        card.addView(top);

        // Точки: сколько раз осталось сегодня.
        LinearLayout dots = Ui.row(this);
        dots.setPadding(0, dp(12), 0, 0);
        for (int k = 0; k < Prefs.FREE_TIMES; k++) {
            View d = new View(this);
            d.setBackground(Ui.round(k < left ? 0xFFFFFFFF : 0x55FFFFFF, dp(5)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(26), dp(8));
            lp.rightMargin = dp(6);
            dots.addView(d, lp);
        }
        card.addView(dots);

        if (!open && left > 0) {
            TextView btn = Ui.text(this, "Смотреть " + Prefs.FREE_MINUTES + " минут", 18, colors[0], true);
            btn.setGravity(Gravity.CENTER);
            android.graphics.drawable.Drawable pl = getDrawable(R.drawable.ic_play).mutate();
            pl.setTint(colors[0]);
            pl.setBounds(0, 0, dp(22), dp(22));
            btn.setCompoundDrawablesRelative(pl, null, null, null);
            btn.setCompoundDrawablePadding(dp(8));
            btn.setPadding(dp(20), dp(16), dp(20), dp(16));
            float r = dp(22);
            btn.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
            card.addView(btn, Ui.lp(this, MATCH, WRAP, 14));
            btn.setOnClickListener(v -> {
                if (prefs.freeLeft() == 0 || prefs.until("video") > System.currentTimeMillis()) return;
                prefs.useFree();
                prefs.setUntil("video", System.currentTimeMillis() + Prefs.FREE_MINUTES * 60_000L);
                Net.enforcePrivateDns(this);
                toast(Guard.canControlSystem(this) ? "YouTube открыт до " + Guard.clock(prefs.until("video"))
                        : "Открыто до " + Guard.clock(prefs.until("video")) + ". Выключи «Частный DNS», чтобы видео заработало");
                render();
            });
        }

        if (open) {
            TextView close = Ui.text(this, "Закрыть обратно", 17, 0xFF059669, true);
            close.setGravity(Gravity.CENTER);
            close.setPadding(dp(20), dp(14), dp(20), dp(14));
            float rc = dp(22);
            close.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, rc), rc));
            card.addView(close, Ui.lp(this, MATCH, WRAP, 14));
            close.setOnClickListener(v -> {
                prefs.setUntil("video", 0);
                Net.enforcePrivateDns(this);
                toast("Видео снова закрыто");
                render();
            });
        }

        col.addView(card, Ui.lp(this, MATCH, WRAP, 16));
        art.setScaleX(0.85f);
        art.setScaleY(0.85f);
        art.animate().scaleX(1f).scaleY(1f).setDuration(350).start();
    }

    // ================================================================== сообщения

    private void inboxCard(LinearLayout col) {
        LinearLayout card = section(col, "Сообщения");
        LinearLayout row = Ui.row(this);
        row.addView(Ui.image(this, R.drawable.ill_chat, 52));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        boolean on = Inbox.enabled(this);
        int unread = on ? Inbox.unreadTotal(this) : 0;
        txt.addView(Ui.text(this, !on ? "Все мессенджеры в одном месте" : unread > 0
                ? InboxActivity.unreadText(unread) : "Всё прочитано", 16, Ui.INK, true));
        txt.addView(Ui.text(this, "Telegram, WhatsApp, Viber и VK — читать и отвечать без лент и видео", 13, Ui.SUB, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView b = Ui.button(this, on ? "Открыть" : "Включить", Ui.BTN_PRIMARY);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setOnClickListener(v -> startActivity(new Intent(this, InboxActivity.class)));
        row.addView(b);
        Ui.clickable(row, 16, () -> startActivity(new Intent(this, InboxActivity.class)));
        card.addView(row);
    }

    // ================================================================== банк

    private void bankCard(LinearLayout col) {
        LinearLayout card = section(col, "Банк");
        String pkg = prefs.bankApp();
        boolean active = Guard.temp(prefs, "bank");
        LinearLayout row = Ui.row(this);
        if (pkg != null) {
            ImageView ic = new ImageView(this);
            ic.setImageDrawable(AppRepository.icon(this, pkg));
            row.addView(ic, new LinearLayout.LayoutParams(dp(44), dp(44)));
        } else {
            row.addView(Ui.image(this, R.drawable.ill_unlock, 44));
        }
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, pkg != null ? AppRepository.label(this, pkg) : "Приложение банка", 16, Ui.INK, true));
        txt.addView(Ui.text(this, active ? "Защита выключена до " + Guard.clock(prefs.until("bank"))
                : "«Фокус» и VPN выключатся на 10 минут, чтобы банк заработал. Потом всё включится само.", 13,
                active ? Ui.AMBER : Ui.SUB, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView open = Ui.button(this, pkg == null ? "Выбрать" : "Открыть", Ui.BTN_PRIMARY);
        open.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        open.setPadding(dp(14), dp(8), dp(14), dp(8));
        open.setOnClickListener(v -> openBank());
        row.addView(open);
        card.addView(row);
        if (pkg != null) {
            TextView change = Ui.text(this, "Сменить приложение банка", 14, Ui.ACCENT, true);
            change.setPadding(0, dp(12), 0, 0);
            change.setOnClickListener(v -> pickBank());
            card.addView(change);
        }
    }

    /** Банк на главном экране: «Открыть» выключает «Фокус» на 10 минут, «Включить защиту» — сразу обратно. */
    private void bankHomeCard(LinearLayout col) {
        boolean on = Guard.temp(prefs, "bank");
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(14), dp(14));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                on ? new int[]{0xFFF59E0B, 0xFFEF4444} : new int[]{0xFF0F766E, 0xFF0369A1});
        g.setCornerRadius(dp(22));
        row.setBackground(g);
        row.addView(Ui.glyph(this, R.drawable.ic_bank, 0xFFFFFFFF, 46));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        String name = prefs.bankApp() != null ? AppRepository.label(this, prefs.bankApp()) : "Банк";
        txt.addView(Ui.text(this, on ? "Защита выключена" : name, 17, 0xFFFFFFFF, true));
        txt.addView(Ui.text(this, on ? "до " + Guard.clock(prefs.until("bank")) + ", потом включится сама"
                : "Открыть банк: «Фокус» выключится на 10 минут", 13, 0xE6FFFFFF, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView b = Ui.text(this, on ? "Включить защиту" : "Открыть", 15, on ? 0xFFB45309 : 0xFF0369A1, true);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        float r = dp(18);
        b.setBackground(Ui.pressable(Ui.round(0xFFFFFFFF, r), r));
        b.setOnClickListener(v -> {
            if (Guard.temp(prefs, "bank")) {
                prefs.setUntil("bank", 0);
                Net.ensureAccessibility(this);
                Net.enforcePrivateDns(this);
                toast("Защита снова включена");
                FocusWidget.updateAll(this);
                render();
            } else {
                openBank();
            }
        });
        row.addView(b);
        col.addView(row, Ui.lp(this, MATCH, WRAP, 12));
    }

    /** Ищет приложение банка среди установленных (maib — Moldova Agroindbank). */
    private String findBankApp() {
        for (AppEntry a : AppRepository.load(this)) {
            String s = (a.label + " " + a.pkg).toLowerCase(java.util.Locale.ROOT);
            if (s.contains("maib") || s.contains("agroind")) return a.pkg;
        }
        return null;
    }

    private void pickBank() {
        appPicker("Какое приложение — банк?", a -> {
            prefs.setBankApp(a.pkg);
            FilterVpn.restart(this); // новый банк сразу идёт мимо VPN
            render();
        });
    }

    private void openBank() {
        String pkg = prefs.bankApp();
        if (pkg == null) {
            pkg = findBankApp();
            if (pkg != null) {
                prefs.setBankApp(pkg);
                FilterVpn.restart(this);
            }
        }
        if (pkg == null) {
            pickBank();
            return;
        }
        final String bankPkg = pkg;
        boolean auto = Guard.canControlSystem(this);
        Runnable go = () -> {
            prefs.setUntil("bank", System.currentTimeMillis() + 10 * 60_000L);
            GuardService.pauseForBank();
            FilterVpn.bankPause(this);
            FocusWidget.updateAll(this);
            toast(auto ? "Защита выключена на 10 минут" : "Защита выключена. После банка включи её на главном экране «Фокуса»");
            Intent li = getPackageManager().getLaunchIntentForPackage(bankPkg);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                handler.postDelayed(() -> {
                    try {
                        startActivity(li);
                    } catch (Exception ignored) {}
                }, 800);
            }
        };
        // Без разрешения с компьютера «Фокус» не сможет включить защиту сам — тогда только по коду.
        if (auto) go.run();
        else requireCode("Выключить защиту, чтобы открыть банк.", go);
    }

    private String rulesText(int n) {
        int m10 = n % 10, m100 = n % 100;
        String w = (m10 == 1 && m100 != 11) ? "правило" : (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) ? "правила" : "правил";
        return n + " " + w;
    }

    private String summary() {
        List<String> parts = new ArrayList<>();
        parts.add(Guard.videoFilterActive(prefs) ? "Видео закрыто" : "Видео открыто");
        if (prefs.nightMode()) parts.add("ночь " + Guard.nightRange(prefs));
        if (prefs.grayscale()) parts.add("ч/б экран");
        return String.join(" · ", parts);
    }

    private void step(LinearLayout card, int ic, String title, String sub, boolean done, Runnable action) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, done ? R.drawable.ic_check : ic, done ? 0xFF16A34A : Ui.ACCENT, 42));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, title, 16, done ? Ui.SUB : Ui.INK, true));
        txt.addView(Ui.text(this, sub, 13, Ui.SUB, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!done) {
            TextView b = Ui.button(this, "Сделать", Ui.BTN_PRIMARY);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setPadding(dp(14), dp(8), dp(14), dp(8));
            b.setOnClickListener(v -> action.run());
            row.addView(b);
        }
        card.addView(row);
    }

    private void tile(LinearLayout row, int ill, int soft, String title, String state, int stateColor, Runnable click) {
        LinearLayout t = Ui.col(this);
        t.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{soft, 0xFFFFFFFF});
        g.setCornerRadius(dp(24));
        t.setBackground(g);
        t.setElevation(dp(1));
        t.addView(Ui.image(this, ill, 64));
        t.addView(Ui.text(this, title, 17, Ui.INK, true), Ui.lp(this, WRAP, WRAP, 10));
        TextView s = Ui.text(this, state, 14, stateColor, false);
        s.setSingleLine(true);
        t.addView(s, Ui.lp(this, WRAP, WRAP, 2));
        Ui.clickable(t, 24, click);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, WRAP, 1);
        p.leftMargin = row.getChildCount() == 0 ? 0 : dp(6);
        p.rightMargin = row.getChildCount() == 0 ? dp(6) : 0;
        row.addView(t, p);
    }

    private void activeUnlocksList(LinearLayout card, Map<String, Long> active) {
        boolean first = true;
        for (Map.Entry<String, Long> e : active.entrySet()) {
            if (!first) divider(card);
            first = false;
            String scope = e.getKey();
            String name = "all".equals(scope) ? "Всё" : "video".equals(scope) ? "Видео" : "bank".equals(scope) ? "Режим банка"
                    : "gray".equals(scope) ? "Цветной экран" : "tg".equals(scope) ? "Telegram" : "ig".equals(scope) ? "Instagram" : "night".equals(scope) ? "Ночной режим выключен"
                    : scope.startsWith("app:") ? AppRepository.label(this, scope.substring(4)) : scope;
            int ic = "all".equals(scope) ? R.drawable.ic_layers : "video".equals(scope) ? R.drawable.ic_play : "bank".equals(scope) ? R.drawable.ic_bank
                    : "gray".equals(scope) ? R.drawable.ic_palette : "tg".equals(scope) ? R.drawable.ic_send : "ig".equals(scope) ? R.drawable.ic_camera : "night".equals(scope) ? R.drawable.ic_moon : R.drawable.ic_phone;
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(Ui.glyph(this, ic, 0xFFD97706, 40));
            LinearLayout txt = Ui.col(this);
            txt.setPadding(dp(12), 0, dp(8), 0);
            txt.addView(Ui.text(this, name, 16, Ui.INK, true));
            txt.addView(Ui.text(this, "до " + Guard.clock(e.getValue()), 14, Ui.AMBER, false));
            row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
            TextView b = Ui.button(this, "Закрыть", Ui.BTN_SOFT);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setPadding(dp(14), dp(8), dp(14), dp(8));
            b.setOnClickListener(v -> {
                prefs.setUntil(scope, 0);
                render();
            });
            row.addView(b);
            card.addView(row);
        }
    }

    // ================================================================== видео

    private void videoPage() {
        LinearLayout col = page("Видео");
        boolean vf = Guard.videoFilterActive(prefs);
        hero(col, R.drawable.ill_video_off, 0xFFFFE4E6,
                vf ? "Видео заблокировано" : prefs.videoBlock() ? "Видео открыто временно" : "Видео не блокируется",
                "YouTube, TikTok, VK Видео, Rutube, Netflix, Кинопоиск, Twitch и другие — в любом браузере и приложении.");

        LinearLayout card = section(col, null);
        // Насовсем не выключается: по коду видео открывается на 30 минут, потом блок вернётся сам.
        if (!prefs.videoBlock()) prefs.setVideoBlock(true);
        toggleRow(card, R.drawable.ic_video_off, 0xFFE11D48, "Блокировать всё видео", "Выключить можно только на 30 минут по коду, потом включится само.", vf, () -> {
            if (Guard.videoFilterActive(prefs)) {
                requireCode("Открыть видео на 30 минут.", () -> {
                    prefs.setUntil("video", System.currentTimeMillis() + 30 * 60_000L);
                    Net.enforcePrivateDns(this);
                    render();
                });
            } else {
                prefs.setUntil("video", 0);
                Net.enforcePrivateDns(this);
                render();
            }
        });
        divider(card);
        toggleRow(card, R.drawable.ic_music, 0xFF0F766E, "Видео внутри Notion", "Сейчас фильтр NextDNS закрывает YouTube и в Notion: песни играют во время открытого доступа.",
                prefs.notionVideo(), () -> {
                    if (!prefs.notionVideo()) {
                        requireCode("Разрешить видео внутри Notion.", () -> {
                            prefs.setNotionVideo(true);
                            FilterVpn.restart(this);
                            render();
                        });
                    } else {
                        prefs.setNotionVideo(false);
                        FilterVpn.restart(this);
                        render();
                    }
                });

        LinearLayout st = section(col, "Как работает");
        statusRow(st, R.drawable.ic_globe, "Фильтр NextDNS", filterOn(), "Видеосайты закрыты во всём телефоне", "«Частный DNS» не включён — браузеры закрыты", this::startFilter);
        divider(st);
        statusRow(st, R.drawable.ic_search, "Проверка адресной строки", guardOn(), "Видео закрывается в любом браузере", "Нужна защита в «Специальных возможностях»", this::openGuardSettings);

        LinearLayout what = section(col, "Что закрыто");
        what.addView(bullet("Видеосайты в любом браузере: Chrome, Яндекс, Samsung, Firefox, Edge…"));
        what.addView(bullet("Приложения YouTube, TikTok, VK, Instagram, Rutube, Кинопоиск, видеоплееры"));
        what.addView(bullet("Браузеры со встроенным VPN (Opera, Tor, UC…) и VPN-приложения"));
        what.addView(bullet("Обходы: «защищённый DNS», зеркала YouTube, скачивалки видео"));
        what.addView(bullet("Telegram открыт: сами сообщения и видео в нём не блокируются"));

        List<AppEntry> found = new ArrayList<>();
        for (AppEntry a : apps) if (Lists.isVideoApp(a.pkg) || Lists.isBypassApp(a.pkg)) found.add(a);
        if (!found.isEmpty()) {
            LinearLayout list = section(col, "Закрыто на этом телефоне");
            for (int i = 0; i < found.size(); i++) {
                if (i > 0) divider(list);
                AppEntry a = found.get(i);
                LinearLayout row = Ui.row(this);
                ImageView ic = new ImageView(this);
                ic.setImageDrawable(AppRepository.icon(this, a));
                row.addView(ic, new LinearLayout.LayoutParams(dp(36), dp(36)));
                TextView l = Ui.text(this, a.label, 16, Ui.INK, false);
                l.setPadding(dp(12), 0, 0, 0);
                row.addView(l, new LinearLayout.LayoutParams(0, WRAP, 1));
                row.addView(Ui.chip(this, vf ? "закрыто" : "открыто", vf ? Ui.RED : Ui.AMBER, vf ? Ui.RED_SOFT : Ui.AMBER_SOFT));
                list.addView(row);
            }
        }
    }

    // ================================================================== приложения

    private void appsPage() {
        LinearLayout col = page("Приложения");
        hero(col, R.drawable.ill_apps, 0xFFDCFCE7, "Правила для приложений",
                "Пауза перед открытием, лимит в день, расписание или полный запрет — для любого приложения.");
        EditText search = new EditText(this);
        search.setHint("Поиск приложения");
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        search.setBackground(Ui.round(0xFFFFFFFF, dp(18)));
        search.setPadding(dp(16), dp(14), dp(16), dp(14));
        col.addView(search, Ui.lp(this, MATCH, WRAP, 14));
        LinearLayout list = Ui.card(this);
        list.setPadding(dp(12), dp(8), dp(12), dp(8));
        col.addView(list, Ui.lp(this, MATCH, WRAP, 12));
        Runnable fill = () -> fillApps(list, search.getText().toString());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { fill.run(); }
        });
        fill.run();
    }

    private void fillApps(LinearLayout list, String query) {
        list.removeAllViews();
        String q = query.trim().toLowerCase(Locale.ROOT);
        // сначала приложения с правилами, потом остальные
        List<AppEntry> withRule = new ArrayList<>(), rest = new ArrayList<>();
        for (AppEntry a : apps) {
            if (!q.isEmpty() && !a.label.toLowerCase(Locale.ROOT).contains(q)) continue;
            boolean has = !"allow".equals(prefs.rule(a.pkg)) || Lists.isVideoApp(a.pkg) || Lists.isBypassApp(a.pkg);
            (has ? withRule : rest).add(a);
        }
        withRule.addAll(rest);
        for (AppEntry a : withRule) {
            LinearLayout row = Ui.row(this);
            row.setPadding(dp(6), dp(10), dp(6), dp(10));
            ImageView ic = new ImageView(this);
            ic.setImageDrawable(AppRepository.icon(this, a));
            row.addView(ic, new LinearLayout.LayoutParams(dp(42), dp(42)));
            TextView l = Ui.text(this, a.label, 16, Ui.INK, false);
            l.setPadding(dp(14), 0, dp(8), 0);
            l.setSingleLine(true);
            row.addView(l, new LinearLayout.LayoutParams(0, WRAP, 1));
            if (prefs.videoBlock() && (Lists.isVideoApp(a.pkg) || Lists.isBypassApp(a.pkg))) {
                row.addView(Ui.chip(this, "Видео — закрыто", Ui.RED, Ui.RED_SOFT));
            } else {
                Rule r = Rule.parse(prefs.rule(a.pkg));
                row.addView(Ui.chip(this, r.type == Rule.ALLOW ? "—" : r.describe(), r.color(), r.soft()));
            }
            Ui.clickable(row, 16, () -> ruleSheet(a));
            list.addView(row);
        }
        if (withRule.isEmpty()) {
            TextView none = Ui.text(this, "Ничего не найдено", 15, Ui.SUB, false);
            none.setPadding(dp(8), dp(12), dp(8), dp(12));
            list.addView(none);
        }
    }

    private void ruleSheet(AppEntry a) {
        Rule old = Rule.parse(prefs.rule(a.pkg));
        final int[] type = {old.type};
        final int[] pause = {old.type == Rule.PAUSE ? old.a : 20};
        final int[] limit = {old.type == Rule.LIMIT ? old.a : 15};
        final int[] from = {old.type == Rule.SCHED ? old.a : 9 * 60};
        final int[] to = {old.type == Rule.SCHED ? old.b : 18 * 60};

        LinearLayout c = Ui.col(this);
        LinearLayout head = Ui.row(this);
        ImageView ic = new ImageView(this);
        ic.setImageDrawable(AppRepository.icon(this, a));
        head.addView(ic, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout ht = Ui.col(this);
        ht.setPadding(dp(14), 0, 0, 0);
        ht.addView(Ui.text(this, a.label, 21, Ui.INK, true));
        long used = prefs.usedToday(a.pkg) / 60_000;
        ht.addView(Ui.text(this, "Сегодня: " + used + " мин", 14, Ui.SUB, false));
        head.addView(ht, new LinearLayout.LayoutParams(0, WRAP, 1));
        c.addView(head);

        if (prefs.videoBlock() && (Lists.isVideoApp(a.pkg) || Lists.isBypassApp(a.pkg))) {
            TextView v = Ui.text(this, "Это видеоприложение: пока включён блок видео, оно закрыто при любом правиле.", 14, Ui.RED, false);
            v.setBackground(Ui.round(Ui.RED_SOFT, dp(14)));
            v.setPadding(dp(12), dp(10), dp(12), dp(10));
            c.addView(v, Ui.lp(this, MATCH, WRAP, 12));
        }

        LinearLayout opts = Ui.col(this);
        c.addView(opts, Ui.lp(this, MATCH, WRAP, 12));
        TextView save = Ui.button(this, "Сохранить", Ui.BTN_PRIMARY);
        c.addView(save, Ui.lp(this, MATCH, WRAP, 14));

        Runnable[] draw = new Runnable[1];
        draw[0] = () -> {
            opts.removeAllViews();
            int[][] items = {{Rule.ALLOW}, {Rule.PAUSE}, {Rule.LIMIT}, {Rule.SCHED}, {Rule.BLOCK}};
            for (int[] it : items) {
                int t = it[0];
                Rule sample = new Rule(t, t == Rule.PAUSE ? pause[0] : limit[0], 0);
                String title, sub;
                switch (t) {
                    case Rule.PAUSE: title = "Пауза перед открытием"; sub = "Экран ожидания, потом можно открыть"; break;
                    case Rule.LIMIT: title = "Лимит в день"; sub = "Потом закрыто до завтра"; break;
                    case Rule.SCHED: title = "Расписание"; sub = "Закрыто в выбранные часы"; break;
                    case Rule.BLOCK: title = "Заблокировать"; sub = "Не открывается совсем"; break;
                    default: title = "Без ограничений"; sub = "Открывается как обычно"; break;
                }
                boolean sel = type[0] == t;
                LinearLayout o = Ui.col(this);
                o.setPadding(dp(14), dp(12), dp(14), dp(12));
                GradientDrawable bg = Ui.round(sel ? sample.soft() : 0xFFFFFFFF, dp(18));
                bg.setStroke(dp(sel ? 2 : 1), sel ? sample.color() : Ui.LINE);
                o.setBackground(bg);
                LinearLayout r = Ui.row(this);
                r.addView(Ui.image(this, sample.illustration(), 40));
                LinearLayout tx = Ui.col(this);
                tx.setPadding(dp(12), 0, 0, 0);
                tx.addView(Ui.text(this, title, 16, Ui.INK, true));
                tx.addView(Ui.text(this, sub, 13, Ui.SUB, false));
                r.addView(tx, new LinearLayout.LayoutParams(0, WRAP, 1));
                o.addView(r);
                if (sel && t == Rule.PAUSE) o.addView(stepper(pause, 5, 5, 300, " сек", draw[0]), Ui.lp(this, MATCH, WRAP, 10));
                if (sel && t == Rule.LIMIT) o.addView(stepper(limit, 5, 5, 600, " мин", draw[0]), Ui.lp(this, MATCH, WRAP, 10));
                if (sel && t == Rule.SCHED) {
                    LinearLayout times = Ui.row(this);
                    TextView f = Ui.button(this, "с " + Guard.hhmm(from[0]), Ui.BTN_WHITE);
                    TextView e = Ui.button(this, "до " + Guard.hhmm(to[0]), Ui.BTN_WHITE);
                    f.setOnClickListener(v -> pickTime(from[0], m -> { from[0] = m; draw[0].run(); }));
                    e.setOnClickListener(v -> pickTime(to[0], m -> { to[0] = m; draw[0].run(); }));
                    times.addView(f, Ui.weight(this, 0));
                    View gap = new View(this);
                    times.addView(gap, new LinearLayout.LayoutParams(dp(10), 1));
                    times.addView(e, Ui.weight(this, 0));
                    o.addView(times, Ui.lp(this, MATCH, WRAP, 10));
                }
                o.setOnClickListener(v -> {
                    if (type[0] != t) {
                        type[0] = t;
                        draw[0].run();
                    }
                });
                opts.addView(o, Ui.lp(this, MATCH, WRAP, 8));
            }
        };
        draw[0].run();
        Dialog d = Ui.sheet(this, c);
        save.setOnClickListener(v -> {
            int t = type[0];
            Rule now = new Rule(t, t == Rule.PAUSE ? pause[0] : t == Rule.LIMIT ? limit[0] : t == Rule.SCHED ? from[0] : 0,
                    t == Rule.SCHED ? to[0] : 0);
            Runnable apply = () -> {
                prefs.setRule(a.pkg, now.encode());
                d.dismiss();
                render();
            };
            if (Rule.notLooser(old, now)) apply.run();
            else requireCode("Ослабить правило для «" + a.label + "».", apply);
        });
    }

    private View stepper(int[] value, int step, int min, int max, String unit, Runnable changed) {
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER);
        TextView minus = Ui.button(this, "−", Ui.BTN_WHITE);
        TextView plus = Ui.button(this, "+", Ui.BTN_WHITE);
        TextView v = Ui.text(this, value[0] + unit, 20, Ui.INK, true);
        v.setGravity(Gravity.CENTER);
        minus.setOnClickListener(x -> {
            value[0] = Math.max(min, value[0] - step);
            changed.run();
        });
        plus.setOnClickListener(x -> {
            value[0] = Math.min(max, value[0] + step);
            changed.run();
        });
        r.addView(minus, new LinearLayout.LayoutParams(dp(56), WRAP));
        r.addView(v, new LinearLayout.LayoutParams(0, WRAP, 1));
        r.addView(plus, new LinearLayout.LayoutParams(dp(56), WRAP));
        return r;
    }

    private void pickTime(int minutes, Consumer<Integer> done) {
        new TimePickerDialog(this, (tp, h, m) -> done.accept(h * 60 + m), minutes / 60, minutes % 60, true).show();
    }

    private void appPicker(String title, Consumer<AppEntry> picked) {
        LinearLayout c = Ui.col(this);
        c.addView(Ui.text(this, title, 20, Ui.INK, true));
        EditText search = new EditText(this);
        search.setHint("Поиск");
        search.setSingleLine(true);
        search.setBackground(Ui.round(0xFFFFFFFF, dp(16)));
        search.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.addView(search, Ui.lp(this, MATCH, WRAP, 10));
        LinearLayout list = Ui.col(this);
        c.addView(list, Ui.lp(this, MATCH, WRAP, 8));
        Dialog d = Ui.sheet(this, c);
        Runnable fill = () -> {
            list.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            int shown = 0;
            for (AppEntry a : apps) {
                if (!q.isEmpty() && !a.label.toLowerCase(Locale.ROOT).contains(q)) continue;
                if (shown++ > 80) break;
                LinearLayout row = Ui.row(this);
                row.setPadding(dp(6), dp(8), dp(6), dp(8));
                ImageView ic = new ImageView(this);
                ic.setImageDrawable(AppRepository.icon(this, a));
                row.addView(ic, new LinearLayout.LayoutParams(dp(36), dp(36)));
                TextView l = Ui.text(this, a.label, 16, Ui.INK, false);
                l.setPadding(dp(12), 0, 0, 0);
                row.addView(l);
                Ui.clickable(row, 14, () -> {
                    d.dismiss();
                    picked.accept(a);
                });
                list.addView(row);
            }
        };
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c2) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c2) {}
            @Override public void afterTextChanged(Editable s) { fill.run(); }
        });
        fill.run();
    }

    // ================================================================== ночь

    private void nightPage() {
        LinearLayout col = page("Ночной режим");
        boolean now = Guard.nightNow(prefs);
        hero(col, R.drawable.ill_moon, 0xFFE0E7FF,
                prefs.nightMode() ? "Ночь " + Guard.nightRange(prefs) : "Ночной режим выключен",
                now ? "Сейчас ночь: соцсети, магазины и игры закрыты, остальное работает."
                        : "Ночью закрыты соцсети, магазины, игры и видео. Всё остальное работает.");

        LinearLayout card = section(col, null);
        toggleRow(card, R.drawable.ic_moon, Ui.ACCENT, "Ночной режим", "Включить — сразу. Выключить — по коду.", prefs.nightMode(), () -> {
            if (prefs.nightMode()) {
                requireCode("Выключить ночной режим.", () -> {
                    prefs.setNightMode(false);
                    render();
                });
            } else {
                prefs.setNightMode(true);
                render();
            }
        });
        divider(card);
        LinearLayout hours = Ui.row(this);
        LinearLayout ht = Ui.col(this);
        ht.addView(Ui.text(this, "Часы", 17, Ui.INK, true));
        ht.addView(Ui.text(this, "С " + Guard.hhmm(prefs.nightStart()) + " до " + Guard.hhmm(prefs.nightEnd()), 14, Ui.SUB, false));
        hours.addView(ht, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView change = Ui.button(this, "Изменить", Ui.BTN_SOFT);
        change.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        change.setPadding(dp(14), dp(8), dp(14), dp(8));
        change.setOnClickListener(v -> requireCode("Изменить часы ночного режима.", () ->
                pickTime(prefs.nightStart(), s -> {
                    toast("Теперь — когда ночь заканчивается");
                    pickTime(prefs.nightEnd(), e -> {
                        prefs.setNightHours(s, e);
                        render();
                    });
                })));
        hours.addView(change);
        card.addView(hours);

        LinearLayout info = section(col, "Как работает");
        info.addView(bullet("Ночью закрыты соцсети, мессенджеры-ленты, маркетплейсы, магазины, игры и видео"));
        info.addView(bullet("Сайты соцсетей и магазинов закрыты и в браузерах"));
        info.addView(bullet("Всё остальное работает: звонки, будильник, Библия, карты, банк, заметки…"));

        Lists.refresh(this);
        List<AppEntry> closed = new ArrayList<>();
        for (AppEntry a : apps) if (Guard.nightBlocked(prefs, a.pkg)) closed.add(a);
        LinearLayout list = section(col, "Закрыто ночью (" + closed.size() + ")");
        if (closed.isEmpty()) list.addView(Ui.text(this, "Ничего не закрыто", 15, Ui.SUB, false));
        for (int i = 0; i < closed.size(); i++) {
            if (i > 0) divider(list);
            AppEntry a = closed.get(i);
            LinearLayout row = Ui.row(this);
            ImageView ic = new ImageView(this);
            ic.setImageDrawable(AppRepository.icon(this, a));
            row.addView(ic, new LinearLayout.LayoutParams(dp(36), dp(36)));
            TextView l = Ui.text(this, a.label, 16, Ui.INK, false);
            l.setPadding(dp(12), 0, dp(8), 0);
            l.setSingleLine(true);
            row.addView(l, new LinearLayout.LayoutParams(0, WRAP, 1));
            TextView allow = Ui.button(this, "Разрешить", Ui.BTN_SOFT);
            allow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            allow.setPadding(dp(14), dp(8), dp(14), dp(8));
            allow.setOnClickListener(v -> requireCode("Разрешить «" + a.label + "» ночью.", () -> {
                Set<String> ex = prefs.nightExtra();
                ex.remove(a.pkg);
                prefs.setNightExtra(ex);
                Set<String> al = prefs.nightAllowed();
                al.add(a.pkg);
                prefs.setNightAllowed(al);
                render();
            }));
            row.addView(allow);
            list.addView(row);
        }
        TextView add = Ui.button(this, "Закрыть ночью ещё приложение", Ui.BTN_SOFT);
        col.addView(add, Ui.lp(this, MATCH, WRAP, 12));
        add.setOnClickListener(v -> appPicker("Что закрыть ночью?", a -> {
            Set<String> al = prefs.nightAllowed();
            al.remove(a.pkg);
            prefs.setNightAllowed(al);
            Set<String> ex = prefs.nightExtra();
            ex.add(a.pkg);
            prefs.setNightExtra(ex);
            render();
        }));
    }

    // ================================================================== чёрно-белый

    private void grayPage() {
        LinearLayout col = page("Чёрно-белый экран");
        hero(col, R.drawable.ill_gray, 0xFFF1F5F9, prefs.grayscale() ? "Весь телефон чёрно-белый" : "Цвета включены",
                "Серый экран скучный — и в телефон меньше тянет залипать.");
        LinearLayout card = section(col, null);
        toggleRow(card, R.drawable.ic_contrast, 0xFF475569, "Чёрно-белый экран", "Включить — сразу. Выключить — по коду.", prefs.grayscale(), () -> {
            if (prefs.grayscale()) {
                requireCode("Вернуть цвета на экран.", () -> {
                    prefs.setGrayscale(false);
                    Guard.setPhoneGrayscale(this, false);
                    render();
                });
            } else {
                prefs.setGrayscale(true);
                Guard.enforceGrayscale(this, prefs);
                render();
            }
        });
        LinearLayout st = section(col, "Управление системой");
        boolean grant = Guard.canControlSystem(this);
        statusRow(st, R.drawable.ic_computer, "Разрешение с компьютера", grant, "Выдано — «Фокус» сам держит ч/б экран и защиту",
                "Не выдано — выдаётся один раз через компьютер", null);
        if (!grant) {
            TextView how = Ui.text(this,
                    "Это разрешение позволяет «Фокусу» самому включать чёрно-белый экран и возвращать защиту, если её выключат. "
                            + "Подключи телефон к компьютеру кабелем, включи «Отладку по USB» и скажи Claude — он выполнит команду:",
                    14, Ui.SUB, false);
            st.addView(how, Ui.lp(this, MATCH, WRAP, 10));
            TextView cmd = Ui.text(this, "adb shell pm grant " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS",
                    13, Ui.INK, false);
            cmd.setTypeface(Typeface.MONOSPACE);
            cmd.setTextIsSelectable(true);
            cmd.setBackground(Ui.round(Ui.GRAY_SOFT, dp(12)));
            cmd.setPadding(dp(12), dp(10), dp(12), dp(10));
            st.addView(cmd, Ui.lp(this, MATCH, WRAP, 8));
        }
    }

    // ================================================================== ключ

    private void keyPage() {
        LinearLayout col = page("Ключ");
        if (pendingSecret != null || !keyOn()) {
            keySetup(col);
            return;
        }
        hero(col, R.drawable.ill_key, 0xFFEDE9FE, "Ключ настроен",
                "Ослабить ограничения можно только с кодом из Google Authenticator владельца ключа. Каждый код работает один раз.");
        LinearLayout card = section(col, null);
        toggleRow(card, R.drawable.ic_shield, 0xFF16A34A, "Защита настроек", "Закрывает экраны, где «Фокус» можно отключить или удалить", prefs.protect(), () -> {
            if (prefs.protect()) {
                requireCode("Выключить защиту настроек.", () -> {
                    prefs.setProtect(false);
                    render();
                });
            } else {
                prefs.setProtect(true);
                render();
            }
        });
        TextView rekey = Ui.button(this, "Сменить ключ", Ui.BTN_SOFT);
        col.addView(rekey, Ui.lp(this, MATCH, WRAP, 16));
        rekey.setOnClickListener(v -> requireCode("Сменить ключ.", () -> {
            pendingSecret = Totp.newSecret();
            pendingImported = false;
            render();
        }));
        TextView rescan = Ui.button(this, "Взять ключ из Google Authenticator (QR)", Ui.BTN_SOFT);
        col.addView(rescan, Ui.lp(this, MATCH, WRAP, 10));
        rescan.setOnClickListener(v -> requireCode("Сменить ключ на ключ из Google Authenticator.", this::scanKey));
        TextView del = Ui.button(this, "Удалить «Фокус»", Ui.BTN_DANGER);
        col.addView(del, Ui.lp(this, MATCH, WRAP, 10));
        del.setOnClickListener(v -> requireCode("Удалить «Фокус» с телефона.", this::uninstall));
    }

    private void keySetup(LinearLayout col) {
        hero(col, R.drawable.ill_key, 0xFFEDE9FE, pendingSecret == null ? "Ключ для кодов" : "Новый ключ",
                "Этот шаг делает владелец ключа (жена). Ты в это время не смотришь на экран.");
        if (pendingSecret == null) {
            LinearLayout card = section(col, null);
            card.addView(bullet("Владелец ключа ставит на свой телефон Google Authenticator"));
            card.addView(bullet("Сканирует QR-код с этого экрана"));
            card.addView(bullet("Дальше всё, что ослабляет защиту, — только по его коду"));
            TextView show = Ui.button(this, "Показать ключ", Ui.BTN_PRIMARY);
            col.addView(show, Ui.lp(this, MATCH, WRAP, 16));
            show.setOnClickListener(v -> {
                pendingSecret = Totp.newSecret();
                pendingImported = false;
                render();
            });
            TextView scan = Ui.button(this, "Сканировать QR из Google Authenticator", Ui.BTN_SOFT);
            col.addView(scan, Ui.lp(this, MATCH, WRAP, 10));
            scan.setOnClickListener(v -> scanKey());
            TextView how = Ui.text(this, "Если ключ «Fokus» уже есть в Google Authenticator: там меню → «Перенести аккаунты» → «Экспортировать» → QR-код наводишь сюда.", 13, Ui.SUB, false);
            col.addView(how, Ui.lp(this, MATCH, WRAP, 8));
            return;
        }
        if (pendingImported) {
            LinearLayout got = section(col, null);
            got.addView(bullet("Ключ взят из Google Authenticator"));
            got.addView(bullet("Проверь: введи 6 цифр этого аккаунта прямо сейчас"));
        } else {
        LinearLayout card = section(col, "1. Google Authenticator → «+» → «Сканировать QR-код»");
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        Bitmap qr = qr("otpauth://totp/Fokus:" + Uri.encode(Build.MODEL) + "?secret=" + pendingSecret
                + "&issuer=Fokus&digits=6&period=30", 640);
        if (qr != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(qr);
            card.addView(iv, new LinearLayout.LayoutParams(dp(240), dp(240)));
        }
        TextView alt = Ui.text(this, "Или «Ввести ключ настройки», тип «По времени»:", 14, Ui.SUB, false);
        alt.setGravity(Gravity.CENTER);
        card.addView(alt, Ui.lp(this, WRAP, WRAP, 10));
        TextView key = Ui.text(this, Totp.pretty(pendingSecret), 18, Ui.INK, true);
        key.setTypeface(Typeface.MONOSPACE);
        key.setGravity(Gravity.CENTER);
        key.setTextIsSelectable(true);
        card.addView(key, Ui.lp(this, WRAP, WRAP, 6));
        }

        LinearLayout check = section(col, pendingImported ? "Код из Google Authenticator" : "2. Введи 6 цифр из приложения");
        EditText et = codeField();
        check.addView(et);
        TextView err = Ui.text(this, "", 14, Ui.RED, false);
        err.setVisibility(View.GONE);
        check.addView(err, Ui.lp(this, MATCH, WRAP, 8));
        TextView ok = Ui.button(this, "Готово", Ui.BTN_PRIMARY);
        col.addView(ok, Ui.lp(this, MATCH, WRAP, 16));
        ok.setOnClickListener(v -> {
            if (Totp.verify(prefs, pendingSecret, et.getText().toString())) {
                prefs.setSecret(pendingSecret);
                pendingSecret = null;
                pendingImported = false;
                toast("Ключ сохранён");
                goBack();
            } else {
                err.setText("Код не подошёл. Проверь, что время на обоих телефонах автоматическое, и введи новый код.");
                err.setVisibility(View.VISIBLE);
            }
        });
        TextView cancel = Ui.button(this, "Отмена", Ui.BTN_SOFT);
        col.addView(cancel, Ui.lp(this, MATCH, WRAP, 10));
        cancel.setOnClickListener(v -> {
            pendingSecret = null;
            pendingImported = false;
            goBack();
        });
    }

    /** Камера: QR экспорта Google Authenticator или обычный QR ключа otpauth://. */
    private void scanKey() {
        try {
            startActivityForResult(QrScanActivity.intent(this), QrScanActivity.REQ);
        } catch (Exception e) {
            toast("Камера не открылась");
        }
    }

    private void keyScanned(String text) {
        java.util.List<KeyImport.Account> all = KeyImport.parse(text);
        if (all.isEmpty()) {
            toast("В этом QR-коде нет ключа Google Authenticator");
            return;
        }
        java.util.List<KeyImport.Account> fk = new java.util.ArrayList<>();
        for (KeyImport.Account a : all) if (a.isFokus()) fk.add(a);
        java.util.List<KeyImport.Account> list = fk.size() == 1 ? fk : all;
        if (list.size() == 1) {
            useKey(list.get(0));
            return;
        }
        LinearLayout c = Ui.col(this);
        c.addView(Ui.text(this, "Какой ключ взять?", 20, Ui.INK, true));
        Dialog[] d = new Dialog[1];
        for (KeyImport.Account a : list) {
            TextView b = Ui.button(this, a.title(), a.isFokus() ? Ui.BTN_PRIMARY : Ui.BTN_SOFT);
            b.setOnClickListener(v -> { d[0].dismiss(); useKey(a); });
            c.addView(b, Ui.lp(this, MATCH, WRAP, 10));
        }
        d[0] = Ui.sheet(this, c);
    }

    private void useKey(KeyImport.Account a) {
        pendingSecret = a.secret;
        pendingImported = true;
        if (current != keyPage) open(keyPage);
        else render();
        toast("Ключ «" + a.title() + "» взят. Введи его код для проверки");
    }

    private Bitmap qr(String text, int size) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints);
            int w = m.getWidth(), h = m.getHeight();
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) px[y * w + x] = m.get(x, y) ? 0xFF0F172A : 0xFFFFFFFF;
            }
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.setPixels(px, 0, w, 0, 0, w, h);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private void uninstall() {
        prefs.setUntil("all", System.currentTimeMillis() + 10 * 60_000L);
        try {
            DevicePolicyManager dpm = getSystemService(DevicePolicyManager.class);
            if (dpm != null && dpm.isAdminActive(admin())) dpm.removeActiveAdmin(admin());
        } catch (Exception ignored) {}
        handler.postDelayed(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                toast("Удали «Фокус» в настройках приложений — 10 минут защита выключена");
            }
        }, 1200);
    }

    // ================================================================== временный доступ

    private void unlockPage() {
        LinearLayout col = page("Временный доступ");
        hero(col, R.drawable.ill_unlock, 0xFFE0F2FE, "Открыть на время",
                "Код владельца ключа открывает доступ на выбранное время. Потом всё закроется само.");

        Map<String, Long> active = prefs.activeUnlocks();
        if (!active.isEmpty()) {
            LinearLayout card = section(col, "Сейчас открыто");
            activeUnlocksList(card, active);
        }

        freeVideoCard(col);

        LinearLayout what = section(col, "Что открыть");
        choice(what, R.drawable.ic_play, "Только видео", "YouTube и видеосайты; ночь и правила остаются", "video".equals(unlockScope), () -> {
            unlockScope = "video";
            render();
        });
        choice(what, R.drawable.ic_phone, "Одно приложение", unlockApp == null ? "Выбрать приложение" : unlockApp.label, "app".equals(unlockScope), () ->
                appPicker("Какое приложение открыть?", a -> {
                    unlockScope = "app";
                    unlockApp = a;
                    render();
                }));
        choice(what, R.drawable.ic_layers, "Всё", "Все ограничения, включая ночь и видео", "all".equals(unlockScope), () -> {
            unlockScope = "all";
            render();
        });

        LinearLayout howLong = section(col, "На сколько");
        LinearLayout chips = Ui.row(this);
        int[] mins = {15, 30, 60, 120};
        String[] names = {"15 мин", "30 мин", "1 час", "2 часа"};
        for (int i = 0; i < mins.length; i++) {
            int m = mins[i];
            boolean sel = unlockMinutes == m;
            TextView t = Ui.text(this, names[i], 15, sel ? 0xFFFFFFFF : Ui.INK, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(12), 0, dp(12));
            t.setBackground(Ui.round(sel ? 0xFF0284C7 : Ui.GRAY_SOFT, dp(14)));
            Ui.clickable(t, 14, () -> {
                unlockMinutes = m;
                render();
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, WRAP, 1);
            if (i > 0) p.leftMargin = dp(8);
            chips.addView(t, p);
        }
        howLong.addView(chips);

        TextView go = Ui.button(this, "Открыть по коду", Ui.BTN_PRIMARY);
        col.addView(go, Ui.lp(this, MATCH, WRAP, 18));
        go.setOnClickListener(v -> {
            if ("app".equals(unlockScope) && unlockApp == null) {
                toast("Сначала выбери приложение");
                return;
            }
            String scope = "app".equals(unlockScope) ? "app:" + unlockApp.pkg : unlockScope;
            String what2 = "all".equals(scope) ? "всё" : "video".equals(scope) ? "видео" : "«" + unlockApp.label + "»";
            requireCode("Открыть " + what2 + " на " + unlockMinutes + " мин.", () -> {
                prefs.setUntil(scope, System.currentTimeMillis() + unlockMinutes * 60_000L);
                if ("all".equals(scope) && prefs.grayscale()) Guard.setPhoneGrayscale(this, false);
                Net.enforcePrivateDns(this);
                toast(Guard.canControlSystem(this) || scope.startsWith("app:") ? "Открыто до " + Guard.clock(prefs.until(scope))
                        : "Открыто до " + Guard.clock(prefs.until(scope)) + ". Выключи «Частный DNS», чтобы видео заработало");
                render();
            });
        });
    }

    private void choice(LinearLayout card, int ic, String title, String sub, boolean sel, Runnable click) {
        LinearLayout row = Ui.row(this);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = Ui.round(sel ? 0xFFE0F2FE : 0xFFFFFFFF, dp(16));
        bg.setStroke(dp(sel ? 2 : 1), sel ? 0xFF0284C7 : Ui.LINE);
        row.setBackground(bg);
        View dot = new View(this);
        GradientDrawable d = Ui.round(sel ? 0xFF0284C7 : 0xFFFFFFFF, dp(9));
        d.setStroke(dp(2), sel ? 0xFF0284C7 : 0xFFCBD5E1);
        dot.setBackground(d);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.glyph(this, ic, sel ? 0xFF0284C7 : Ui.SUB, 40));
        LinearLayout txt = Ui.col(this);
        txt.setPadding(dp(12), 0, dp(8), 0);
        txt.addView(Ui.text(this, title, 16, Ui.INK, true));
        txt.addView(Ui.text(this, sub, 13, Ui.SUB, false));
        row.addView(txt, new LinearLayout.LayoutParams(0, WRAP, 1));
        row.addView(dot, new LinearLayout.LayoutParams(dp(18), dp(18)));
        Ui.clickable(row, 16, click);
        card.addView(row, Ui.lp(this, MATCH, WRAP, card.getChildCount() == 0 ? 0 : 8));
    }
}
