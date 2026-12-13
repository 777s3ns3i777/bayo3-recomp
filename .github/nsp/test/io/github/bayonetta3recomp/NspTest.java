package io.github.bayonetta3recomp;
import java.io.File;
public class NspTest {
    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]);
        NspExtract.Keys k = NspExtract.Keys.load(new File(dir, "prod.keys"), null);
        NspExtract.Package base = NspExtract.inspect(new File(dir, "base.nsp"), k);
        NspExtract.Package upd = NspExtract.inspect(new File(dir, "update.nsp"), k);
        System.out.println("base patch=" + base.patch + " v" + base.versionName() + "; update patch=" + upd.patch + " v" + upd.versionName());
        NspExtract.Progress p = new NspExtract.Progress() {
            public void at(String ph, long d, long t) {}
            public boolean cancelled() { return false; }
        };
        NspExtract.extract(base, null, new File(dir, "got/base"), p);
        NspExtract.extract(base, upd, new File(dir, "got/update"), p);
        System.out.println("romfs bytes " + NspExtract.romfsBytes(base, upd));
    }
}
