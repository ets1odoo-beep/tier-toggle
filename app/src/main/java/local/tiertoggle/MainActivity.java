package local.tiertoggle;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Raises the level System UI believes the phone has, so effects reserved for high-level
 * phones switch on. The changes are made through the phone's own Wireless debugging by the
 * ADB client inside this app ({@link AdbLink}); no helper app is involved. Every value the
 * app changes has its previous value saved first; turning a feature off writes back exactly
 * those values and nothing else.
 */
public class MainActivity extends Activity {

    // ------------------------------------------------------------ what the app may change

    /** One value this app may change. kind is "prop" (setprop) or "system" (settings put system). */
    private static final class Key {
        final String kind, name, onValue, title, about;
        final boolean level; // true when the value is a performance level (1 = High)

        Key(String kind, String name, String onValue, boolean level, String title, String about) {
            this.kind = kind;
            this.name = name;
            this.onValue = onValue;
            this.level = level;
            this.title = title;
            this.about = about;
        }
    }

    /** One switch on the screen. It is on when all of its keys hold their on-value. */
    private static final class Feature {
        final String title, about;
        final Key[] keys;

        Feature(String title, String about, Key... keys) {
            this.title = title;
            this.about = about;
            this.keys = keys;
        }
    }

    private static final Key BLUR_SETTING = new Key("system", "system_material_blur_enable", "1", false,
            "Blur effects",
            "The phone's own switch that allows blurred panels. Usually already on.");
    private static final Key PANEL_LEVEL = new Key("prop", "debug.systemui.gaussblur_level", "1", true,
            "Level shown to the control centre",
            "Tells System UI to behave as it does on a high-level phone. Resets by itself when the phone restarts.");
    private static final Key CAPSULE_LEVEL = new Key("prop", "debug.systemui.anim_level", "1", true,
            "Level shown to Live Alerts",
            "Tells the Live Alerts capsules to behave as they do on a high-level phone. Resets by itself when the phone restarts.");
    private static final Key[] KEYS = {BLUR_SETTING, PANEL_LEVEL, CAPSULE_LEVEL};

    private static final Feature[] FEATURES = {
            new Feature("Live blur in panels",
                    "Control centre, notification shade, volume panel and power menu blur whatever is behind them as it moves. "
                            + "Stacked notifications on the lock screen get a blurred backing.",
                    BLUR_SETTING, PANEL_LEVEL),
            new Feature("Glass Live Alerts",
                    "Live Alerts capsule cards get a blurred glass background instead of a flat one.",
                    CAPSULE_LEVEL),
    };

    private static final String TIER_PROP = "persist.sys.oplus.anim_level";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PREFS = "originals";
    private static final String UNSET = "\u0000unset";
    private static final int NOTIFICATION_REQUEST = 4711;

    // Test section: the launcher's layout for the recent apps screen. It is an ordinary
    // secure setting (the launcher's own page writes the same key), so it stays after a restart.
    private static final String RECENT_STYLE_KEY = "key_recent_style";
    private static final String[] RECENT_STYLES = {"stacked", "tiled"};

    private static String recentStyleName(String v) {
        if ("stacked".equals(v)) return "Stacked";
        if ("tiled".equals(v)) return "Flat";
        return v;
    }

    // ------------------------------------------------------------ state

    private static final class State {
        boolean checking;                   // the phone is being looked at right now
        boolean paired;                     // a pairing code was accepted for this app's key
        boolean wifi;                       // the phone is on a Wi-Fi network
        boolean devOn, usbOn, wirelessOn;   // Developer options, USB debugging, Wireless debugging
        boolean localKnown;                 // not connected, but current[] was read by the app itself
        AdbLink.Status link;                // null until a connection was tried
        String linkDetail = "";
        String error;                       // set when values could not be read
        String tier = "";
        String recentStyle;                 // "stacked" or "tiled"; null when it could not be read
        final String[] current = new String[KEYS.length];
        final String[] original = new String[KEYS.length]; // null = not changed by this app

        boolean ready() {
            return link == AdbLink.Status.CONNECTED && error == null;
        }

        boolean on(Feature f) {
            for (Key k : f.keys) {
                if (!k.onValue.equals(current[indexOf(k)])) return false;
            }
            return true;
        }

        int onCount() {
            int n = 0;
            for (Feature f : FEATURES) if (on(f)) n++;
            return n;
        }
    }

