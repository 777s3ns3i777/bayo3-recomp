package io.github.bayonetta3recomp;

import android.app.Activity;
import android.app.AlertDialog;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

// A file browser over every storage the phone has mounted (Internal storage, SD cards, USB drives), as the app has
// all-files access: folders and the files with one of the given endings, picked with touch or a controller. Real paths
// come back, so the NSP import reads the files where they are (no copy, any size).
final class FilePicker {
    interface Picked { void picked(File f); }

    private final Activity a;
    private final String title;
    private final String[] endings;
    private final Picked cb;

    private FilePicker(Activity a, String title, String[] endings, Picked cb) {
        this.a = a;
        this.title = title;
        this.endings = endings;
        this.cb = cb;
    }

    /** Opens at `start`'s folder when it still exists, else at the list of storages. */
    static void show(Activity a, String title, String[] endings, File start, Picked cb) {
        FilePicker p = new FilePicker(a, title, endings, cb);
        File dir = start != null ? (start.isDirectory() ? start : start.getParentFile()) : null;
        if (dir != null && dir.isDirectory()) p.open(dir);
        else p.volumes();
    }

    private void volumes() {
        final List<Storage.Volume> vols = Storage.volumes(a);
        String[] names = new String[vols.size()];
        for (int i = 0; i < names.length; i++) {
            Storage.Volume v = vols.get(i);
            names[i] = "▣  " + v.name + "  ·  " + DataCheck.size(v.free()) + " " + Tr.t("free");
        }
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setItems(names, (d, w) -> open(vols.get(w).dir))
                .setNegativeButton(Tr.t("Cancel"), null)
                .show();
    }

    private boolean wanted(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        for (String e : endings) if (n.endsWith(e)) return true;
        return false;
    }

    private Storage.Volume volumeTop(File dir) {
        for (Storage.Volume v : Storage.volumes(a)) if (v.dir.equals(dir)) return v;
        return null;
    }

    private void open(final File dir) {
        File[] kids = dir.listFiles();
        final List<File> items = new ArrayList<>();
        if (kids != null) {
            Arrays.sort(kids, new Comparator<File>() {
                @Override public int compare(File x, File y) {
                    if (x.isDirectory() != y.isDirectory()) return x.isDirectory() ? -1 : 1;
                    return x.getName().compareToIgnoreCase(y.getName());
                }
            });
            for (File k : kids) {
                if (k.getName().startsWith(".")) continue;
                if (k.isDirectory() || wanted(k)) items.add(k);
            }
        }
        final boolean top = volumeTop(dir) != null;
        List<String> names = new ArrayList<>();
        names.add(top ? "⤴  " + Tr.t("All storage") : "⤴  ..");
        for (File k : items)
            names.add(k.isDirectory() ? "▸  " + k.getName() : "•  " + k.getName() + "   " + DataCheck.size(k.length()));
        Storage.Volume v = Storage.volumeOf(a, dir);
        String where = v != null ? v.name + dir.getAbsolutePath().substring(v.dir.getAbsolutePath().length())
                : dir.getAbsolutePath();
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title + "\n" + where)
                .setItems(names.toArray(new String[0]), (d, w) -> {
                    if (w == 0) {
                        if (top || dir.getParentFile() == null) volumes();
                        else open(dir.getParentFile());
                        return;
                    }
                    File f = items.get(w - 1);
                    if (f.isDirectory()) open(f);
                    else cb.picked(f);
                })
                .setNegativeButton(Tr.t("Cancel"), null)
                .show();
    }
}
