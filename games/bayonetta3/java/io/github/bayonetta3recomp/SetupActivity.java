package io.github.bayonetta3recomp;

import android.app.Activity;
import java.io.File;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

// The on-device setup's screen (Setup.java): where the dump goes, one button, then the progress and the last lines
// of the log until the game is built. The screen stays on while it runs; leaving it does not stop the setup, and a
// setup that stopped (the app closed, the phone restarted) resumes from its last finished step when run again.
public final class SetupActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status, detail, log, action;
    private ProgressBar bar;
    private ScrollView logScroll;
    private Setup setup;
    private NspImport imp;        // the NSP import (NspImport.java), shown instead of the setup while nspMode
    private boolean nspMode;
    private TextView nspButton;
    // Setup.dumpProblem / dumpFolder look across the storages for the extraction: seconds on a full SD card, so on
    // their own thread (checkDump), the result kept here for show(), which runs on every log line.
    private String problem, dumpAt;
    private boolean problemKnown, checking;
    private NspSecondScreen screen2;  // the file choices on a second screen, when the device has one
    private boolean screen2Tried;
    private LinearLayout nspPanel;
    private ScrollView top;  // the text and the NSP rows: scrolls, so the buttons below always stay on screen
    private final java.util.Map<String, TextView> nspValues = new java.util.HashMap<>();

    private int dp(float v) { return Ui.dp(this, v); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setBackgroundDrawable(new ColorDrawable(Ui.BG));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(28), dp(20), dp(28), dp(20));
        c.addView(Ui.text(this, Tr.t("Set up the game on this phone"), 22, Ui.TEXT, true));
        detail = Ui.text(this, "", 13.5f, Ui.MUTED, false);
        detail.setLineSpacing(dp(3), 1);
        detail.setPadding(0, dp(10), 0, dp(12));
        LinearLayout topIn = new LinearLayout(this);
        topIn.setOrientation(LinearLayout.VERTICAL);
        topIn.addView(detail);
        nspPanel = new LinearLayout(this);
        nspPanel.setOrientation(LinearLayout.VERTICAL);
        nspPanel.setPadding(0, 0, 0, dp(10));
        nspRow(NspImport.BASE, Tr.t("Base game"), new String[] {".nsp", ".xci"});
        nspRow(NspImport.UPDATE, Tr.t("Update 1.2.0"), new String[] {".nsp", ".xci"});
        nspRow(NspImport.KEYS, Tr.t("prod.keys"), new String[] {".keys", ".txt"});
        nspRow(NspImport.TITLE_KEYS, Tr.t("title.keys (if needed)"), new String[] {".keys", ".txt"});
        nspPanel.setVisibility(View.GONE);
        topIn.addView(nspPanel);
        top = new ScrollView(this);
        top.setFillViewport(false);
        top.addView(topIn);
        c.addView(top, new LinearLayout.LayoutParams(-1, 0, 1));
        status = Ui.text(this, "", 15, Ui.TEXT, true);
        c.addView(status);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, dp(10));
        blp.topMargin = dp(8);
        blp.bottomMargin = dp(8);
        c.addView(bar, blp);
        log = Ui.text(this, "", 11.5f, Ui.FAINT, false);
        log.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(Ui.rect(this, Ui.alpha(Ui.PANEL, 0xe0), Ui.LINE, 1, 12));
        logScroll.setPadding(dp(12), dp(8), dp(12), dp(8));
        logScroll.addView(log);
        c.addView(logScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END);
        row.setPadding(0, dp(12), 0, 0);
        nspButton = Ui.button(this, Tr.t("From NSP / XCI files"), false);
        nspButton.setOnClickListener(v -> {
            nspMode = !nspMode;
            show();
        });
        row.addView(nspButton);
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(12), 1));
        TextView back = Ui.button(this, Tr.t("Back"), false);
        back.setOnClickListener(v -> back());
        row.addView(back);
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(12), 1));
        action = Ui.button(this, Tr.t("Start setup"), true);
        action.setOnClickListener(v -> act());
        row.addView(action);
        c.addView(row, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout f = new FrameLayout(this);
        f.addView(c, new FrameLayout.LayoutParams(-1, -1));
        setContentView(f);
        action.requestFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        setup = Setup.current();
        if (setup != null) setup.listen(() -> ui.post(this::show));
        problemKnown = false;
        checkDump();
        imp = NspImport.current();
        if (imp != null) {
            imp.listen(() -> ui.post(this::show));
            if (imp.running) nspMode = true;
        }
        show();
    }

    @Override protected void onPause() {
        super.onPause();
        if (setup != null) setup.listen(null);
        if (imp != null) imp.listen(null);
        closeScreen2();
    }

    // One line of the import screen: what, the file in use, Choose (FilePicker, any storage) and Clear.
    private void nspRow(final String what, final String label, final String[] endings) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(4), 0, dp(4));
        TextView l = Ui.text(this, label, 13.5f, Ui.TEXT, true);
        r.addView(l, new LinearLayout.LayoutParams(dp(150), -2));
        TextView v = Ui.text(this, "", 12.5f, Ui.MUTED, false);
        v.setSingleLine(true);
        v.setEllipsize(android.text.TextUtils.TruncateAt.START);
        r.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
        nspValues.put(what, v);
        TextView choose = Ui.button(this, Tr.t("Choose"), false);
        choose.setOnClickListener(x -> {
            if (imp != null && imp.running) return;
            File start = NspImport.chosen(this, what);
            if (start == null) start = NspImport.chosen(this, NspImport.BASE);
            FilePicker.show(this, label, endings, start, f -> {
                NspImport.choose(this, what, f);
                show();
            });
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
        clp.leftMargin = dp(10);
        r.addView(choose, clp);
        TextView clear = Ui.button(this, "✕", false);
        clear.setOnClickListener(x -> {
            if (imp != null && imp.running) return;
            NspImport.choose(this, what, null);
            show();
        });
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(-2, -2);
        xlp.leftMargin = dp(8);
        r.addView(clear, xlp);
        nspPanel.addView(r);
    }

    private void showPicks() {
        for (java.util.Map.Entry<String, TextView> e : nspValues.entrySet()) {
            File f = NspImport.chosen(this, e.getKey());
            boolean there = f != null && f.isFile();
            e.getValue().setText(there ? f.getAbsolutePath() + "  ·  " + DataCheck.size(f.length())
                    : f != null ? Tr.t("Missing: ") + f.getAbsolutePath()
                    : Tr.t("Not chosen · looked for automatically"));
            e.getValue().setTextColor(there ? Ui.TEXT : f != null ? Ui.RED : Ui.FAINT);
        }
    }

    private void checkDump() {
        if (checking) return;
        checking = true;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String p = null, at = null;
            try {
                p = Setup.dumpProblem(app);
                if (p == null) at = Setup.dumpFolder(app).getPath();
            } catch (Throwable t) {
                p = String.valueOf(t.getMessage());
            }
            final String fp = p, fat = at;
            ui.post(() -> {
                problem = fp;
                dumpAt = fat;
                problemKnown = true;
                checking = false;
                show();
            });
        }, "b3-dump-check").start();
    }

    private void closeScreen2() {
        if (screen2 != null) {
            try {
                screen2.dismiss();
            } catch (Exception ignored) {
            }
            screen2 = null;
        }
        screen2Tried = false;
    }

    private void back() {
        if (nspMode) {
            nspMode = false;
            show();
        } else finish();
    }

    private void actNsp() {
        if (imp != null && imp.running) {
            imp.cancel();
            return;
        }
        if (imp != null && imp.ok) {  // the dump is in place: back to the setup, which now finds it
            nspMode = false;
            imp = null;
            problemKnown = false;
            checkDump();
            show();
            return;
        }
        if (setup != null && setup.running) return;
        imp = NspImport.start(this);
        imp.listen(() -> ui.post(this::show));
        show();
    }

    private void weights(float topW, float logW) {
        LinearLayout.LayoutParams t = (LinearLayout.LayoutParams) top.getLayoutParams();
        LinearLayout.LayoutParams l = (LinearLayout.LayoutParams) logScroll.getLayoutParams();
        if (t.weight != topW || l.weight != logW) {
            t.weight = topW;
            l.weight = logW;
            top.setLayoutParams(t);
            logScroll.setLayoutParams(l);
        }
    }

    private void showNsp() {
        nspButton.setText(Tr.t("Back to setup"));
        if (!screen2Tried) {
            screen2Tried = true;
            screen2 = NspSecondScreen.open(this, this::show);
        }
        boolean busy = imp != null && (imp.running || imp.error != null || imp.ok);
        if (screen2 != null) {
            screen2.lock(imp != null && imp.running);
            nspPanel.setVisibility(View.GONE);
            weights(0.6f, 2f);  // the rows are on the second screen: the log gets the room
            StringBuilder b = new StringBuilder(Tr.t("Your choices (change them on the second screen):"));
            String[][] rows = {{NspImport.BASE, "Base game"}, {NspImport.UPDATE, "Update"}, {NspImport.KEYS, "prod.keys"},
                    {NspImport.TITLE_KEYS, "title.keys"}};
            for (String[] r : rows) {
                File f = NspImport.chosen(this, r[0]);
                b.append("\n• ").append(Tr.t(r[1])).append(": ")
                        .append(f != null ? f.getName() : Tr.t("looked for automatically"));
            }
            b.append("\n").append(Tr.f("Import NSP writes exefs and romfs into %s (about 15 GB free needed). Keep "
                    + "this screen open.", NspImport.out(this).getAbsolutePath()));
            detail.setText(b);
        } else {
        nspPanel.setVisibility(View.VISIBLE);
        showPicks();
        weights(busy ? 1f : 3f, busy ? 1.4f : 1f);  // before a run the rows matter, during one the log
        detail.setText(Tr.f("Choose your base game (NSP or XCI), its update (NSP, or the XCI if it carries one) and your prod.keys (any storage), then Import "
                + "NSP. It writes exefs and romfs into %1$s (about 15 GB free needed); Start setup then uses them. Keep "
                + "this screen open: if it stops, Import NSP carries on.", NspImport.out(this).getAbsolutePath()));
        }
        if (imp == null) {
            status.setText(Tr.t("Ready · tap Import NSP below"));
            status.setTextColor(Ui.TEXT);
            bar.setIndeterminate(false);
            bar.setProgress(0);
            log.setText("");
            action.setText(Tr.t("Import NSP"));
            action.setAlpha(setup != null && setup.running ? 0.55f : 1f);
            return;
        }
        synchronized (imp) {
            StringBuilder b = new StringBuilder();
            int from = Math.max(0, imp.lines.size() - 60);
            for (int i = from; i < imp.lines.size(); i++) b.append(imp.lines.get(i)).append('\n');
            log.setText(b);
            if (imp.running) {
                String p = imp.phase;
                if (imp.total > 0)
                    p += " · " + DataCheck.size(imp.done) + " / " + DataCheck.size(imp.total);
                status.setText(p);
                status.setTextColor(Ui.TEXT);
                bar.setIndeterminate(imp.total <= 0);
                if (imp.total > 0) bar.setProgress((int) (1000L * imp.done / imp.total));
                action.setText(Tr.t("Stop"));
            } else if (imp.ok) {
                status.setText(Tr.t("Imported: the game files are ready for the setup"));
                status.setTextColor(Ui.GREEN);
                bar.setIndeterminate(false);
                bar.setProgress(1000);
                action.setText(Tr.t("Continue to setup"));
            } else {
                status.setText(imp.error != null ? imp.error : Tr.t("Stopped"));
                status.setTextColor(Ui.RED);
                bar.setIndeterminate(false);
                action.setText(Tr.t("Import NSP"));
            }
            action.setAlpha(1f);
        }
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void act() {
        if (nspMode) {
            actNsp();
            return;
        }
        if (setup != null && setup.running) {
            setup.cancel();
            return;
        }
        if (setup != null && setup.ok) {
            finish();
            return;
        }
        if (!problemKnown || problem != null) {  // still looking, or nothing found yet: look again
            problemKnown = false;
            checkDump();
            show();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 1);  // the progress notification
        setup = Setup.start(this);
        setup.listen(() -> ui.post(this::show));
        show();
    }

    private void show() {
        if (nspMode) {
            showNsp();
            return;
        }
        nspButton.setText(Tr.t("From NSP / XCI files"));
        nspPanel.setVisibility(View.GONE);
        if (screen2 != null || screen2Tried) closeScreen2();
        weights(1f, 1f);
        nspButton.setAlpha(setup != null && setup.running ? 0.55f : 1f);
        String where = Setup.where(this);
        detail.setText(Tr.f("Copy the exefs and romfs folders you extracted from your own Bayonetta 3 (update 1.2.0) "
                + "with your emulator to the phone: %1$s/dump, or anywhere in Download or Documents, on %2$s (the setup "
                + "finds them; Settings > Game folder picks Internal storage or an SD card). The setup moves them into "
                + "the game's folder on %2$s (no copy when they are on the same storage), translates the game's code "
                + "and shaders and compiles them here: about 30 to 60 minutes and 6 GB of free space in Internal "
                + "storage. Keep the phone charging. You can leave this screen: the setup goes on in the background, "
                + "its progress in the notification; if it stops, Start setup carries on where it left off. One small "
                + "file is downloaded (the Kraken decoder's source, which may not ship in the APK); nothing leaves the "
                + "phone.\n\nFaster: a computer that has set the game up builds it for the phone in a few minutes and "
                + "copies it over USB (the desktop launcher's Send to my phone).", DataCheck.TITLE, where));
        if (setup == null) {
            if (!problemKnown) {
                status.setText(Tr.t("Looking for the game files…"));
                status.setTextColor(Ui.TEXT);
            } else {
                status.setText(problem == null ? Tr.f("Ready to start · game files found in %s", dumpAt)
                        : Tr.f("Not yet: %s", problem));
                status.setTextColor(problem == null ? Ui.TEXT : Ui.RED);
            }
            bar.setProgress(0);
            log.setText("");
            action.setText(Tr.t("Start setup"));
            action.setAlpha(problemKnown && problem == null ? 1f : 0.55f);
            return;
        }
        synchronized (setup) {
            StringBuilder b = new StringBuilder();
            int from = Math.max(0, setup.lines.size() - 60);
            for (int i = from; i < setup.lines.size(); i++) b.append(setup.lines.get(i)).append('\n');
            log.setText(b);
            if (setup.running) {
                String p = setup.phase;
                if (setup.total > 0) p += " · " + setup.done + " / " + setup.total;
                status.setText(p);
                status.setTextColor(Ui.TEXT);
                bar.setIndeterminate(setup.total <= 0);
                if (setup.total > 0) bar.setProgress((int) (1000L * setup.done / setup.total));
                action.setText(Tr.t("Stop"));
            } else if (setup.ok) {
                status.setText(Tr.t("Done: the game is ready"));
                status.setTextColor(Ui.GREEN);
                bar.setIndeterminate(false);
                bar.setProgress(1000);
                action.setText(Tr.t("Back to the launcher"));
            } else {
                status.setText(setup.error != null ? setup.error : Tr.t("Stopped"));
                status.setTextColor(Ui.RED);
                bar.setIndeterminate(false);
                action.setText(Tr.t("Start setup"));
            }
            action.setAlpha(1f);
        }
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BUTTON_A && e.getAction() == KeyEvent.ACTION_UP) {
            View f = getCurrentFocus();
            (f != null ? f : action).performClick();
            return true;
        }
        if (e.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B && e.getAction() == KeyEvent.ACTION_UP) {
            back();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }
}