    private static int indexOf(Key k) {
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i] == k) return i;
        throw new IllegalArgumentException(k.name);
    }

    // Shared by every copy of this screen. The phone rebuilds the screen (a new Activity
    // object) when System UI restarts, which is exactly what the main button causes, so a
    // running change and its results must not belong to one copy.
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<String> activity = new ArrayList<>();   // main thread only
    private static State state = new State();
    private static boolean busy;
    private static String busyText = "";
    private static MainActivity current;                              // the copy on screen
    private static int tab;                                           // 0 = Control, 1 = Guide
    private boolean showTechnical;
    private ScrollView scroll;

    static {
        state.checking = true;
    }

    private static void redraw() {
        MainActivity a = current;
        if (a != null && !a.isDestroyed()) a.render();
    }

    private static void refreshCurrent() {
        MainActivity a = current;
        if (a != null && !a.isDestroyed()) a.refresh();
    }

    private int cBg, cCard, cText, cSub, cLine, cAccent, cOnAccent, cGreen, cAmber, cGrey, cRed;
    private LinearLayout root;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;
        // Pairing happens in a service while Settings is on screen; follow its progress.
        PairingService.onChange = () -> MAIN.post(MainActivity::refreshCurrent);
        pickColours();
        scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(cBg);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        styleSystemBars();
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------ look

    private boolean dark() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void pickColours() {
        if (dark()) {
            cBg = 0xFF0E1014; cCard = 0xFF1A1D24; cText = 0xFFF1F3F7; cSub = 0xFFA3A9B8; cLine = 0xFF2A2E38;
            cAccent = 0xFF5B8CFF; cOnAccent = 0xFFFFFFFF; cGreen = 0xFF3DDC84; cAmber = 0xFFFFB547; cGrey = 0xFF7A8090; cRed = 0xFFFF6B6B;
        } else {
            cBg = 0xFFF4F5F8; cCard = 0xFFFFFFFF; cText = 0xFF14171F; cSub = 0xFF5B6272; cLine = 0xFFE6E8EE;
            cAccent = 0xFF2F6BFF; cOnAccent = 0xFFFFFFFF; cGreen = 0xFF1E9E5A; cAmber = 0xFFC97A00; cGrey = 0xFF8A90A0; cRed = 0xFFD64545;
        }
    }

    /** Must run after setContentView: the window has no decor view before that. */
    private void styleSystemBars() {
        getWindow().setStatusBarColor(cBg);
        getWindow().setNavigationBarColor(cBg);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(dark() ? 0 : bars, bars);
            }
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static int alpha(int colour, int a) {
        return (colour & 0x00FFFFFF) | (a << 24);
    }

    private TextView text(String s, int sp, int colour, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(colour);
        t.setLineSpacing(dp(2), 1f);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard);
        bg.setCornerRadius(dp(22));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        root.addView(c, lp);
        return c;
    }

    private void add(LinearLayout parent, View v, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        parent.addView(v, lp);
    }

    private void addDivider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(cLine);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(14);
        parent.addView(v, lp);
    }

    private void sectionTitle(LinearLayout card, String s) {
        TextView t = text(s.toUpperCase(Locale.US), 12, cSub, true);
        t.setLetterSpacing(0.08f);
        card.addView(t);
    }

    private TextView button(String label, boolean primary, boolean enabled, View.OnClickListener onClick) {
        TextView b = text(label, 16, primary ? cOnAccent : cAccent, true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(54));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(16));
        shape.setColor(primary ? cAccent : alpha(cAccent, 0x22));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(alpha(primary ? 0xFFFFFF : cAccent, 0x40)), shape, shape));
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.5f);
        if (enabled) b.setOnClickListener(onClick);
        return b;
    }

    private TextView chip(String label, int colour) {
        TextView t = text(label, 12, colour, true);
        t.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(alpha(colour, 0x26));
        t.setBackground(bg);
        return t;
    }

    private View dot(int colour) {
        View v = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(colour);
        v.setBackground(d);
        return v;
    }

    // ------------------------------------------------------------ screen

    private void render() {
        root.removeAllViews();

        root.addView(text("Tier Toggle", 28, cText, true));
        TextView sub = text("High-level effects for System UI", 15, cSub, false);
        sub.setPadding(0, dp(2), 0, 0);
        root.addView(sub);
        renderTabs();
        if (tab == 1) {
            renderGuide();
            return;
        }

        renderMain();
        if (state.ready()) {
            renderFeatures();
            renderChanges();
        }
        if (!state.checking && !PairingService.running) {
            renderTest();
            renderDeveloperOptions();
        }
        renderAfterRestart();
        if (!activity.isEmpty()) renderActivity();
    }

    // ------------------------------------------------------------ tabs and guide

    private void showTab(int index) {
        if (tab == index) return;
        tab = index;
        render();
        scroll.scrollTo(0, 0);
    }

    private void renderTabs() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(cCard);
        bar.setBackground(bg);
        bar.addView(tabButton("Control", 0), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(tabButton("Guide", 1), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        root.addView(bar, lp);
    }

    private TextView tabButton(String label, int index) {
        boolean selected = tab == index;
        TextView t = text(label, 15, selected ? cOnAccent : cSub, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(10), 0, dp(10));
        if (selected) {
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(dp(14));
            shape.setColor(cAccent);
            t.setBackground(shape);
        }
        t.setOnClickListener(v -> showTab(index));
        return t;
    }

    /** One numbered step of the Guide. */
    private LinearLayout step(int number, String title, String body) {
        LinearLayout c = card();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = text(String.valueOf(number), 15, cOnAccent, true);
        n.setGravity(Gravity.CENTER);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor(cAccent);
        n.setBackground(round);
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(dp(30), dp(30));
        nLp.rightMargin = dp(12);
        head.addView(n, nLp);
        head.addView(text(title, 19, cText, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(head);
        add(c, text(body, 15, cSub, false), 12);
        return c;
    }

    private void para(LinearLayout c, String s) {
        add(c, text(s, 15, cSub, false), 14);
    }

    private void bullet(LinearLayout c, String s) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.topMargin = dp(8);
        dotLp.rightMargin = dp(12);
        row.addView(dot(cAccent), dotLp);
        row.addView(text(s, 15, cText, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        add(c, row, 12);
    }

    /** A cropped screenshot from the phone, with a line under it saying what to do there. */
    private void picture(LinearLayout c, int drawable, String caption) {
        ImageView image = new ImageView(this);
        image.setImageResource(drawable);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable back = new GradientDrawable();
        back.setCornerRadius(dp(16));
        back.setColor(0xFF0E1014);
        image.setBackground(back);
        image.setClipToOutline(true);
        GradientDrawable edge = new GradientDrawable();
        edge.setCornerRadius(dp(16));
        edge.setColor(0x00000000);
        edge.setStroke(dp(1), cLine);
        image.setForeground(edge);
        add(c, image, 14);
        if (caption != null) {
            TextView t = text(caption, 13, cSub, false);
            t.setGravity(Gravity.CENTER);
            add(c, t, 6);
        }
    }

    private void renderGuide() {
        LinearLayout c = card();
        sectionTitle(c, "In short");
        bullet(c, "Developer options are only needed for the minute it takes to switch the effects on.");
        bullet(c, "After that, one button switches Developer options off again, without a restart. The effects stay on until the phone restarts.");
        bullet(c, "With Developer options off, banking and payment apps that refuse to run while Developer options or USB debugging are on find them off.");
        bullet(c, "No computer, no root and no other app is needed.");

        c = step(1, "Switch on Developer options",
                "Open Settings, then About device, then Version. Tap Version No. seven times and enter your lock code.");
        picture(c, R.drawable.g_version, "Tap this line seven times.");
        para(c, "Connect the phone to a Wi-Fi network as well. Wireless debugging only switches on while Wi-Fi is connected; internet is not needed.");

        c = step(2, "Pair the app with the phone",
                "Only the first time. In the Control tab tap Start pairing, then Open Developer options.");
        picture(c, R.drawable.g_pairing, "The app waits while you get the code.");
        para(c, "In Developer options tap the words Wireless debugging, switch it on, then tap Pair device with pairing code.");
        picture(c, R.drawable.g_wireless, "Tap the second line.");
        para(c, "Settings shows a 6-digit code. Leave that box open.");
        picture(c, R.drawable.g_code, "Your code will be different.");
        para(c, "Pull down the notifications, tap Enter code on the Tier Toggle notification and type the 6 digits. "
                + "If the Enter code button is not showing, tap the small arrow on that notification to open it.");
        picture(c, R.drawable.g_notification, "The code goes in here, not in the app.");
        para(c, "The phone now trusts the app. Later it connects by itself whenever Wireless debugging is on.");

        c = step(3, "Switch the effects on",
                "Go back to Tier Toggle and tap Turn everything on. The control centre restarts and the phone shows its lock screen; unlock it.");
        picture(c, R.drawable.g_effects_off, "Before.");
        picture(c, R.drawable.g_effects_on, "After. The two switches turn single effects on or off.");
        para(c, "Turn everything off puts back exactly the values the app changed, nothing else.");

        c = step(4, "Switch Developer options off again",
                "Scroll down to the Developer options card and tap Turn off Developer options. Developer options, USB debugging and "
                        + "Wireless debugging go off at once. The phone does not restart and the effects stay on.");
        picture(c, R.drawable.g_dev_card, "One button for all three.");
        para(c, "Afterwards the app shows this. Banking and payment apps that check for Developer options or USB debugging now find them off.");
        picture(c, R.drawable.g_dev_off, "The effects are still on.");

        c = step(5, "After every restart",
                "A restart removes the effects and switches Wireless debugging off. To get the effects back:");
        add(c, text("1.  Switch on Developer options (step 1) and Wireless debugging, with Wi-Fi connected\n"
                + "2.  Open Tier Toggle and tap Turn everything on\n"
                + "3.  Tap Turn off Developer options", 15, cText, false), 10);
        para(c, "No new pairing code is needed. If the phone ever asks for one, the app shows Pair again; repeat step 2.");

        c = card();
        sectionTitle(c, "Good to know");
        bullet(c, "Nothing is installed in the system. A restart undoes everything.");
        bullet(c, "The home screen and app drawer are not affected; their effects cannot be switched on this way.");
        bullet(c, "The effects may use a little more battery. If the control centre stutters, turn them off.");
        bullet(c, "The Turn off Developer options button works while the app is connected, so use it before you switch Wireless debugging off yourself.");
    }

    private static final String NO_WIFI =
            "Wi-Fi is not connected. Wireless debugging only switches on while the phone is on a Wi-Fi network.";
    private static final String DEV_OFF =
            "Developer options are off. Switch them on first: Settings, About device, Version, tap Version No. 7 times.";

    /** The first thing that stands between the app and Wireless debugging, or null. */
    private String linkWarning() {
        if (!state.devOn) return DEV_OFF;
        if (!state.wifi) return NO_WIFI;
        return null;
    }

    /** Shown while not connected, from what the app can read by itself. */
    private String effectsLine() {
        if (!state.localKnown) return null;
        int on = state.onCount();
        if (on == FEATURES.length) return "Effects right now: all on";
        if (on == 0) return "Effects right now: off";
        return "Effects right now: " + on + " of " + FEATURES.length + " on";
    }

    private void renderMain() {
        LinearLayout c = card();
        String headline, body, hint = null, warning = null, status = null;
        int colour;
        TextView action, second = null, link = null;

        if (PairingService.running) {
            colour = cAmber;
            headline = "Pairing";
            body = "1.  Tap Open Developer options below.\n"
                    + "2.  Tap Wireless debugging and switch it on.\n"
                    + "3.  Tap \"Pair device with pairing code\".\n"
                    + "4.  Pull down the notifications and type the 6-digit code into the Tier Toggle notification.";
            if (PairingService.working) hint = "Checking the code…";
            else if (PairingService.pairingPort > 0) hint = "Pairing box found. Enter the code in the notification.";
            else hint = "Waiting for the pairing box to open in Settings…";
            if (!PairingService.message.isEmpty()) warning = PairingService.message;
            else warning = linkWarning();
            action = button("Open Developer options", true, true, v -> openDeveloperOptions());
            second = button("Enter code here (split screen)", false, PairingService.pairingPort > 0 && !PairingService.working, v -> askCode());
            link = textLink("Cancel pairing", v -> PairingService.stop(this));
        } else if (state.checking) {
            colour = cGrey;
            headline = "Checking the phone…";
            body = "Looking for Wireless debugging.";
            action = button("Please wait…", false, false, null);
        } else if (!state.paired) {
            colour = cAmber;
            if (state.link == AdbLink.Status.NEEDS_PAIRING) {
                headline = "Pair again";
                body = "The phone no longer trusts this app's key, so it needs a new pairing code.";
            } else {
                headline = "Set up once";
                body = "Tier Toggle makes its changes through the phone's own Wireless debugging, with no other app. "
                        + "Pair it once with a code from Settings; after that it connects by itself.";
            }
            warning = linkWarning();
            action = button("Start pairing", true, true, v -> startPairing());
            link = textLink("New here? Open the Guide", v -> showTab(1));
        } else if (!state.devOn && state.link != AdbLink.Status.CONNECTED) {
            colour = cGrey;
            headline = "Developer options are off";
            body = "Tier Toggle cannot reach the phone while Developer options are off. Effects that are on stay on until the phone restarts. "
                    + "To change them, switch Developer options on again, then Wireless debugging.";
            status = effectsLine();
            action = button("Open About device", true, true, v -> openAboutDevice());
            hint = "In About device open Version and tap Version No. 7 times.";
            link = textLink("Check again", v -> refresh());
        } else if (state.link == AdbLink.Status.DEBUGGING_OFF) {
            colour = cAmber;
            headline = "Turn on Wireless debugging";
            body = "Tier Toggle needs Wireless debugging to read and change the effects. Switch it on in Developer options, then come back. "
                    + "You can switch it off again when you are done; the effects stay until the phone restarts.";
            status = effectsLine();
            if (!state.wifi) warning = NO_WIFI;
            action = button("Open Developer options", true, true, v -> openDeveloperOptions());
            link = textLink("Check again", v -> refresh());
        } else if (state.link != AdbLink.Status.CONNECTED) {
            colour = cRed;
            headline = "Could not connect";
            body = state.link == AdbLink.Status.NOT_FOUND
                    ? "Wireless debugging is on, but the phone did not announce its port. Switch Wireless debugging off and on again, then try again."
                    : "The connection to Wireless debugging failed. Switch Wireless debugging off and on again, then try again."
                    + (state.linkDetail.isEmpty() ? "" : " (" + state.linkDetail + ")");
            if (!state.wifi) warning = NO_WIFI;
            action = button("Try again", true, true, v -> refresh());
            link = textLink("Pair again", v -> startPairing());
        } else if (state.error != null) {
            colour = cRed;
            headline = "Could not read the phone's settings";
            body = state.error;
            action = button("Try again", false, true, v -> refresh());
        } else {
            int on = state.onCount();
            if (on == FEATURES.length) {
                colour = cGreen;
                headline = "All effects are on";
                body = "System UI is running with its high-level effects. They stay on until the phone restarts.";
                hint = "Turning off puts back the values this app changed. The control centre restarts and the phone shows its lock screen; unlock it to carry on.";
                action = button(busy ? busyText : "Turn everything off", false, !busy, v -> runTask("Turning off…", () -> setAll(false)));
            } else if (on > 0) {
                colour = cAccent;
                headline = on + " of " + FEATURES.length + " effects are on";
                body = "Use the switches below to choose, or turn the rest on here.";
                hint = "The control centre restarts and the phone shows its lock screen; unlock it to carry on.";
                action = button(busy ? busyText : "Turn everything on", true, !busy, v -> runTask("Turning on…", () -> setAll(true)));
            } else {
                colour = cGrey;
                headline = "Effects are off";
                body = "The phone is using its standard look: panel blur is a frozen picture of the screen.";
                hint = "The control centre restarts and the phone shows its lock screen; unlock it to carry on.";
                action = button(busy ? busyText : "Turn everything on", true, !busy, v -> runTask("Turning on…", () -> setAll(true)));
            }
        }

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dotLp.rightMargin = dp(10);
        head.addView(dot(colour), dotLp);
        head.addView(text(headline, 21, cText, true));
        c.addView(head);
        add(c, text(body, 15, cSub, false), 8);
        if (status != null) add(c, text(status, 15, cText, true), 10);
        if (warning != null) add(c, text(warning, 14, cRed, false), 10);
        add(c, action, 16);
        if (second != null) add(c, second, 10);
        if (hint != null) {
            TextView h = text(hint, 13, cSub, false);
            h.setGravity(Gravity.CENTER);
            add(c, h, 10);
        }
        if (link != null) add(c, link, 6);
    }

    private TextView textLink(String label, View.OnClickListener onClick) {
        TextView t = text(label, 14, cAccent, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(10), 0, dp(4));
        t.setOnClickListener(onClick);
        return t;
    }

    private void renderFeatures() {
        LinearLayout c = card();
        sectionTitle(c, "Effects");
        for (int i = 0; i < FEATURES.length; i++) {
            Feature f = FEATURES[i];
            boolean on = state.on(f);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(text(f.title, 17, cText, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Switch sw = new Switch(this);
            sw.setChecked(on);
            sw.setEnabled(!busy);
            int[][] states = {{android.R.attr.state_checked}, {}};
            sw.setThumbTintList(new ColorStateList(states, new int[]{cAccent, cGrey}));
            sw.setTrackTintList(new ColorStateList(states, new int[]{alpha(cAccent, 0x66), alpha(cGrey, 0x55)}));
            sw.setOnCheckedChangeListener((button, checked) ->
                    runTask(checked ? "Turning on…" : "Turning off…", () -> setOne(f, checked)));
            row.addView(sw);

            add(c, row, 14);
            add(c, text(f.about, 14, cSub, false), 4);
            if (i < FEATURES.length - 1) addDivider(c);
        }
        addDivider(c);
        add(c, text("The home screen and app drawer are not affected. Their effects cannot be switched on this way.", 13, cSub, false), 14);
        add(c, text("Effects may use a little more battery. If the control centre stutters, turn them off.", 13, cSub, false), 6);
    }

    private void renderChanges() {
        LinearLayout c = card();
        sectionTitle(c, "What this app changed");

        boolean any = false;
        for (int i = 0; i < KEYS.length; i++) {
            Key k = KEYS[i];
            boolean changed = state.original[i] != null && !state.original[i].equals(state.current[i]);
            any |= changed;

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(text(k.title, 16, cText, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            top.addView(chip(changed ? "Changed" : "Not changed", changed ? cAccent : cGrey));
            add(c, top, 14);

            String now = "Now: " + friendly(k, state.current[i]);
            if (changed) now += "\nBefore: " + friendly(k, state.original[i]);
            add(c, text(now, 15, cText, false), 6);
            add(c, text(k.about, 13, cSub, false), 4);
            addDivider(c);
        }

        add(c, text("Your phone's real level: " + tierName(state.tier), 15, cText, false), 14);
        add(c, text("Set by the maker. This app does not change it; it only changes what System UI is told.", 13, cSub, false), 4);
        add(c, text(any ? "Turning an effect off restores only the values marked Changed."
                : "Nothing on the phone has been changed by this app right now.", 13, cSub, false), 14);

        TextView toggle = text(showTechnical ? "Hide technical details" : "Show technical details", 14, cAccent, true);
        toggle.setPadding(0, dp(12), 0, 0);
        toggle.setOnClickListener(v -> {
            showTechnical = !showTechnical;
            render();
        });
        c.addView(toggle);
        if (showTechnical) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < KEYS.length; i++) {
                sb.append(KEYS[i].kind.equals("prop") ? "property  " : "setting   ").append(KEYS[i].name).append('\n')
                        .append("  now: ").append(raw(state.current[i]));
                if (state.original[i] != null) sb.append("   saved: ").append(raw(state.original[i]));
                sb.append("\n");
            }
            sb.append("property  ").append(TIER_PROP).append("\n  now: ").append(state.tier.isEmpty() ? "(not set)" : state.tier);
            TextView tech = text(sb.toString(), 12, cSub, false);
            tech.setTypeface(Typeface.MONOSPACE);
            tech.setTextIsSelectable(true);
            add(c, tech, 8);
        }
    }

    /** Switches that are being tried out. None of them restarts System UI. */
    private void renderTest() {
        LinearLayout c = card();
        sectionTitle(c, "Test");

        String style = state.recentStyle;
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text("Recents style", 16, cText, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(chip(style == null ? "Unknown" : recentStyleName(style), style == null ? cGrey : cAccent));
        add(c, head, 12);
        add(c, text("How the recent apps screen lays out its cards. It is the same choice as Recent tasks manager "
                + "in the phone's Home screen settings, and it stays after a restart.", 14, cSub, false), 8);

        boolean can = state.ready() && !busy;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < RECENT_STYLES.length; i++) {
            String value = RECENT_STYLES[i];
            // The style in use is drawn filled and does nothing when tapped.
            TextView b = value.equals(style)
                    ? button(recentStyleName(value), true, true, null)
                    : button(recentStyleName(value), false, can, v -> runTask("Changing style…", () -> setRecentStyle(value)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(10);
            row.addView(b, lp);
        }
        add(c, row, 14);

        TextView h = text(state.ready()
                ? "Open the recent apps screen to see the change."
                : "Works while Tier Toggle is connected. Switch on Wireless debugging first.", 13, cSub, false);
        h.setGravity(Gravity.CENTER);
        add(c, h, 10);
    }

    /** The recents style as the app itself can read it; null when the phone does not allow that. */
    private String recentStyleLocal() {
        try {
            String v = Settings.Secure.getString(getContentResolver(), RECENT_STYLE_KEY);
            return v == null || v.isEmpty() ? null : v;
        } catch (Throwable t) {
            return null;
        }
    }

    private void setRecentStyle(String value) throws Exception {
        String said = sh("settings put secure " + RECENT_STYLE_KEY + " " + quote(value) + " 2>&1");
        String now = sh("settings get secure " + RECENT_STYLE_KEY + " 2>/dev/null");
        if (value.equals(now)) {
            note("Recents style set to " + recentStyleName(value) + ".");
        } else {
            note("Could not change the recents style. The phone refused it." + (said.isEmpty() ? "" : " (" + said + ")"));
        }
    }

    /** The kill switch: Developer options and both kinds of debugging off, with no restart. */
    private void renderDeveloperOptions() {
        LinearLayout c = card();
        sectionTitle(c, "Developer options");
        statusRow(c, "Developer options", state.devOn);
        statusRow(c, "USB debugging", state.usbOn);
        statusRow(c, "Wireless debugging", state.wirelessOn);

        if (!state.devOn && !state.usbOn && !state.wirelessOn) {
            add(c, text("All three are off. Apps that look for Developer options will not find them.", 14, cSub, false), 14);
            return;
        }
        add(c, text("Switches all three off in one go, without the restart that Settings asks for. "
                + "Effects that are on stay on until the phone restarts.", 14, cSub, false), 14);
        add(c, button(busy ? busyText : "Turn off Developer options", false, state.ready() && !busy, v -> confirmKill()), 14);
        TextView h = text(state.ready()
                ? "To use Tier Toggle again afterwards, switch Developer options and Wireless debugging back on in Settings."
                : "Works while Tier Toggle is connected. Switch on Wireless debugging first.", 13, cSub, false);
        h.setGravity(Gravity.CENTER);
        add(c, h, 10);
    }

    private void statusRow(LinearLayout c, String title, boolean on) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text(title, 16, cText, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(chip(on ? "On" : "Off", on ? cAccent : cGrey));
        add(c, row, 12);
    }

    private void renderAfterRestart() {
        LinearLayout c = card();
        sectionTitle(c, "After the phone restarts");
        add(c, text("The effects switch themselves off on every restart, and so does Wireless debugging. To get them back:", 15, cText, false), 12);
        add(c, text("1.  Connect to Wi-Fi and switch on Wireless debugging in Developer options "
                + "(switch Developer options on first if you turned them off)\n"
                + "2.  Open Tier Toggle and tap Turn everything on", 15, cText, false), 8);
        add(c, text("No new pairing code is needed, and Wireless debugging can be switched off again afterwards. "
                + "If the phone does ask for a new code after a long break, switch on \"Disable adb authorisation timeout\" in Developer options.", 13, cSub, false), 8);
    }

    private void renderActivity() {
        LinearLayout c = card();
        sectionTitle(c, "Recent activity");
        int shown = Math.min(activity.size(), 8);
        for (int i = 0; i < shown; i++) {
            add(c, text(activity.get(i), 14, i == 0 ? cText : cSub, false), i == 0 ? 12 : 6);
        }
    }

    // ------------------------------------------------------------ wording

    private static String friendly(Key k, String v) {
        if (v == null || v.equals(UNSET)) return k.level ? "Phone default" : "Not set";
        if (k.level) return tierName(v);
        if (v.equals("1")) return "On";
        if (v.equals("0")) return "Off";
        return v;
    }

    private static String tierName(String v) {
        switch (v) {
            case "1": return "High";
            case "2": return "Middle";
            case "3": return "Low";
            case "4": return "Basic";
            case "": return "Unknown";
            default: return "Level " + v;
        }
    }

    private static String raw(String v) {
        return v == null || v.equals(UNSET) ? "(not set)" : v;
    }

    private static void note(String line) {
        String stamp = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
        MAIN.post(() -> {
            activity.add(0, stamp + "   " + line);
            redraw();
        });
    }

    // ------------------------------------------------------------ Wireless debugging

    private void openAboutDevice() {
        try {
            startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            note("About device could not be opened. Open Settings, then About device.");
        }
    }

    private boolean global(String name) {
        return Settings.Global.getInt(getContentResolver(), name, 0) == 1;
    }

    private void confirmKill() {
        new AlertDialog.Builder(this)
                .setTitle("Turn off Developer options?")
                .setMessage("Developer options, USB debugging and Wireless debugging are switched off now, without a restart. "
                        + "Effects that are on stay on.\n\n"
                        + "To turn them back on later: Settings, About device, Version, tap Version No. 7 times.")
                .setPositiveButton("Turn off", (d, w) -> runTask("Turning off…", this::killDeveloperOptions))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Writes the three settings that the Developer options page itself writes when it is
     * switched off. Checked on the phone 2026-12-01: the master setting takes effect at once
     * and Settings then refuses to open the page; nothing here needs a restart.
     *
     * Order matters. The phone keeps its debugging service alive while either USB or Wireless
     * debugging is on, and this command travels over Wireless debugging, so that one goes
     * last. HUP and PIPE are ignored so the lines still run if the link drops early.
     */
    private void killDeveloperOptions() throws Exception {
        sh("(trap '' HUP PIPE; settings put global development_settings_enabled 0; "
                + "settings put global adb_enabled 0; "
                + "settings put global adb_wifi_enabled 0) >/dev/null 2>&1 &");

        boolean dev = true, usb = true, wireless = true;
        long end = SystemClock.elapsedRealtime() + 10000;
        while (SystemClock.elapsedRealtime() < end) {
            dev = global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED);
            usb = global(Settings.Global.ADB_ENABLED);
            wireless = AdbLink.wirelessDebuggingOn(this);
            if (!dev && !usb && !wireless) break;
            Thread.sleep(200);
        }
        try {
            AdbLink.get(this).disconnect();
        } catch (Throwable ignored) {
        }
        if (!dev && !usb && !wireless) {
            note("Developer options, USB debugging and Wireless debugging are off. No restart was needed.");
        } else {
            List<String> left = new ArrayList<>();
            if (dev) left.add("Developer options");
            if (usb) left.add("USB debugging");
            if (wireless) left.add("Wireless debugging");
            note("Still on: " + String.join(", ", left) + ". Switch the rest off in Settings.");
        }
    }

    /** Best effort without the phone's shell; null when the app cannot read the value. */
    private String readLocal(Key k) {
        try {
            if (!k.kind.equals("prop")) {
                String v = Settings.System.getString(getContentResolver(), k.name);
                return v == null ? UNSET : v;
            }
            Process p = new ProcessBuilder("getprop", k.name).redirectErrorStream(true).start();
            String line;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                line = r.readLine();
            }
            p.waitFor();
            return line == null || line.trim().isEmpty() ? UNSET : line.trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private void openDeveloperOptions() {
        if (!state.devOn) {
            openAboutDevice();
            return;
        }
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        try {
            startActivity(i);
        } catch (Throwable t) {
            note("Developer options could not be opened. Open Settings and search for Wireless debugging.");
        }
    }

    /** Pairing needs a notification to type the code into, so ask for that first. */
    private void startPairing() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
            return;
        }
        beginPairing();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != NOTIFICATION_REQUEST) return;
        if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) {
            note("Notifications are off for Tier Toggle. Use split screen and \"Enter code here\" instead.");
        }
        beginPairing();
    }

    private void beginPairing() {
        try {
            PairingService.start(this);
        } catch (Throwable t) {
            note("Pairing could not start. (" + t.getClass().getSimpleName() + ")");
        }
    }

    /** For split screen, where Settings and this app are visible together. */
    private void askCode() {
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setHint("6-digit code");
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(22), dp(4), dp(22), 0);
        box.addView(field);
        new AlertDialog.Builder(this)
                .setTitle("Pairing code")
                .setMessage("Type the code shown in Settings.")
                .setView(box)
                .setPositiveButton("Pair", (d, w) -> PairingService.submit(this, field.getText().toString()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean wifiConnected() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
            }
            return false;
        } catch (Throwable t) {
            return true; // unknown: do not show a warning that may be wrong
        }
    }

    /** Runs one shell command as the phone's shell user and returns what it printed. */
    private String sh(String cmd) throws Exception {
        return AdbLink.get(this).sh(cmd);
    }

    private static String quote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    // ------------------------------------------------------------ values

    /** Current value; UNSET when the key does not exist. */
    private String read(Key k) throws Exception {
        if (k.kind.equals("prop")) {
            String v = sh("getprop " + k.name + " 2>/dev/null");
            return v.isEmpty() ? UNSET : v;
        }
        String v = sh("settings get system " + k.name + " 2>/dev/null");
        return (v.isEmpty() || v.equals("null")) ? UNSET : v;
    }

    /** @return whatever the phone printed, which is the reason when the write is refused. */
    private String write(Key k, String value) throws Exception {
        if (k.kind.equals("prop")) {
            return sh("setprop " + k.name + " " + quote(value.equals(UNSET) ? "" : value) + " 2>&1");
        }
        if (value.equals(UNSET)) return sh("settings delete system " + k.name + " 2>&1");
        return sh("settings put system " + k.name + " " + quote(value) + " 2>&1");
    }

    // ------------------------------------------------------------ actions

    private interface Task {
        void run() throws Exception;
    }

    private void runTask(String label, Task task) {
        if (busy) return;
        busy = true;
        busyText = label;
        render();
        worker.execute(() -> {
            try {
                task.run();
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                note("That did not work. (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")");
            } finally {
                MAIN.post(() -> {
                    busy = false;
                    refreshCurrent();
                });
            }
        });
    }

    /** One switch. Restarts System UI only when a value really changed. */
    private void setOne(Feature f, boolean on) throws Exception {
        boolean changed = on ? enable(f) : disable(f);
        if (!changed) return;
        sh("am crash " + SYSTEM_UI);
        note("\"" + f.title + "\" turned " + (on ? "on." : "off."));
    }

    /** The main button: every feature, one System UI restart. */
    private void setAll(boolean on) throws Exception {
        boolean changed = false;
        for (Feature f : FEATURES) changed |= on ? enable(f) : disable(f);
        if (!changed) {
            note(on ? "Everything was already on." : "Nothing to restore.");
            return;
        }
        sh("am crash " + SYSTEM_UI);
        note(on ? "All effects turned on. Pull down the control centre to see the blur." : "All effects turned off.");
    }

    /** @return true when at least one value was changed. */
    private boolean enable(Feature f) throws Exception {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean changed = false;
        for (Key k : f.keys) {
            String cur = read(k);
            if (cur.equals(k.onValue)) continue;
            if (!prefs.contains(k.name)) {
                // commit() so the original is on disk before the value is touched
                prefs.edit().putString(k.name, cur).commit();
            }
            String said = write(k, k.onValue);
            String now = read(k);
            if (!now.equals(k.onValue)) {
                if (prefs.getString(k.name, UNSET).equals(now)) prefs.edit().remove(k.name).commit();
                note("Could not change \"" + k.title + "\". The phone refused it."
                        + (said.isEmpty() ? "" : " (" + said + ")"));
                return changed;
            }
            changed = true;
            note("Changed \"" + k.title + "\" from " + friendly(k, cur) + " to " + friendly(k, k.onValue) + ".");
        }
        return changed;
    }

    /** @return true when at least one value was changed. */
    private boolean disable(Feature f) throws Exception {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean changed = false;
        for (Key k : f.keys) {
            if (prefs.contains(k.name)) {
                String original = prefs.getString(k.name, UNSET);
                String said = write(k, original);
                if (read(k).equals(original)) {
                    prefs.edit().remove(k.name).commit();
                    changed = true;
                    note("Restored \"" + k.title + "\" to " + friendly(k, original) + ".");
                } else {
                    note("Could not restore \"" + k.title + "\"." + (said.isEmpty() ? "" : " (" + said + ")"));
                }
            } else if (k.kind.equals("prop") && k.onValue.equals(read(k))) {
                // Switched on by something other than this app. A debug property's default is "not set".
                write(k, UNSET);
                if (read(k).equals(UNSET)) {
                    changed = true;
                    note("Cleared \"" + k.title + "\" back to Phone default.");
                }
            }
        }
        return changed;
    }

    /** Connects when needed and re-reads everything in the background, then redraws. */
    private void refresh() {
        if (!state.ready() && !state.checking && !PairingService.running) {
            // Connecting can take a few seconds; say so instead of leaving an old message up.
            state.checking = true;
            render();
        }
        worker.execute(() -> {
            State s = new State();
            s.wifi = wifiConnected();
            s.devOn = global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED);
            s.usbOn = global(Settings.Global.ADB_ENABLED);
            s.wirelessOn = AdbLink.wirelessDebuggingOn(this);
            s.recentStyle = recentStyleLocal();
            try {
                AdbLink link = AdbLink.get(this);
                s.paired = link.paired();
                if (s.paired && !PairingService.running) {
                    // A second try covers a connection that died while the app was in the background.
                    for (int attempt = 0; attempt < 2; attempt++) {
                        s.link = link.ensureConnected();
                        s.linkDetail = link.lastFailure();
                        s.paired = link.paired();
                        if (s.link != AdbLink.Status.CONNECTED) break;
                        try {
                            readValues(s);
                            s.error = null;
                            break;
                        } catch (IOException dropped) {
                            s.error = "The phone stopped answering. Check that Wireless debugging is still on, then try again.";
                            try {
                                link.disconnect();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                s.link = AdbLink.Status.FAILED;
                s.linkDetail = cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
            }
            if (s.link != AdbLink.Status.CONNECTED) {
                // No shell, but the app can still look at the values itself.
                s.localKnown = true;
                for (int i = 0; i < KEYS.length; i++) {
                    s.current[i] = readLocal(KEYS[i]);
                    if (s.current[i] == null) s.localKnown = false;
                }
            }
            MAIN.post(() -> {
                state = s;
                redraw();
            });
        });
    }

    private void readValues(State s) throws Exception {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        s.tier = sh("getprop " + TIER_PROP + " 2>/dev/null");
        String style = sh("settings get secure " + RECENT_STYLE_KEY + " 2>/dev/null");
        if (!style.isEmpty() && !style.equals("null")) s.recentStyle = style;
        for (int i = 0; i < KEYS.length; i++) {
            s.current[i] = read(KEYS[i]);
            s.original[i] = prefs.contains(KEYS[i].name) ? prefs.getString(KEYS[i].name, UNSET) : null;
        }
    }
}
