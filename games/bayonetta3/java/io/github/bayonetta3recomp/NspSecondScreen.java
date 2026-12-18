package io.github.bayonetta3recomp;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

// The NSP import's file choices on a second screen (dual-screen handhelds such as the AYN Thor): the four rows (base
// game, update, prod.keys, title.keys) and, after Choose, a file browser over every storage, all on that screen, so the
// main screen keeps the status, the log and the buttons. Touch works there; a controller still has the main screen.
// open() gives null when there is no second screen, and the import screen then shows the rows itself (FilePicker).
final class NspSecondScreen extends Presentation {
    interface Changed { void changed(); }

    private static final String[][] ROWS = {
            {NspImport.BASE, "Base game", ".nsp .xci"},
            {NspImport.UPDATE, "Update 1.2.0", ".nsp .xci"},
            {NspImport.KEYS, "prod.keys", ".keys .txt"},
            {NspImport.TITLE_KEYS, "title.keys (if needed)", ".keys .txt"},
    };

    private final Activity owner;
    private final Changed changed;
    private LinearLayout body;
    private boolean locked;

    static Display secondDisplay(Activity a) {
        DisplayManager dm = a.getSystemService(DisplayManager.class);
        if (dm == null) return null;
        Display cur = a.getWindowManager().getDefaultDisplay();  // getDisplay() is API 30; this app runs from 29
        int here = cur != null ? cur.getDisplayId() : Display.DEFAULT_DISPLAY;
        for (Display d : dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION))
            if (d.getDisplayId() != here) return d;
        for (Display d : dm.getDisplays())
            if (d.getDisplayId() != here && d.getState() != Display.STATE_OFF) return d;
        return null;
    }

    static NspSecondScreen open(Activity a, Changed changed) {
        Display d = secondDisplay(a);
        if (d == null) return null;
        try {
            NspSecondScreen s = new NspSecondScreen(a, d, changed);
            s.show();
            return s;
        } catch (Exception e) {  // the display went away, or the system refused the window: one screen then
            return null;
        }
    }

    private NspSecondScreen(Activity a, Display d, Changed changed) {
        super(a, d);
        owner = a;
        this.changed = changed;
    }

    private int dp(float v) { return Ui.dp(getContext(), v); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (getWindow() != null) getWindow().setBackgroundDrawable(new ColorDrawable(Ui.BG));
        body = new LinearLayout(getContext());
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(16), dp(22), dp(16));
        setContentView(body);
        rows();
    }

    /** While the import runs the choices stay as they are. */
    void lock(boolean on) {
        if (locked == on) return;
        locked = on;
        rows();
    }

    void refresh() { if (body != null && body.getTag() == null) rows(); }

    // ---- the four rows ----

    private void rows() {
        if (body == null) return;
        body.setTag(null);
        body.removeAllViews();
        Context c = getContext();
        body.addView(Ui.text(c, Tr.t("Bayonetta 3 · NSP / XCI files"), 20, Ui.TEXT, true));
        TextView hint = Ui.text(c, locked ? Tr.t("Importing: the files stay as chosen until it ends.")
                : Tr.t("Choose your own base game (NSP or XCI), its update (NSP, or the XCI if it carries it) and your prod.keys, from any storage. Not chosen: "
                + "looked for in Download, Documents and the switch folder. Then Import NSP on the main screen."),
                13, Ui.MUTED, false);
        hint.setPadding(0, dp(6), 0, dp(12));
        body.addView(hint);
        ScrollView sv = new ScrollView(c);
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        body.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        for (final String[] r : ROWS) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setBackground(Ui.rect(c, Ui.alpha(Ui.PANEL, 0xe0), Ui.LINE, 1, 12));
            LinearLayout head = new LinearLayout(c);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(Ui.text(c, Tr.t(r[1]), 15, Ui.TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
            TextView choose = Ui.button(c, Tr.t("Choose"), false);
            choose.setOnClickListener(v -> {
                if (!locked) {
                    File start = NspImport.chosen(owner, r[0]);
                    if (start == null) start = NspImport.chosen(owner, NspImport.BASE);
                    browse(r, start != null ? start.getParentFile() : null);
                }
            });
            head.addView(choose);
            TextView clear = Ui.button(c, "✕", false);
            clear.setOnClickListener(v -> {
                if (locked) return;
                NspImport.choose(owner, r[0], null);
                rows();
                changed.changed();
            });
            LinearLayout.LayoutParams xl = new LinearLayout.LayoutParams(-2, -2);
            xl.leftMargin = dp(8);
            head.addView(clear, xl);
            row.addView(head);
            File f = NspImport.chosen(owner, r[0]);
            boolean there = f != null && f.isFile();
            TextView val = Ui.text(c, there ? f.getAbsolutePath() + "  ·  " + DataCheck.size(f.length())
                    : f != null ? Tr.t("Missing: ") + f.getAbsolutePath() : Tr.t("Not chosen · looked for automatically"),
                    13, there ? Ui.MUTED : f != null ? Ui.RED : Ui.FAINT, false);
            val.setPadding(0, dp(4), 0, 0);
            row.addView(val);
            if (locked) row.setAlpha(0.6f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(8);
            list.addView(row, lp);
        }
    }

    // ---- the file browser ----

    private void browse(final String[] r, final File dir) {
        if (body == null) return;
        body.setTag("browsing");  // refresh() leaves an open browser alone
        body.removeAllViews();
        Context c = getContext();
        final String[] endings = r[2].split(" ");
        LinearLayout head = new LinearLayout(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(c, Tr.f("Choose: %s", Tr.t(r[1])), 18, Ui.TEXT, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView cancel = Ui.button(c, Tr.t("Cancel"), false);
        cancel.setOnClickListener(v -> rows());
        head.addView(cancel);
        body.addView(head);

        final List<Storage.Volume> vols = Storage.volumes(owner);
        boolean atTop = dir == null || !dir.isDirectory();
        String where = Tr.t("All storage");
        if (!atTop) {
            Storage.Volume v = Storage.volumeOf(owner, dir);
            where = v != null ? v.name + dir.getAbsolutePath().substring(v.dir.getAbsolutePath().length())
                    : dir.getAbsolutePath();
        }
        TextView path = Ui.text(c, where, 13, Ui.MUTED, false);
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.START);
        path.setPadding(0, dp(6), 0, dp(8));
        body.addView(path);

        ScrollView sv = new ScrollView(c);
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        body.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        if (atTop) {
            for (final Storage.Volume v : vols)
                item(list, "▣  " + v.name + "   " + DataCheck.size(v.free()) + " " + Tr.t("free"), true,
                        x -> browse(r, v.dir));
            return;
        }
        boolean volumeTop = false;
        for (Storage.Volume v : vols) volumeTop |= v.dir.equals(dir);
        final File up = volumeTop ? null : dir.getParentFile();
        item(list, "⤴  " + (up == null ? Tr.t("All storage") : ".."), true, x -> browse(r, up));
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, (x, y) -> x.isDirectory() != y.isDirectory() ? (x.isDirectory() ? -1 : 1)
                : x.getName().compareToIgnoreCase(y.getName()));
        List<File> files = new ArrayList<>();
        for (File k : kids) {
            if (k.getName().startsWith(".")) continue;
            if (k.isDirectory()) {
                item(list, "▸  " + k.getName(), true, x -> browse(r, k));
            } else {
                String n = k.getName().toLowerCase(Locale.ROOT);
                for (String e : endings) if (n.endsWith(e)) { files.add(k); break; }
            }
        }
        for (final File f : files)
            item(list, "•  " + f.getName() + "   " + DataCheck.size(f.length()), false, x -> {
                NspImport.choose(owner, r[0], f);
                rows();
                changed.changed();
            });
        if (files.isEmpty() && kids.length == 0)
            list.addView(Ui.text(c, Tr.t("(empty)"), 13, Ui.FAINT, false));
    }

    private interface Tap { void tap(View v); }

    private void item(LinearLayout list, String label, boolean folder, final Tap t) {
        Context c = getContext();
        TextView v = Ui.text(c, label, 15, folder ? Ui.TEXT : Ui.CYAN, !folder);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        v.setPadding(dp(14), dp(12), dp(14), dp(12));
        v.setBackground(Ui.states(c, Ui.alpha(Ui.PANEL, 0xc0), Ui.LINE, Ui.alpha(Ui.CYAN, 0x40), Ui.CYAN, 10));
        Ui.focusable(v);
        v.setOnClickListener(t::tap);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(6);
        list.addView(v, lp);
    }
}
