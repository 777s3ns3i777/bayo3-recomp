package io.github.bayonetta3recomp;

import android.content.Context;
import android.os.StatFs;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// The NSP import's run (NspExtract.java does the work): finds the player's Bayonetta 3 NSPs (base game and update) and
// their prod.keys in the same places the setup looks for an extraction, and writes exefs/ and romfs/ into the game
// folder's dump/, where the setup finds them. It works in dump/.nsp-import (the setup's search skips dot folders, so a
// half-done import is never taken for a dump) and renames it into place at the end. One run at a time, like Setup.
final class NspImport {
    interface Listener { void changed(); }

    private static NspImport current;

    final List<String> lines = new ArrayList<>();
    String phase = "Starting";
    long done, total;
    boolean running = true, ok;
    String error;
    private volatile boolean cancelled;
    private Listener listener;

    static synchronized NspImport current() { return current; }

    static synchronized NspImport start(Context c) {
        if (current != null && current.running) return current;
        current = new NspImport();
        final NspImport s = current;
        final Context app = c.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { s.run(app); }
        }, "b3-nsp-import");
        t.start();
        return s;
    }

    synchronized void listen(Listener l) { listener = l; }

    void cancel() { cancelled = true; }

    private void changed() {
        Listener l;
        synchronized (this) { l = listener; }
        if (l != null) l.changed();
    }

    private void log(String s) {
        synchronized (this) {
            lines.add(s);
            if (lines.size() > 400) lines.remove(0);
        }
        changed();
    }

    // ---- the files picked in the import screen (FilePicker), kept between runs ----

    static final String BASE = "base", UPDATE = "update", KEYS = "keys", TITLE_KEYS = "title_keys";

    static File chosen(Context c, String what) {
        String p = c.getSharedPreferences("nsp_import", Context.MODE_PRIVATE).getString(what, null);
        return p != null ? new File(p) : null;
    }

    static void choose(Context c, String what, File f) {
        c.getSharedPreferences("nsp_import", Context.MODE_PRIVATE).edit()
                .putString(what, f != null ? f.getAbsolutePath() : null).apply();
    }

    // What the import will use: the picked file when it is still there, else what the search found (null: none).
    static File use(Context c, String what, Found f) {
        File x = chosen(c, what);
        if (x != null && x.isFile()) return x;
        if (f == null) return null;
        if (what.equals(KEYS)) return f.keys;
        if (what.equals(TITLE_KEYS)) return f.titleKeys;
        return null;  // NSPs: the search's are told apart by reading them (pick)
    }

    // ---- finding the files ----

    static final class Found {
        final List<File> nsps = new ArrayList<>();
        File keys, titleKeys;
    }

    private static List<File> roots(Context c) {
        List<File> roots = new ArrayList<>();
        File target = DataCheck.target(c);
        roots.add(new File(target, "dump"));
        roots.add(target);
        List<Storage.Volume> vols = Storage.volumes(c);
        for (Storage.Volume v : vols) {
            roots.add(new File(v.gameFolder(), "dump"));
            roots.add(v.gameFolder());
            roots.add(new File(v.dir, "Download"));
            roots.add(new File(v.dir, "Documents"));
            roots.add(new File(v.dir, "switch"));
            roots.add(v.dir);
        }
        return roots;
    }

    static Found find(Context c) {
        Found f = new Found();
        List<String> seen = new ArrayList<>();
        for (File r : roots(c)) scan(r, 0, f, seen);
        return f;
    }

    private static void scan(File dir, int depth, Found f, List<String> seen) {
        if (dir == null || !dir.isDirectory()) return;
        String key = dir.getAbsolutePath();
        if (seen.contains(key)) return;
        seen.add(key);
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String n = k.getName().toLowerCase(Locale.ROOT);
            if (k.isFile()) {
                if ((n.endsWith(".nsp") || n.endsWith(".xci")) && !f.nsps.contains(k)) f.nsps.add(k);
                else if ((n.equals("prod.keys") || n.equals("keys.txt")) && f.keys == null) f.keys = k;
                else if (n.equals("title.keys") && f.titleKeys == null) f.titleKeys = k;
            }
        }
        if (depth >= 2) return;
        for (File k : kids) {
            String n = k.getName();
            if (k.isDirectory() && !n.startsWith(".") && !n.equalsIgnoreCase("Android")) scan(k, depth + 1, f, seen);
        }
    }

    static final class Pick {
        NspExtract.Package base, update;
        final List<String> notes = new ArrayList<>();
        String problem;

        void close() {
            if (base != null) base.close();
            if (update != null) update.close();
        }
    }

    // Which NSP is the base game and which the newest update; the problem in plain words when it cannot go ahead.
    static Pick pick(Context c, Found f) {
        Pick p = new Pick();
        f.keys = use(c, KEYS, f);
        f.titleKeys = use(c, TITLE_KEYS, f);
        File pickedBase = use(c, BASE, null), pickedUpdate = use(c, UPDATE, null);
        if (pickedBase != null || pickedUpdate != null) {  // the picked NSPs first; the search's only for what is left
            List<File> order = new ArrayList<>();
            if (pickedBase != null) order.add(pickedBase);
            if (pickedUpdate != null) order.add(pickedUpdate);
            if (pickedBase == null || pickedUpdate == null)  // both picked: no other NSP is read
                for (File n : f.nsps) if (!order.contains(n)) order.add(n);
            f.nsps.clear();
            f.nsps.addAll(order);
        }
        if (f.keys == null) {
            p.problem = Tr.t("prod.keys not found: choose it with Choose next to Keys (dumped from your own Switch "
                    + "with Lockpick_RCM).");
            return p;
        }
        NspExtract.Keys k;
        try {
            k = NspExtract.Keys.load(f.keys, f.titleKeys);
        } catch (IOException e) {
            p.problem = e.getMessage();
            return p;
        }
        p.notes.add(Tr.f("Keys: %s", f.keys.getAbsolutePath()));
        for (File nsp : f.nsps) {
            List<NspExtract.Package> pkgs;
            try {
                pkgs = NspExtract.inspectAll(nsp, k);  // an XCI can hold the base game and an update
            } catch (IOException e) {
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (!m.contains("no Bayonetta 3 program")) p.notes.add(nsp.getName() + ": " + m);
                continue;
            }
            boolean hasBase = false, hasPatch = false;
            for (NspExtract.Package pkg : pkgs) {
                hasBase |= !pkg.patch;
                hasPatch |= pkg.patch;
            }
            p.notes.add(Tr.f("%s (%s):", nsp.getName(), hasBase && hasPatch ? Tr.t("base game and update")
                    : hasPatch ? Tr.t("update") : Tr.t("base game")));
            p.notes.addAll(pkgs.get(0).info);
            if (nsp.equals(pickedBase) && !hasBase) p.notes.add(Tr.f("%s is an update, not the base game", nsp.getName()));
            if (nsp.equals(pickedUpdate) && !hasPatch)
                p.notes.add(Tr.f("%s holds no update (it is the base game)", nsp.getName()));
            for (NspExtract.Package pkg : pkgs) {
                if (!pkg.patch) {
                    // a base game picked by hand wins over others the search found
                    if (p.base == null && (pickedBase == null || nsp.equals(pickedBase))) {
                        p.base = pkg;
                        p.notes.add(Tr.f("Base game: %s", nsp.getAbsolutePath()));
                    } else pkg.close();
                } else if (pickedUpdate != null && !nsp.equals(pickedUpdate)) {
                    pkg.close();  // an update picked by hand wins over others (an XCI's own included)
                } else if (p.update == null || pkg.version > p.update.version) {
                    if (p.update != null) p.update.close();
                    p.update = pkg;
                } else pkg.close();
            }
        }
        if (p.update != null)
            p.notes.add(Tr.f("Update %s: %s", p.update.versionName(), p.update.file.getAbsolutePath()));
        if (p.base == null) {
            p.problem = f.nsps.isEmpty() ? Tr.t("no .nsp or .xci files found: choose the base game with Choose.")
                    : Tr.t("no Bayonetta 3 base game among the .nsp and .xci files found (an update alone is not "
                    + "enough).");
        } else if (p.update == null) {
            p.problem = Tr.t("no update found: the game needs update 1.2.0. Choose its NSP (or an XCI that has it) "
                    + "next to Update.");
        }  // which update it is shows in its ExeFS: the setup's own check (b3_dump.py) asks for 1.2.0 there
        return p;
    }

    static File out(Context c) { return new File(DataCheck.target(c), "dump"); }

    // ---- the run ----

    private void run(Context c) {
        Pick p = null;
        try {
            setPhase("Looking for the NSP files and keys");
            Found f = find(c);
            p = pick(c, f);
            for (String n : p.notes) log(n);
            if (p.problem != null) throw new IOException(p.problem);
            File dump = out(c);
            File exe = new File(dump, "exefs"), rom = new File(dump, "romfs");
            if (exe.exists() || rom.exists())
                throw new IOException(Tr.f("%s already has exefs or romfs: move them away first (the setup would use "
                        + "those).", dump.getAbsolutePath()));
            File work = new File(dump, ".nsp-import");
            if (!work.isDirectory() && !work.mkdirs()) throw new IOException("cannot create " + work);

            setPhase("Reading the RomFS");
            long need = NspExtract.romfsBytes(p.base, p.update) - Storage.size(work);
            long free = new StatFs(work.getPath()).getAvailableBytes();
            log(Tr.f("Needs %s, %s free", DataCheck.size(Math.max(0, need)), DataCheck.size(free)));
            if (need > free - (512L << 20))
                throw new IOException(Tr.f("not enough space: %s more is needed on %s (the NSP files can be deleted "
                        + "after the import).", DataCheck.size(need - free + (512L << 20)), Setup.where(c)));

            final String[] lastFile = {""};
            NspExtract.extract(p.base, p.update, work, new NspExtract.Progress() {
                @Override public void at(String what, long d, long t) {
                    synchronized (NspImport.this) {
                        done = d;
                        total = t;
                        phase = Tr.t("Extracting");
                    }
                    if (!what.equals(lastFile[0])) {
                        lastFile[0] = what;
                        log(what);
                    } else changed();
                }
                @Override public boolean cancelled() { return cancelled; }
            });
            if (!new File(work, "exefs").renameTo(exe) || !new File(work, "romfs").renameTo(rom))
                throw new IOException("could not move the result into " + dump);
            Storage.deleteTree(work);
            log(Tr.f("Done: %s", dump.getAbsolutePath()));
            synchronized (this) {
                ok = true;
                phase = Tr.t("Done");
            }
        } catch (Exception e) {
            synchronized (this) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            log("ERROR: " + e);
            for (StackTraceElement t : e.getStackTrace()) {  // where, for a report
                if (!t.getClassName().startsWith("io.github.bayonetta3recomp")) continue;
                log("  at " + t.getClassName().substring(26) + "." + t.getMethodName() + ":" + t.getLineNumber());
            }
        } finally {
            if (p != null) p.close();
            synchronized (this) { running = false; }
            changed();
        }
    }

    private void setPhase(String s) {
        synchronized (this) { phase = Tr.t(s); }
        log(Tr.t(s));
    }
}
