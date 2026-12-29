package com.jawnos.app;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.jawnos.R;

/**
 * Control panel: jawn and the BLE bridge, live status, grouped actions.
 *
 * Laid out as cards on a dark ground - a header, a live status card, then one
 * card per group - rather than the flat list of buttons it used to be. Colours
 * follow the house's manager: near-black ground, a subtle card above it, the
 * jawn yellow as the accent, and green/amber/red for the live dots.
 */
public class JawnDashboardActivity extends Activity {

    private static final int GROUND = 0xFF101010;
    private static final int CARD = 0xFF1B1B1B;
    private static final int LINE = 0xFF2C2C2C;
    private static final int TEXT = 0xFFEDEDED;
    private static final int DIM = 0xFF8E8E8E;
    private static final int ACCENT = 0xFFFFCC00;
    private static final int GREEN = 0xFF34C759;
    private static final int AMBER = 0xFFFFB020;
    private static final int RED = 0xFFFF453A;
    private static final int BUTTON = 0xFF262626;
    private static final int BUTTON_ON = 0xFF3A3A3A;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView jawnDot;
    private TextView bleDot;
    private TextView jawnState;
    private TextView bleState;
    private TextView status;
    private EditText dirEdit;
    private CheckBox autostart;
    private CheckBox bleWithJawn;
    private CheckBox systemBars;
    private CheckBox lockScreen;
    private Spinner webEngine;
    // The dropdown is written back from the pref on resume; that write must
    // not read as a person choosing (it would toast on every open).
    private boolean webEngineSyncing = false;
    private boolean resumed = false;
    private TextView tailnetStatus;
    private CheckBox tailnetAutoconnect;
    private EditText tailnetServer;
    // The switch is written back from the controller on resume; that write must
    // not read as a person turning auto-connect on (which would start the tunnel).
    private boolean tailnetSwitchSyncing = false;
    private static final int REQ_VPN = 0x4A41;
    private static final int REQ_ASSISTANT = 0x4A42;
    private static final int REQ_CIRCLE = 0x4A43;
    private TextView assistantState;
    /** The version whose permission audit has already run (see onResume). */
    private static final String KEY_AUDITED_VERSION = "audited_version_code";
    private long startRequestedAt = 0;
    private final JawnDashboardActivity self = this;

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // Android 15+ draws the window edge-to-edge whether or not the app opts
        // in. Opt in everywhere and pad the scrolling column below by the bars
        // and the cutout, so the header and the last card stay clear of them.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(GROUND);
        getWindow().setNavigationBarColor(GROUND);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(GROUND);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(30));
        sv.addView(root);
        setContentView(sv);
        ViewCompat.setOnApplyWindowInsetsListener(sv, (v, insets) -> {
            Insets bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        header(root);

        // ---- live status ----
        LinearLayout statusCard = card(root, "Status");
        LinearLayout jawnRow = statusLine(statusCard);
        jawnDot = (TextView) jawnRow.getChildAt(0);
        jawnState = (TextView) jawnRow.getChildAt(1);
        LinearLayout bleRow = statusLine(statusCard);
        bleDot = (TextView) bleRow.getChildAt(0);
        bleState = (TextView) bleRow.getChildAt(1);
        status = new TextView(this);
        status.setTextColor(DIM);
        status.setTextSize(13);
        status.setPadding(dp(2), dp(10), 0, 0);
        statusCard.addView(status);

        // ---- jawn ----
        LinearLayout jawn = card(root, "Jawn");
        buttonRow(jawn, new String[] { "Start", "Restart", "Stop", "Self test" }, new Runnable[] {
            () -> { saveSettings(); startRequestedAt = System.currentTimeMillis(); JawnLauncher.startJawn(self); toast("Starting jawn..."); pollNow(); },
            () -> { saveSettings(); startRequestedAt = System.currentTimeMillis(); JawnLauncher.restartJawn(self); toast("Restarting jawn..."); pollNow(); },
            () -> { startRequestedAt = 0; JawnLauncher.stopJawn(self); toast("Stopping jawn"); pollNow(); },
            () -> { saveSettings(); toast(JawnLauncher.selfTest(self)); pollNow(); },
        }, new boolean[] { true, false, false, false });

        // ---- open ----
        LinearLayout open = card(root, "Open");
        fullButton(open, "JawnOS UI", true, () -> openNativeUi());
        TextView webEngineLabel = new TextView(this);
        webEngineLabel.setText("Web engine for the JawnOS UI");
        webEngineLabel.setTextColor(DIM);
        webEngineLabel.setTextSize(12);
        webEngineLabel.setPadding(dp(2), dp(10), 0, dp(2));
        open.addView(webEngineLabel);
        webEngine = webEngineSpinner(open);
        buttonRow(open, new String[] { "In browser", "Log", "Console" }, new Runnable[] {
            () -> openUi(),
            () -> startActivity(new Intent(self, JawnLogActivity.class)),
            // jawn runs under the app's own supervisor on a pipe into
            // ~/manager.log, so the tree's live output *is* the log.
            () -> startActivity(new Intent(self, JawnLogActivity.class)),
        }, null);

        // ---- keyboard ----
        LinearLayout keyboard = card(root, "Keyboard");
        fullButton(keyboard, "Choose JawnOS keyboard", true, () -> openKeyboardSettings());
        fullButton(keyboard, "Show the keyboard picker", false, () -> {
            try {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showInputMethodPicker();
            } catch (Throwable t) {
                toast("No keyboard picker on this device");
            }
        });
        fullButton(keyboard, "Choose JawnOS autofill", false, () -> openAutofillSettings());

        // ---- assistant ----
        // JawnOS as the default digital assistant (replacing e.g. Firefox/
        // Google as the long-press-home app) plus the circle-to-search
        // surface. The role dialog is the system's; nothing is taken silently.
        LinearLayout assistant = card(root, "Assistant");
        assistantState = new TextView(this);
        assistantState.setTextColor(DIM);
        assistantState.setTextSize(13);
        assistantState.setPadding(dp(2), dp(2), 0, dp(8));
        assistant.addView(assistantState);
        fullButton(assistant, "Set JawnOS as assistant", true, () -> {
            String st = JawnAssistantRole.status(this);
            if ("yes".equals(st)) { toast("JawnOS is already the assistant"); }
            else if ("unavailable".equals(st)) { JawnAssistantRole.openSettings(this); }
            else { JawnAssistantRole.request(this, REQ_ASSISTANT); }
        });
        fullButton(assistant, "Circle to search", false, () -> {
            try {
                startActivityForResult(new Intent(self, JawnCircleActivity.class), REQ_CIRCLE);
            } catch (Throwable t) {
                toast("Circle surface unavailable: " + t);
            }
        });

        // ---- bluetooth ----
        LinearLayout ble = card(root, "Bluetooth");
        buttonRow(ble, new String[] { "Start bridge", "Stop bridge" }, new Runnable[] {
            () -> { JawnLauncher.startBle(self); toast("Starting BLE bridge"); pollNow(); },
            () -> { JawnLauncher.stopBle(self); toast("Stopping BLE bridge"); pollNow(); },
        }, null);

        // ---- permissions ----
        LinearLayout perms = card(root, "Permissions");
        buttonRow(perms, new String[] { "Overlay (dot)", "Device" }, new Runnable[] {
            () -> openOverlaySettings(),
            () -> grantDevicePermissions(),
        }, null);

        // ---- settings ----
        LinearLayout settings = card(root, "Settings");
        dirEdit = new EditText(this);
        dirEdit.setHint("jawn folder in home (default: jawnos)");
        dirEdit.setText(JawnLauncher.getJawnDirName(this));
        dirEdit.setHintTextColor(DIM);
        dirEdit.setTextColor(TEXT);
        dirEdit.setBackgroundTintList(ColorStateList.valueOf(LINE));
        settings.addView(dirEdit);
        autostart = new CheckBox(this);
        autostart.setText("Start jawn at boot");
        autostart.setTextColor(TEXT);
        autostart.setButtonTintList(ColorStateList.valueOf(ACCENT));
        autostart.setChecked(JawnLauncher.isAutostartEnabled(this));
        settings.addView(autostart);
        bleWithJawn = new CheckBox(this);
        bleWithJawn.setText("Start/stop the BLE bridge with jawn");
        bleWithJawn.setTextColor(TEXT);
        bleWithJawn.setButtonTintList(ColorStateList.valueOf(ACCENT));
        bleWithJawn.setChecked(JawnLauncher.isBleWithJawn(this));
        settings.addView(bleWithJawn);
        systemBars = new CheckBox(this);
        systemBars.setText("Show the status and navigation bars");
        systemBars.setTextColor(TEXT);
        systemBars.setButtonTintList(ColorStateList.valueOf(ACCENT));
        systemBars.setChecked(JawnLauncher.areSystemBarsShown(this));
        settings.addView(systemBars);
        lockScreen = new CheckBox(this);
        lockScreen.setText("JawnOS lock screen (one unlock, over the Android lock)");
        lockScreen.setTextColor(TEXT);
        lockScreen.setButtonTintList(ColorStateList.valueOf(ACCENT));
        lockScreen.setChecked(JawnLockScreen.isEnabled(this));
        settings.addView(lockScreen);
        fullButton(settings, "Save settings", false, () -> { saveSettings(); toast("Saved"); });

        // ---- app ----
        LinearLayout app = card(root, "App");
        fullButton(app, "Update app", false, () -> offerUpdate());

        // ---- tailnet ----
        LinearLayout tailnet = card(root, "Tailnet");
        TextView tailnetServerLabel = new TextView(this);
        tailnetServerLabel.setText("Tailnet server");
        tailnetServerLabel.setTextColor(DIM);
        tailnetServerLabel.setTextSize(12);
        tailnetServerLabel.setPadding(dp(2), 0, 0, dp(2));
        tailnet.addView(tailnetServerLabel);
        tailnetServer = new EditText(this);
        tailnetServer.setHint("https://headscale.example.com");
        tailnetServer.setText(JawnTailnetController.controlUrl(this));
        tailnetServer.setTextSize(12);
        tailnetServer.setSingleLine(true);
        tailnet.addView(tailnetServer);
        fullButton(tailnet, "Save server", false, () -> saveTailnetServer());
        tailnetStatus = new TextView(this);
        tailnetStatus.setTextColor(DIM);
        tailnetStatus.setTextSize(13);
        tailnetStatus.setPadding(dp(2), 0, 0, dp(6));
        tailnet.addView(tailnetStatus);
        // The standing choice sits between the live line and the actions it
        // governs: whether the tunnel comes back on its own.
        tailnetAutoconnect = new CheckBox(this);
        tailnetAutoconnect.setText("Auto-connect tailnet");
        tailnetAutoconnect.setTextColor(TEXT);
        tailnetAutoconnect.setButtonTintList(ColorStateList.valueOf(ACCENT));
        tailnetAutoconnect.setChecked(JawnTailnetController.isAutoconnect(this));
        tailnetAutoconnect.setOnCheckedChangeListener((button, on) -> setTailnetAutoconnect(on));
        tailnet.addView(tailnetAutoconnect);
        refreshTailnetStatus();
        fullButton(tailnet, "Join / connect", true, () -> joinTailnet());
        fullButton(tailnet, "Approve device", false, () -> openTailnetLogin());
        fullButton(tailnet, "Stop tailnet", false, () -> stopTailnet());
    }

    private void saveTailnetServer() {
        if (tailnetServer == null) return;
        if (!JawnTailnetController.setControlUrl(this, tailnetServer.getText().toString())) {
            toast("Enter an https:// tailnet server");
            return;
        }
        tailnetServer.setText(JawnTailnetController.controlUrl(this));
        toast("Saved - reconnect to apply");
        refreshTailnetStatus();
    }

    private void joinTailnet() {
        if (JawnTailnetController.controlUrl(this).isEmpty()) {
            toast("Set the tailnet server first");
            if (tailnetServer != null) tailnetServer.requestFocus();
            return;
        }
        android.content.SharedPreferences p = getSharedPreferences(JawnTailnetController.PREFS, MODE_PRIVATE);
        android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("preauth key (blank = browser approval)");
        // Never paint a stored key back onto the screen; the field starts
        // empty, and empty still means browser approval below.
        input.setTextSize(12);
        new android.app.AlertDialog.Builder(this)
            .setTitle("Join the house tailnet")
            .setMessage("Node name: " + JawnTailnetController.nodeName(this))
            .setView(input)
            .setPositiveButton("Connect", (d, w) -> {
                p.edit().putString("auth_key", input.getText().toString().trim())
                 .putBoolean("enabled", true).commit();
                prepareTailnet();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void prepareTailnet() {
        android.content.Intent prep = android.net.VpnService.prepare(this);
        if (prep != null) startActivityForResult(prep, REQ_VPN);
        else startTailnet();
    }

    private void startTailnet() {
        JawnTailnetController.startService(this);
        // The service owns the status pref; refresh rather than invent a state.
        refreshTailnetStatus();
        toast("Starting tailnet");
    }

    private void stopTailnet() {
        JawnTailnetController.stopService(this);
        refreshTailnetStatus();
        toast("Stopping tailnet");
    }

    /** Persist the switch and honour it. On starts the tunnel only once the
     *  person has joined - the join stays their decision; off stops future
     *  attempts and leaves a live tunnel alone. */
    private void setTailnetAutoconnect(boolean on) {
        if (tailnetSwitchSyncing) return;
        JawnTailnetController.setAutoconnect(this, on);
        if (!on) {
            toast("Auto-connect off - the tunnel stays as it is");
        } else if (JawnTailnetController.isEnabled(this)) {
            JawnTailnetController.startService(this);
            toast("Auto-connect on - bringing the tailnet up");
        } else {
            toast("Auto-connect on - tap Join / connect once to join");
        }
        refreshTailnetStatus();
    }

    /** Mirror a value the controller changed behind this screen (boot, the
     *  service, another entry point) without firing the listener. */
    private void syncTailnetSwitch() {
        if (tailnetAutoconnect == null) return;
        boolean on = JawnTailnetController.isAutoconnect(this);
        if (tailnetAutoconnect.isChecked() == on) return;
        tailnetSwitchSyncing = true;
        tailnetAutoconnect.setChecked(on);
        tailnetSwitchSyncing = false;
    }

    /** One plain sentence for the controller's status, with a tap on the two
     *  states that need the person. The controller is the only source: its
     *  status text carries the token (off, starting, connected, needs_key,
     *  ...) and nothing is cached here. */
    private void refreshTailnetStatus() {
        if (tailnetStatus == null) return;
        if (tailnetServer != null && !tailnetServer.hasFocus()) {
            String current = JawnTailnetController.controlUrl(this);
            if (!current.equals(tailnetServer.getText().toString())) tailnetServer.setText(current);
        }
        String raw = JawnTailnetController.statusText(this);
        String state = tailnetState(raw);
        String wording;
        int colour;
        switch (state) {
            case "connected":
                wording = "Connected to the house tailnet"; colour = GREEN; break;
            case "starting":
                wording = "Starting - the tunnel is coming up"; colour = AMBER; break;
            case "needs_key":
                wording = "Needs a house key - tap to join"; colour = AMBER; break;
            case "needs_server":
                wording = "Set the tailnet server above"; colour = AMBER; break;
            case "needs_approval":
                wording = "Waiting for approval - tap Approve device"; colour = AMBER; break;
            case "no_network":
                wording = "No network - reconnects when one returns"; colour = AMBER; break;
            case "error":
                wording = "Could not connect - see Log"; colour = RED; break;
            case "disconnected":
                wording = "Disconnected - auto-connect brings it back"; colour = RED; break;
            case "off":
                wording = "Off - not joined to the tailnet"; colour = DIM; break;
            default:
                wording = raw; colour = DIM; break;
        }
        if (!wording.equals(String.valueOf(tailnetStatus.getText()))) tailnetStatus.setText(wording);
        tailnetStatus.setTextColor(colour);
        boolean key = state.equals("needs_key");
        boolean approval = state.equals("needs_approval");
        boolean server = state.equals("needs_server");
        View.OnClickListener tap = null;
        if (key) tap = v -> joinTailnet();
        else if (approval) tap = v -> openTailnetLogin();
        else if (server) tap = v -> { if (tailnetServer != null) tailnetServer.requestFocus(); };
        tailnetStatus.setClickable(key || approval || server);
        tailnetStatus.setOnClickListener(tap);
    }

    /** The controller's status token, read out of its status text. Longest
     *  match first so "disconnected" is not read as "connected"; the spaced
     *  form is accepted too so a prettified token still matches. */
    private static String tailnetState(String text) {
        String t = text == null ? "" : text.toLowerCase(java.util.Locale.US);
        // statusText is "Node: <name> \u2022 <status>"; only the status half
        // counts, so a machine called "office" cannot be read as switched off.
        int bullet = t.lastIndexOf('\u2022');
        if (bullet >= 0) t = t.substring(bullet + 1);
        String[] known = { "needs_approval", "needs_key", "needs_server", "no_network",
                           "disconnected", "connected", "starting", "error", "off" };
        for (String s : known) {
            if (t.contains(s) || t.contains(s.replace('_', ' '))) return s;
        }
        // Before the token set the line said "not joined" when disabled.
        return t.contains("not joined") ? "off" : "";
    }

    private void openTailnetLogin() {
        String url = JawnTailnetController.getLoginUrl();
        if (url == null || url.isEmpty()) {
            toast("No login link yet - start the tailnet first");
            return;
        }
        // The approval page is the control server's, not the house; open it in
        // the bridgeless app browser rather than the manager WebView.
        android.content.Intent i = new android.content.Intent(this, JawnBrowserActivity.class);
        i.putExtra(JawnBrowserActivity.EXTRA_URL, url);
        startActivity(i);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) startTailnet();
            else toast("Tailnet permission was not granted");
        }
        if (requestCode == REQ_ASSISTANT) {
            refreshAssistantState();
            toast("JawnOS assistant: " + JawnAssistantRole.status(this));
        }
        if (requestCode == REQ_CIRCLE && resultCode == RESULT_OK && data != null) {
            // The circle activity captures and looks itself (it is the
            // foreground surface); this result is its account of the box.
            toast("Circled: " + data.getStringExtra(JawnCircleActivity.EXTRA_SHAPE));
        }
    }

    // ---- the look ----

    private void header(LinearLayout root) {
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.jawn_logo);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(64));
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        logo.setLayoutParams(lp);
        logo.setAdjustViewBounds(true);
        root.addView(logo);

        TextView title = new TextView(this);
        title.setText("JawnOS");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(TEXT);
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        title.setPadding(0, dp(10), 0, dp(18));
        root.addView(title);
    }

    /** A rounded card with an optional small caps title, added to the column. */
    private LinearLayout card(LinearLayout root, String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), LINE);
        card.setBackground(bg);
        card.setPadding(dp(14), dp(13), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        if (title != null) {
            TextView t = new TextView(this);
            t.setText(title.toUpperCase());
            t.setTextColor(DIM);
            t.setTextSize(11);
            t.setLetterSpacing(0.12f);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setPadding(dp(2), 0, 0, dp(9));
            card.addView(t);
        }
        root.addView(card);
        return card;
    }

    /** A coloured dot + label, returning the row so the dot can be recoloured. */
    private LinearLayout statusLine(LinearLayout card) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = new TextView(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dlp.rightMargin = dp(10);
        dot.setLayoutParams(dlp);
        dot.setBackground(dot(DIM));
        TextView label = new TextView(this);
        label.setTextColor(TEXT);
        label.setTextSize(16);
        row.addView(dot);
        row.addView(label);
        card.addView(row);
        return row;
    }

    private GradientDrawable dot(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private void fullButton(LinearLayout card, String label, boolean primary, Runnable r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        View b = button(label, primary, r);
        b.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(b);
        card.addView(row);
    }

    private void buttonRow(LinearLayout card, String[] labels, Runnable[] actions, boolean[] primary) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        for (int i = 0; i < labels.length; i++) {
            boolean p = primary != null && i < primary.length && primary[i];
            View b = button(labels[i], p, actions[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < labels.length - 1) lp.rightMargin = dp(8);
            b.setLayoutParams(lp);
            row.addView(b);
        }
        card.addView(row);
    }

    private TextView button(String label, boolean primary, Runnable r) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(15);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(13), dp(12), dp(13));
        b.setTextColor(primary ? 0xFF0A0A0A : TEXT);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed }, rounded(primary ? 0xE6B800 : BUTTON_ON, primary));
        bg.addState(new int[] {}, rounded(primary ? ACCENT : BUTTON, primary));
        RippleDrawable rip = new RippleDrawable(ColorStateList.valueOf(primary ? 0x40000000 : 0x33FFFFFF), bg, null);
        b.setBackground(rip);
        b.setClickable(true);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    private GradientDrawable rounded(int color, boolean primary) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(13));
        if (!primary) d.setStroke(dp(1), LINE);
        return d;
    }

    // ---- lifecycle and status ----

    protected void onResume() {
        super.onResume();
        syncTailnetSwitch();
        syncWebEngineSpinner();
        refreshTailnetStatus();
        refreshAssistantState();
        resumed = true;
        updateEnvStatus();
        auditPermissionsAfterUpdate();
        pollNow();
        // An app update, an OS kill, or a process restart can take the Termux
        // session that runs jawn down with it. Self-test on open and bring it
        // back when the user wants it running, so "not running" never waits on
        // a manual Start.
        JawnLauncher.selfTest(this);
    }

    private void refreshAssistantState() {
        if (assistantState == null) { return; }
        String st = JawnAssistantRole.status(this);
        assistantState.setText("Assistant role: " + st
            + ("yes".equals(st) ? " — long-press Home speaks to Jawn"
               : "unavailable".equals(st) ? " — this device does not offer the role"
               : " — set JawnOS to replace the current default (e.g. Firefox)"));
    }

    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(poll);
        super.onPause();
    }

    /** Poll jawn and the BLE bridge off the UI thread while the panel is visible. */
    private final Runnable poll = new Runnable() {
        public void run() {
            if (!resumed) return;
            new Thread(new Runnable() {
                public void run() {
                    final boolean jawn = JawnLauncher.jawnIsUp(self);
                    final boolean ble = JawnLauncher.bleIsUp();
                    final boolean master = JawnLauncher.jawnMasterAlive(self);
                    ui.post(new Runnable() { public void run() { render(jawn, ble, master); } });
                }
            }).start();
            ui.postDelayed(this, 2000);
        }
    };

    private void pollNow() {
        ui.removeCallbacks(poll);
        if (resumed) poll.run();
    }

    private void render(boolean jawnUp, boolean bleUp, boolean master) {
        String js;
        int colour;
        if (jawnUp) {
            startRequestedAt = 0;
            js = "running";
            colour = GREEN;
        } else if (master) {
            js = "restarting..."; colour = AMBER;
        } else if (startRequestedAt > 0) {
            long s = (System.currentTimeMillis() - startRequestedAt) / 1000;
            if (s < 150) { js = "starting... (" + s + "s)"; colour = AMBER; }
            else { js = "not running"; colour = RED; }
        } else {
            js = "not running";
            colour = RED;
        }
        jawnState.setText("jawn  —  " + js);
        jawnDot.setBackground(dot(colour));
        bleState.setText("BLE bridge  —  " + (bleUp ? "running" : "stopped"));
        bleDot.setBackground(dot(bleUp ? GREEN : DIM));
        // The widget and the house tile show this line from a pref, so a
        // card drawn on a cold process tells the same truth as this panel.
        // setStatus is a no-op (and sends no redraw) while the text holds.
        JawnWidgets.setStatus(this, "jawn " + js + "  ·  BLE " + (bleUp ? "up" : "off"));
        // The tunnel changes state on its own; repaint its line with the rest.
        refreshTailnetStatus();
    }

    private void updateEnvStatus() {
        boolean overlay = Settings.canDrawOverlays(this);
        status.setText("overlay " + (overlay ? "granted" : "missing")
            + "   ·   port " + JawnLauncher.getJawnPort(this)
            + "   ·   v" + JawnLauncher.getJawnVersion(this));
        status.append("\n" + JawnLauncher.getJawnDirPath(this));
        JawnUpdater.Release up = JawnUpdater.updateAvailable(this);
        status.append("\napp " + JawnUpdater.installedVersionCode(this)
            + (up == null ? " (up to date)" : " -> " + up.versionCode + " available"));
    }

    /** Install the newest staged APK - one tap, with a fresh pull first. */
    private void offerUpdate() {
        toast("checking for an update...");
        new Thread(new Runnable() {
            public void run() {
                // Pull the newest builds from the mesh now, then poll the local
                // releases/ dir while they land, so a stale scan cannot report
                // "up to date" the moment a newer build sits on a peer.
                JawnUpdater.sync(self);
                for (int i = 0; i < 30; i++) {
                    final JawnUpdater.Release r = JawnUpdater.updateAvailable(self);
                    if (r != null) {
                        ui.post(new Runnable() { public void run() { installUpdate(r); } });
                        return;
                    }
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                }
                ui.post(new Runnable() { public void run() {
                    toast("app is up to date");
                } });
            }
        }).start();
    }

    private void installUpdate(JawnUpdater.Release r) {
        if (!JawnUpdater.canInstall(self)) {
            JawnUpdater.openInstallSettings(self);
            toast("Allow installs, then tap Update again");
            return;
        }
        toast(JawnUpdater.install(self, r));
    }

    private void saveSettings() {
        String name = dirEdit.getText().toString().trim();
        if (name.isEmpty()) name = JawnLauncher.DEFAULT_DIR;
        JawnLauncher.prefs(this).edit()
            .putString(JawnLauncher.KEY_DIR, name)
            .putBoolean(JawnLauncher.KEY_AUTOSTART, autostart.isChecked())
            .putBoolean(JawnLauncher.KEY_BLE_WITH_JAWN, bleWithJawn.isChecked())
            .putBoolean(JawnLauncher.KEY_SYSTEM_BARS, systemBars.isChecked())
            .putBoolean(JawnLockScreen.KEY, lockScreen.isChecked())
            .apply();
        JawnLockScreen.apply(this);
    }

    /** The full screen JawnOS UI in the chosen engine (the Open card's
     *  dropdown): the app's own WebView by default, or the own jawn-web
     *  engine (JawnNativeWebActivity) when the person picked it. The
     *  home-screen icon lands on the same choice through the WebView
     *  activity's bare-launch forwarding; a launch carrying a destination
     *  URL stays in the WebView, which can honour it. */
    private void openNativeUi() {
        startActivity(new Intent(self, JawnLauncher.isNativeWebEngine(this)
            ? JawnNativeWebActivity.class : JawnWebViewActivity.class));
    }

    /** The Open card's engine dropdown: the two engines, the stored choice
     *  selected, persisted the moment it changes (like the tailnet switch,
     *  not like Save settings - the next JawnOS UI tap must use it). */
    private Spinner webEngineSpinner(LinearLayout card) {
        String[] labels = new String[JawnWebEnginePref.count()];
        for (int i = 0; i < labels.length; i++) labels[i] = JawnWebEnginePref.labelAt(i);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
            android.R.layout.simple_spinner_item, labels) {
            @Override public View getView(int position, View convertView, android.view.ViewGroup parent) {
                TextView t = (TextView) super.getView(position, convertView, parent);
                t.setTextColor(TEXT);
                t.setTextSize(15);
                return t;
            }

            @Override public View getDropDownView(int position, View convertView, android.view.ViewGroup parent) {
                TextView t = (TextView) super.getDropDownView(position, convertView, parent);
                t.setTextColor(TEXT);
                t.setTextSize(15);
                t.setBackgroundColor(BUTTON);
                return t;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(adapter);
        spinner.setBackground(rounded(BUTTON, false));
        spinner.setPadding(dp(12), dp(10), dp(12), dp(10));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (webEngineSyncing) return;
                String value = JawnWebEnginePref.valueAt(position);
                JawnLauncher.setWebEngine(self, value);
                toast("JawnOS UI opens in " + JawnWebEnginePref.labelFor(value));
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(2);
        spinner.setLayoutParams(lp);
        card.addView(spinner);
        return spinner;
    }

    /** Mirror the stored choice into the dropdown without firing the
     *  listener's toast (the pref may have changed behind this screen). */
    private void syncWebEngineSpinner() {
        if (webEngine == null) return;
        int want = JawnWebEnginePref.indexFor(JawnLauncher.getWebEngine(this));
        if (webEngine.getSelectedItemPosition() == want) return;
        webEngineSyncing = true;
        webEngine.setSelection(want);
        webEngineSyncing = false;
    }

    /** The browser path: hand the ticket to the installed PWA. */
    private void openUi() {
        int port = JawnLauncher.getJawnPort(this);
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(JawnLauncher.getUiUrl(this, port))));
    }

    /**
     * Android 14+ resets USE_FULL_SCREEN_INTENT on every APK update for a
     * sideloaded build. The alarm no longer depends on it (the overlay opens
     * the same face), but if the overlay or notifications were lost too, open
     * the grant screen once for this version instead of leaving a person to
     * discover it when an alarm fails to appear. One prompt per update.
     */
    private void auditPermissionsAfterUpdate() {
        int version = JawnUpdater.installedVersionCode(this);
        if (version <= 0) return;
        int audited = JawnLauncher.prefs(this).getInt(KEY_AUDITED_VERSION, 0);
        if (audited == version) return;
        JawnLauncher.prefs(this).edit().putInt(KEY_AUDITED_VERSION, version).apply();
        if (audited == 0) return; // a first run uses the normal grant flow
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        boolean overlay = Settings.canDrawOverlays(this);
        boolean notify = nm == null || nm.areNotificationsEnabled();
        if (!overlay || !notify) {
            toast("Android reset an alarm permission - grant it here");
            grantDevicePermissions();
        }
    }

    /** Launch the JawnOS API app's grant-all screen (it owns the device permissions). */
    private void grantDevicePermissions() {
        try {
            startActivity(new Intent(self, JawnPermissionsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            toast("Could not open the permission screen");
        }
    }

    /** Ask Android to make JawnOS Autofill the screen reader of forms. */
    private void openAutofillSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            toast("Choose JawnOS Autofill");
        } catch (Throwable t) {
            toast("Autofill settings are unavailable");
        }
    }

    /** Open Android's keyboard settings; the person turns JawnOS on there. */
    private void openKeyboardSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            toast("Turn on JawnOS Keyboard, then pick it");
        } catch (Throwable t) {
            toast("Keyboard settings are unavailable");
        }
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            toast("Could not open overlay settings");
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void toast(String s) {
        android.util.Log.i("JawnToast", s);
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
