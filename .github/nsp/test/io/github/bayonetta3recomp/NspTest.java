package io.github.bayonetta3recomp;

import java.io.File;
import java.util.List;

// Runs NspExtract on the files gen_test_nsp.py makes; nsp-build.yml then compares got/ with expect/.
public class NspTest {
    static final NspExtract.Progress P = new NspExtract.Progress() {
        public void at(String ph, long d, long t) {}
        public boolean cancelled() { return false; }
    };

    static NspExtract.Package pick(List<NspExtract.Package> all, boolean patch) {
        for (NspExtract.Package p : all) if (p.patch == patch) return p;
        throw new IllegalStateException((patch ? "no update" : "no base game") + " found");
    }

    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]);
        NspExtract.Keys k = NspExtract.Keys.load(new File(dir, "prod.keys"), null);
        NspExtract.Package base = NspExtract.inspect(new File(dir, "base.nsp"), k);
        NspExtract.Package upd = NspExtract.inspect(new File(dir, "update.nsp"), k);
        System.out.println("nsp: base patch=" + base.patch + " " + base.versionName() + "; update patch=" + upd.patch
                + " " + upd.versionName());
        NspExtract.extract(base, null, new File(dir, "got/base"), P);
        NspExtract.extract(base, upd, new File(dir, "got/update"), P);

        for (String x : new String[] {"game.xci", "game_keyarea.xci"}) {  // base game and update in one XCI
            List<NspExtract.Package> all = NspExtract.inspectAll(new File(dir, x), k);
            NspExtract.Package b = pick(all, false), u = pick(all, true);
            System.out.println(x + ": " + all.size() + " programs, update " + u.versionName());
            NspExtract.extract(b, u, new File(dir, "got/" + x), P);
            for (NspExtract.Package p : all) p.close();
        }
        NspExtract.Package bx = NspExtract.inspect(new File(dir, "base_only.xci"), k);  // XCI base + NSP update
        NspExtract.extract(bx, upd, new File(dir, "got/mixed"), P);
        System.out.println("ok");
    }
}
