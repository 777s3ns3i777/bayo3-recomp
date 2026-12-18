package io.github.bayonetta3recomp;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// NSP import (added by Ernest Green): the player's own Bayonetta 3 NSP (the base game) and the 1.2.0 update NSP, with
// the player's own prod.keys, become the same exefs/ and romfs/ folders an emulator's Extract Data writes, so the setup
// takes them as it takes any extraction (tools/b3_dump.py still checks the version and the RomFS).
//
//   NSP     a PFS0 holding NCAs and tickets (.tik: the title key, encrypted with titlekek_XX)
//   NCA     header (0xC00) in AES-XTS with header_key, Nintendo's big-endian sector tweak; sections in AES-CTR with the
//           key area's key (key_area_key_application_XX) or, with a rights ID, the ticket's title key
//   ExeFS   section 0 of the program NCA: a PFS0 behind a SHA-256 hash table
//   RomFS   section 1: IVFC levels, the last one the RomFS. In the update's program NCA it is a patch (BKTR): an
//           indirect table maps the patched RomFS onto the base game's section or the update's own data, which is in
//           AES-CTR-EX (the counter's generation per subsection)
// Only common tickets: a personalized ticket needs the console's own RSA key. Nothing here is written anywhere but
// the output folder; the keys are read, never copied.
final class NspExtract {
    static final long TITLE_ID = 0x01004A4010FEA000L;

    interface Progress {
        void at(String phase, long done, long total);
        boolean cancelled();
    }

    // ---- keys ----

    static final class Keys {
        byte[] header;                       // 32 bytes: data key, tweak key
        final byte[][] kaek = new byte[64][]; // key_area_key_application_XX
        final byte[][] titlekek = new byte[64][];
        final Map<String, byte[]> titleKeys = new HashMap<>();  // title.keys: rights ID -> decrypted title key

        static Keys load(File prod, File title) throws IOException {
            Keys k = new Keys();
            for (Map.Entry<String, byte[]> e : parse(prod).entrySet()) {
                String n = e.getKey();
                if (n.equals("header_key")) k.header = e.getValue();
                else if (n.startsWith("key_area_key_application_")) k.kaek[idx(n)] = e.getValue();
                else if (n.startsWith("titlekek_")) k.titlekek[idx(n)] = e.getValue();
            }
            if (title != null && title.isFile()) k.titleKeys.putAll(parse(title));
            if (k.header == null || k.header.length != 32)
                throw new IOException(prod.getName() + " has no header_key: dump the keys again with Lockpick_RCM");
            return k;
        }

        private static int idx(String n) {
            try {
                int i = Integer.parseInt(n.substring(n.lastIndexOf('_') + 1), 16);
                return i >= 0 && i < 64 ? i : 63;
            } catch (NumberFormatException e) {
                return 63;
            }
        }

        static Map<String, byte[]> parse(File f) throws IOException {
            Map<String, byte[]> out = new HashMap<>();
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                for (String line; (line = r.readLine()) != null; ) {
                    int eq = line.indexOf('=');
                    if (eq < 0) continue;
                    String name = line.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                    String hex = line.substring(eq + 1).trim();
                    byte[] v = hex(hex);
                    if (v != null) out.put(name, v);
                }
            }
            return out;
        }
    }

    static byte[] hex(String s) {
        if (s.length() % 2 != 0 || s.isEmpty()) return null;
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16), lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            b[i] = (byte) (hi << 4 | lo);
        }
        return b;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }

    // ---- little helpers ----

    static long u64(byte[] b, int o) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = v << 8 | (b[o + i] & 0xff);
        return v;
    }

    static long u32(byte[] b, int o) {
        return (b[o] & 0xffL) | (b[o + 1] & 0xffL) << 8 | (b[o + 2] & 0xffL) << 16 | (b[o + 3] & 0xffL) << 24;
    }

    static byte[] ecb(byte[] key, byte[] data, boolean encrypt) throws IOException {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(data);
        } catch (Exception e) {
            throw new IOException("AES: " + e.getMessage(), e);
        }
    }

    // AES-128-XTS decryption with the sector number as a big-endian tweak (Nintendo's NCA header).
    static byte[] xtsDecrypt(byte[] key32, byte[] data, long firstSector, int sectorSize) throws IOException {
        try {
            Cipher dk = Cipher.getInstance("AES/ECB/NoPadding"), tk = Cipher.getInstance("AES/ECB/NoPadding");
            dk.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key32, 0, 16, "AES"));
            tk.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key32, 16, 16, "AES"));
            byte[] out = new byte[data.length];
            byte[] blk = new byte[16];
            for (int s = 0; s * sectorSize < data.length; s++) {
                byte[] tweak = new byte[16];
                long n = firstSector + s;
                for (int i = 15; i >= 8; i--) {
                    tweak[i] = (byte) n;
                    n >>>= 8;
                }
                byte[] t = tk.doFinal(tweak);
                for (int o = s * sectorSize; o < Math.min(data.length, (s + 1) * sectorSize); o += 16) {
                    for (int i = 0; i < 16; i++) blk[i] = (byte) (data[o + i] ^ t[i]);
                    byte[] p = dk.doFinal(blk);
                    for (int i = 0; i < 16; i++) out[o + i] = (byte) (p[i] ^ t[i]);
                    int carry = 0;  // t *= x in GF(2^128), little-endian bytes
                    for (int i = 0; i < 16; i++) {
                        int v = (t[i] & 0xff) << 1 | carry;
                        carry = (t[i] & 0x80) != 0 ? 1 : 0;
                        t[i] = (byte) v;
                    }
                    if (carry != 0) t[0] ^= (byte) 0x87;
                }
            }
            return out;
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("AES-XTS: " + e.getMessage(), e);
        }
    }

    // ---- storages ----

    interface Source {
        void read(long off, byte[] b, int o, int n) throws IOException;
    }

    static byte[] read(Source s, long off, int n) throws IOException {
        byte[] b = new byte[n];
        s.read(off, b, 0, n);
        return b;
    }

    static String gb(long n) {
        return n >= (1L << 30) ? String.format(Locale.ROOT, "%.2f GB", n / 1073741824.0)
                : String.format(Locale.ROOT, "%.1f MB", n / 1048576.0);
    }

    static final class FileSource implements Source, Closeable {
        final RandomAccessFile raf;
        final String name;
        final long length;
        FileSource(File f) throws IOException {
            raf = new RandomAccessFile(f, "r");
            name = f.getName();
            length = raf.length();
        }
        @Override public synchronized void read(long off, byte[] b, int o, int n) throws IOException {
            if (off < 0 || off + n > length)
                throw new IOException(String.format(Locale.ROOT, "%s is %s long, but a read at offset %d needs %s: the "
                        + "file is incomplete or damaged (copy it again, or dump it again)", name, gb(length), off,
                        gb(off + n)));
            raf.seek(off);
            raf.readFully(b, o, n);
        }
        @Override public void close() throws IOException { raf.close(); }
    }

    static Source sub(final Source s, final long base) {
        return new Source() {
            @Override public void read(long off, byte[] b, int o, int n) throws IOException { s.read(base + off, b, o, n); }
        };
    }

    // ---- PFS0 ----

    static final class Entry {
        final String name;
        final long offset, size;  // offset in the source the PFS0 was read from
        Entry(String name, long offset, long size) { this.name = name; this.offset = offset; this.size = size; }
    }

    static List<Entry> pfs0(Source s, long base) throws IOException {
        byte[] h = read(s, base, 16);
        if (h[0] != 'P' || h[1] != 'F' || h[2] != 'S' || h[3] != '0') throw new IOException("not a PFS0 (NSP) container");
        int count = (int) u32(h, 4), strSize = (int) u32(h, 8);
        if (count < 0 || count > 10000 || strSize < 0 || strSize > (1 << 20)) throw new IOException("bad PFS0 header");
        byte[] t = read(s, base + 16, count * 0x18 + strSize);
        long data = base + 16 + count * 0x18L + strSize;
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int e = i * 0x18;
            int so = count * 0x18 + (int) u32(t, e + 16);
            int end = so;
            while (end < t.length && t[end] != 0) end++;
            out.add(new Entry(new String(t, so, end - so, StandardCharsets.UTF_8), data + u64(t, e), u64(t, e + 8)));
        }
        return out;
    }

    // ---- tickets ----

    // Rights ID (hex) -> encrypted title key, from the NSP's common tickets.
    static void ticket(Source s, Entry e, Map<String, byte[]> out) throws IOException {
        byte[] t = read(s, e.offset, (int) Math.min(e.size, 0x400));
        long type = u32(t, 0);
        int sig;
        if (type == 0x10000 || type == 0x10003) sig = 0x200 + 0x3c;
        else if (type == 0x10001 || type == 0x10004) sig = 0x100 + 0x3c;
        else if (type == 0x10002 || type == 0x10005) sig = 0x3c + 0x40;
        else throw new IOException(e.name + ": unknown ticket signature");
        int d = 4 + sig;
        if (t.length < d + 0x170) throw new IOException(e.name + ": short ticket");
        if (t[d + 0x141] != 0)
            throw new IOException(e.name + " is a personalized ticket (tied to one console's account): dump the game "
                    + "again with nxdumptool and \"remove console specific data\" on, or put the key in title.keys");
        out.put(hex(Arrays.copyOfRange(t, d + 0x160, d + 0x170)), Arrays.copyOfRange(t, d + 0x40, d + 0x50));
    }

    // ---- NCA ----

    static final class Nca {
        final Source file;
        final long base;
        final String name;
        byte[] hdr;
        int contentType, keyGen;
        long programId;
        byte[] rightsId, key;
        final long[] start = new long[4], end = new long[4];
        final byte[][] fs = new byte[4][];

        Nca(Source file, long base, String name) { this.file = file; this.base = base; this.name = name; }

        void open(Keys k, Map<String, byte[]> tickets) throws IOException {
            hdr = xtsDecrypt(k.header, read(file, base, 0xC00), 0, 0x200);
            String magic = new String(hdr, 0x200, 4, StandardCharsets.US_ASCII);
            if (!magic.equals("NCA3"))
                throw new IOException(name + ": " + (magic.startsWith("NCA") ? magic + " is not supported"
                        : "the header does not decrypt: is header_key in prod.keys from your console?"));
            contentType = hdr[0x205] & 0xff;
            programId = u64(hdr, 0x210);
            int gen = Math.max(hdr[0x206] & 0xff, hdr[0x220] & 0xff);
            keyGen = gen > 0 ? gen - 1 : 0;
            rightsId = Arrays.copyOfRange(hdr, 0x230, 0x240);
            for (int i = 0; i < 4; i++) {
                start[i] = u32(hdr, 0x240 + i * 0x10) * 0x200;
                end[i] = u32(hdr, 0x244 + i * 0x10) * 0x200;
                fs[i] = Arrays.copyOfRange(hdr, 0x400 + i * 0x200, 0x600 + i * 0x200);
            }
        }

        // The section key: the ticket's title key, else the key area's AES-CTR key. Only needed to read sections.
        void unlock(Keys k, Map<String, byte[]> tickets) throws IOException {
            boolean rights = false;
            for (byte b : rightsId) rights |= b != 0;
            if (rights) {
                String id = hex(rightsId);
                byte[] tk = k.titleKeys.get(id);
                if (tk == null) {
                    byte[] enc = tickets.get(id);
                    if (enc == null) throw new IOException(name + ": no ticket for rights ID " + id + " in the NSP (and "
                            + "not in title.keys)");
                    if (k.titlekek[keyGen] == null)
                        throw new IOException(String.format(Locale.ROOT, "prod.keys has no titlekek_%02x (the game needs a "
                                + "newer key set: dump the keys again on up-to-date firmware)", keyGen));
                    tk = ecb(k.titlekek[keyGen], enc, false);
                }
                key = tk;
            } else {
                int kai = hdr[0x207] & 0xff;
                if (kai != 0) throw new IOException(name + ": not an application key area");
                if (k.kaek[keyGen] == null)
                    throw new IOException(String.format(Locale.ROOT, "prod.keys has no key_area_key_application_%02x (dump "
                            + "the keys again on up-to-date firmware)", keyGen));
                key = ecb(k.kaek[keyGen], Arrays.copyOfRange(hdr, 0x300 + 0x20, 0x300 + 0x30), false);
            }
        }

        boolean present(int i) { return end[i] > start[i]; }
        int fsType(int i) { return fs[i][2] & 0xff; }
        int encType(int i) { return fs[i][4] & 0xff; }
        boolean isPatch() { return present(1) && fs[1][0x110] == 'B' && fs[1][0x111] == 'K' && fs[1][0x112] == 'T'
                && fs[1][0x113] == 'R'; }

        // `n` bytes at `off` from the section's start, decrypted with its counter (gen >= 0: the AES-CTR-EX generation).
        void readSection(int i, long off, byte[] b, int o, int n, long gen) throws IOException {
            if (n == 0) return;
            if (off < 0 || off + n > end[i] - start[i]) throw new IOException(name + ": read outside section " + i);
            long at = start[i] + off;
            int enc = encType(i);
            if (enc == 1) {
                file.read(base + at, b, o, n);
                return;
            }
            if (enc != 3 && enc != 4) throw new IOException(name + ": section " + i + " uses encryption " + enc
                    + ", which this import does not handle");
            long aligned = at & ~15L;
            int skip = (int) (at - aligned);
            int len = (skip + n + 15) & ~15;
            long avail = end[i] - aligned;
            byte[] buf = new byte[len];
            file.read(base + aligned, buf, 0, (int) Math.min(len, avail));
            byte[] iv = new byte[16];
            for (int j = 0; j < 8; j++) iv[j] = fs[i][0x140 + 7 - j];
            if (gen >= 0) for (int j = 0; j < 4; j++) iv[7 - j] = (byte) (gen >>> (8 * j));
            long ctr = aligned >>> 4;
            for (int j = 15; j >= 8; j--) {
                iv[j] = (byte) ctr;
                ctr >>>= 8;
            }
            try {
                Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
                c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
                byte[] p = c.doFinal(buf);
                System.arraycopy(p, skip, b, o, n);
            } catch (Exception e) {
                throw new IOException("AES-CTR: " + e.getMessage(), e);
            }
        }

        Source section(final int i) {
            return new Source() {
                @Override public void read(long off, byte[] b, int o, int n) throws IOException {
                    readSection(i, off, b, o, n, -1);
                }
            };
        }

        // Section i's PFS0 (ExeFS, the meta NCA's cnmt): behind a hierarchical SHA-256 hash, its last layer.
        List<Entry> partition(int i) throws IOException {
            if (!present(i) || fsType(i) != 1) throw new IOException(name + ": section " + i + " is not a PFS0");
            int layers = (int) u32(fs[i], 0x2C);
            if (layers < 1 || layers > 5) throw new IOException(name + ": bad hash layers");
            long off = u64(fs[i], 0x30 + (layers - 1) * 0x10);
            return pfs0(section(i), off);
        }

        // Section i's IVFC data level (the RomFS): {offset, size} in the section (for a patch, in the patched image).
        long[] romfsLevel(int i) throws IOException {
            byte[] f = fs[i];
            if (f[8] != 'I' || f[9] != 'V' || f[10] != 'F' || f[11] != 'C')
                throw new IOException(name + ": section " + i + " is not a RomFS");
            int levels = (int) u32(f, 0x14);
            if (levels < 2 || levels > 7) throw new IOException(name + ": bad IVFC levels");
            int l = 0x18 + (levels - 2) * 0x18;
            return new long[] {u64(f, l), u64(f, l + 8)};
        }
    }

    // ---- BKTR: the update's patched RomFS section ----

    static final class Bktr implements Source {
        final Nca patch;
        final Source base;
        long[] virt, phys;
        boolean[] fromPatch;
        long total;
        long[] subOff, subGen;

        Bktr(Nca patch, Source base) throws IOException {
            this.patch = patch;
            this.base = base;
            byte[] f = patch.fs[1];
            byte[] rel = table(u64(f, 0x100), u64(f, 0x108));
            byte[] sub = table(u64(f, 0x120), u64(f, 0x128));
            total = u64(rel, 8);
            List<long[]> r = new ArrayList<>();
            for (int b = 0, nb = (int) u32(rel, 4); b < nb; b++) {
                int at = 0x4000 + b * 0x4000;
                int n = (int) u32(rel, at + 4);
                for (int e = 0; e < n; e++) {
                    int x = at + 0x10 + e * 0x14;
                    r.add(new long[] {u64(rel, x), u64(rel, x + 8), u32(rel, x + 16)});
                }
            }
            virt = new long[r.size()];
            phys = new long[r.size()];
            fromPatch = new boolean[r.size()];
            for (int i = 0; i < r.size(); i++) {
                virt[i] = r.get(i)[0];
                phys[i] = r.get(i)[1];
                fromPatch[i] = r.get(i)[2] != 0;
            }
            List<long[]> s = new ArrayList<>();
            for (int b = 0, nb = (int) u32(sub, 4); b < nb; b++) {
                int at = 0x4000 + b * 0x4000;
                int n = (int) u32(sub, at + 4);
                for (int e = 0; e < n; e++) {
                    int x = at + 0x10 + e * 0x10;
                    s.add(new long[] {u64(sub, x), u32(sub, x + 12)});
                }
            }
            subOff = new long[s.size()];
            subGen = new long[s.size()];
            for (int i = 0; i < s.size(); i++) {
                subOff[i] = s.get(i)[0];
                subGen[i] = s.get(i)[1];
            }
            if (virt.length == 0 || virt[0] != 0) throw new IOException("the update's patch table is empty or damaged");
        }

        private byte[] table(long off, long size) throws IOException {
            if (size < 0x4000 || size > (256L << 20)) throw new IOException("bad patch table size");
            byte[] b = new byte[(int) size];
            patch.readSection(1, off, b, 0, b.length, -1);
            if (b.length < 0x4000) throw new IOException("short patch table");
            return b;
        }

        private static int find(long[] a, long v) {  // last index with a[i] <= v
            int lo = 0, hi = a.length - 1, r = 0;
            while (lo <= hi) {
                int m = (lo + hi) >>> 1;
                if (a[m] <= v) {
                    r = m;
                    lo = m + 1;
                } else hi = m - 1;
            }
            return r;
        }

        @Override public void read(long off, byte[] b, int o, int n) throws IOException {
            while (n > 0) {
                if (off >= total) throw new IOException("read past the patched RomFS");
                int i = find(virt, off);
                long stop = i + 1 < virt.length ? virt[i + 1] : total;
                int c = (int) Math.min(n, stop - off);
                long p = phys[i] + (off - virt[i]);
                if (fromPatch[i]) readPatch(p, b, o, c);
                else base.read(p, b, o, c);
                off += c;
                o += c;
                n -= c;
            }
        }

        private void readPatch(long p, byte[] b, int o, int n) throws IOException {
            while (n > 0) {
                int j = find(subOff, p);
                long stop = j + 1 < subOff.length ? subOff[j + 1] : Long.MAX_VALUE;
                int c = (int) Math.min(n, stop - p);
                patch.readSection(1, p, b, o, c, subGen.length == 0 ? -1 : subGen[j]);
                p += c;
                o += c;
                n -= c;
            }
        }
    }

    // ---- RomFS ----

    static final class RomFile {
        final String path;
        final long offset, size;  // offset in the RomFS source
        RomFile(String path, long offset, long size) { this.path = path; this.offset = offset; this.size = size; }
    }

    static List<RomFile> romfs(Source s) throws IOException {
        byte[] h = read(s, 0, 0x50);
        if (u64(h, 0) != 0x50) throw new IOException("the RomFS header does not read (wrong key, or not the game?)");
        long dirOff = u64(h, 0x18), dirSize = u64(h, 0x20), fileOff = u64(h, 0x38), fileSize = u64(h, 0x40);
        long data = u64(h, 0x48);
        if (dirSize > (64 << 20) || fileSize > (64 << 20)) throw new IOException("RomFS tables too large");
        byte[] dirs = read(s, dirOff, (int) dirSize), files = read(s, fileOff, (int) fileSize);
        List<RomFile> out = new ArrayList<>();
        walk(dirs, files, 0, "", data, out, 0);
        return out;
    }

    private static final long NONE = 0xFFFFFFFFL;

    private static void walk(byte[] dirs, byte[] files, int dir, String path, long data, List<RomFile> out, int depth)
            throws IOException {
        if (depth > 64) throw new IOException("RomFS folders nest too deep");
        long f = u32(dirs, dir + 12);
        int guard = 0;
        while (f != NONE) {
            int e = (int) f;
            int nl = (int) u32(files, e + 0x1C);
            String name = new String(files, e + 0x20, nl, StandardCharsets.UTF_8);
            check(name);
            out.add(new RomFile(path + name, data + u64(files, e + 8), u64(files, e + 0x10)));
            f = u32(files, e + 4);
            if (++guard > 1000000) throw new IOException("RomFS file list loops");
        }
        long d = u32(dirs, dir + 8);
        while (d != NONE) {
            int e = (int) d;
            int nl = (int) u32(dirs, e + 0x14);
            String name = new String(dirs, e + 0x18, nl, StandardCharsets.UTF_8);
            check(name);
            walk(dirs, files, e, path + name + "/", data, out, depth + 1);
            d = u32(dirs, e + 4);
            if (++guard > 1000000) throw new IOException("RomFS folder list loops");
        }
    }

    private static void check(String name) throws IOException {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")
                || name.indexOf('\0') >= 0)
            throw new IOException("unsafe name in the RomFS: " + name);
    }

    // ---- packages ----

    // One file can hold the base game and an update (an XCI from a cartridge that came with one): a Package each, over
    // the same open file, which closes with the last of them.
    static final class Shared {
        final FileSource src;
        int refs;
        Shared(FileSource src) { this.src = src; }
    }

    static final class Package implements Closeable {
        final File file;
        Shared shared;
        Nca program;
        boolean patch;
        long version = -1;
        final List<String> info = new ArrayList<>();  // what is inside, for the log
        private boolean closed;

        Package(File f) { file = f; }

        String versionName() {
            if (version < 0) return "?";
            return "v" + version;  // the title version (v131072...), as in NSP names; the 1.2.0 in menus is elsewhere
        }

        @Override public void close() {
            if (closed || shared == null) return;
            closed = true;
            if (--shared.refs > 0) return;
            try {
                shared.src.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---- XCI (cartridge image): the NCAs are in the root HFS0's "secure" partition ----

    // HFS0: like PFS0 with 0x40-byte entries (a hash each).
    static List<Entry> hfs0(Source s, long base) throws IOException {
        byte[] h = read(s, base, 16);
        if (h[0] != 'H' || h[1] != 'F' || h[2] != 'S' || h[3] != '0') throw new IOException("not an HFS0 partition");
        int count = (int) u32(h, 4), strSize = (int) u32(h, 8);
        if (count < 0 || count > 10000 || strSize < 0 || strSize > (1 << 20)) throw new IOException("bad HFS0 header");
        byte[] t = read(s, base + 16, count * 0x40 + strSize);
        long data = base + 16 + count * 0x40L + strSize;
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int e = i * 0x40;
            int so = count * 0x40 + (int) u32(t, e + 16);
            int end = so;
            while (end < t.length && t[end] != 0) end++;
            out.add(new Entry(new String(t, so, end - so, StandardCharsets.UTF_8), data + u64(t, e), u64(t, e + 8)));
        }
        return out;
    }

    // The XCI header ("HEAD" at 0x100, or at 0x1100 in a dump that keeps the 0x1000-byte key area in front), else -1.
    static long xciHeader(Source s, long length) throws IOException {
        for (long at : new long[] {0, 0x1000}) {
            if (length < at + 0x200) continue;
            byte[] m = read(s, at + 0x100, 4);
            if (m[0] == 'H' && m[1] == 'E' && m[2] == 'A' && m[3] == 'D') return at;
        }
        return -1;
    }

    static List<Entry> xciSecure(Source s, long hdr, String name) throws IOException {
        byte[] h = read(s, hdr, 0x200);
        long root = hdr + u64(h, 0x130);
        // the root partition's offsets count from the XCI header's start, also in dumps with the key area in front
        for (Entry e : hfs0(s, root)) if (e.name.equals("secure")) return hfs0(s, e.offset);
        throw new IOException(name + " has no secure partition (a damaged or trimmed-too-far XCI)");
    }

    // The file's Bayonetta 3 program NCAs (base game, update or both) with their versions; the keys are checked on
    // the way. NSP, NSZ-free; or XCI.
    static List<Package> inspectAll(File f, Keys k) throws IOException {
        FileSource src = new FileSource(f);
        Shared shared = new Shared(src);
        List<Package> out = new ArrayList<>();
        try {
            String fn = f.getName();
            String lower = fn.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".nsz") || lower.endsWith(".xcz"))
                throw new IOException(fn + " is compressed (NSZ/XCZ): decompress it to NSP or XCI first");
            long xci = xciHeader(src, src.length);
            List<Entry> entries;
            if (xci >= 0) {
                entries = xciSecure(src, xci, fn);
            } else {
                entries = pfs0(src, 0);
            }
            long need = 0;
            for (Entry e : entries) need = Math.max(need, e.offset + e.size);
            if (need > src.length)
                throw new IOException(String.format(Locale.ROOT, "%s is incomplete: it is %s, its contents need %s "
                        + "(the copy stopped early, or the dump is damaged)", fn, gb(src.length), gb(need)));
            Map<String, byte[]> tickets = new HashMap<>();
            for (Entry e : entries) {
                String n = e.name.toLowerCase(Locale.ROOT);
                if (n.endsWith(".tik")) ticket(src, e, tickets);
                if (n.endsWith(".ncz")) throw new IOException(fn + " is compressed (NSZ/XCZ): decompress it first");
            }
            Nca base = null, patch = null;
            long baseVer = -1, patchVer = -1;
            List<String> info = new ArrayList<>();
            info.add(xci >= 0 ? String.format(Locale.ROOT, "  XCI, secure partition: %d files%s", entries.size(),
                    xci > 0 ? " (key area in front)" : "") : "  NSP: " + entries.size() + " files");
            for (Entry e : entries) {
                String n = e.name.toLowerCase(Locale.ROOT);
                if (!n.endsWith(".nca")) continue;
                Nca c = new Nca(src, e.offset, e.name);
                c.open(k, tickets);
                StringBuilder d = new StringBuilder(String.format(Locale.ROOT, "  %s: type %d, id %016x, %s",
                        e.name, c.contentType, c.programId, gb(e.size)));
                long declared = u64(c.hdr, 0x208);
                if (declared != e.size) d.append(String.format(Locale.ROOT, " (header says %s)", gb(declared)));
                for (int i = 0; i < 4; i++) {
                    if (!c.present(i)) continue;
                    d.append(String.format(Locale.ROOT, "; s%d fs%d enc%d %s", i, c.fsType(i), c.encType(i),
                            gb(c.end[i] - c.start[i])));
                    if (c.end[i] > e.size)
                        throw new IOException(String.format(Locale.ROOT, "%s in %s is cut short: section %d ends at %s "
                                + "but the NCA is %s (the file is damaged or was made by a tool that trims it)", e.name,
                                fn, i, gb(c.end[i]), gb(e.size)));
                }
                if (c.isPatch()) d.append(" (patch)");
                info.add(d.toString());
                if (c.contentType == 0 && (c.programId & ~0x800L) == TITLE_ID) {
                    c.unlock(k, tickets);
                    if (c.isPatch()) {
                        if (patch == null) patch = c;
                    } else if (base == null) base = c;
                } else if (c.contentType == 1 && (c.programId & ~0x800L) == TITLE_ID) {
                    try {
                        c.unlock(k, tickets);
                        for (Entry m : c.partition(0)) {
                            if (m.name.endsWith(".cnmt")) {
                                byte[] b = read(c.section(0), m.offset, 12);
                                if ((c.programId & 0x800L) != 0) patchVer = Math.max(patchVer, u32(b, 8));
                                else baseVer = u32(b, 8);
                                break;
                            }
                        }
                    } catch (IOException ignored) {  // the version is only shown
                    }
                }
            }
            if (base == null && patch == null)
                throw new IOException(fn + " holds no Bayonetta 3 program (another game, or DLC)");
            for (Nca c : new Nca[] {base, patch}) {
                if (c == null) continue;
                Package p = new Package(f);
                p.shared = shared;
                shared.refs++;
                p.program = c;
                p.patch = c == patch;
                p.version = c == patch ? patchVer : baseVer;
                p.info.addAll(info);
                out.add(p);
            }
            return out;
        } catch (IOException e) {
            for (Package p : out) p.close();
            if (shared.refs == 0 || out.isEmpty()) src.close();
            throw e;
        }
    }

    // The file's first Bayonetta 3 program: the base game if it holds one (the tests and a single-content NSP).
    static Package inspect(File f, Keys k) throws IOException {
        List<Package> all = inspectAll(f, k);
        for (int i = 1; i < all.size(); i++) all.get(i).close();
        return all.get(0);
    }

    // ---- extraction ----

    // base (and update, if any) into out/exefs and out/romfs. Files already there with the right size are kept, so a
    // run that stopped goes on where it was.
    static void extract(Package base, Package update, File out, Progress pr) throws IOException {
        if (base == null || base.patch) throw new IOException("the base game NSP is needed (an update alone is a patch)");
        if (update != null && !update.patch) throw new IOException(update.file.getName() + " is not an update");
        Nca exeFrom = update != null ? update.program : base.program;
        List<Entry> exefs = exeFrom.partition(0);
        Source exeSrc = exeFrom.section(0);

        Nca b = base.program;
        long[] bl = b.romfsLevel(1);
        Source rom;
        if (update != null) {
            Bktr patched = new Bktr(update.program, b.section(1));
            long[] ul = update.program.romfsLevel(1);
            rom = sub(patched, ul[0]);
        } else {
            rom = sub(b.section(1), bl[0]);
        }
        List<RomFile> files = romfs(rom);

        long total = 0;
        for (Entry e : exefs) total += e.size;
        for (RomFile f : files) total += f.size;
        long[] done = {0};
        byte[] buf = new byte[4 << 20];

        File exeDir = new File(out, "exefs"), romDir = new File(out, "romfs");
        mkdirs(exeDir);
        mkdirs(romDir);
        for (Entry e : exefs) {
            check(e.name);
            copy(exeSrc, e.offset, e.size, new File(exeDir, e.name), buf, done, total, "ExeFS · " + e.name, pr);
        }
        for (RomFile f : files) {
            File dst = new File(romDir, f.path);
            mkdirs(dst.getParentFile());
            copy(rom, f.offset, f.size, dst, buf, done, total, "RomFS · " + f.path, pr);
        }
        pr.at("Done", total, total);
    }

    static long romfsBytes(Package base, Package update) throws IOException {
        Source rom = update != null ? sub(new Bktr(update.program, base.program.section(1)), update.program.romfsLevel(1)[0])
                : sub(base.program.section(1), base.program.romfsLevel(1)[0]);
        long n = 0;
        for (RomFile f : romfs(rom)) n += f.size;
        return n;
    }

    private static void mkdirs(File d) throws IOException {
        if (!d.isDirectory() && !d.mkdirs()) throw new IOException("cannot create " + d);
    }

    private static void copy(Source s, long off, long size, File dst, byte[] buf, long[] done, long total, String what,
                             Progress pr) throws IOException {
        if (dst.isFile() && dst.length() == size) {
            done[0] += size;
            pr.at(what, done[0], total);
            return;
        }
        long left = size, since = 0;
        try (OutputStream o = new FileOutputStream(dst)) {
            while (left > 0) {
                if (pr.cancelled()) throw new IOException("stopped");
                int n = (int) Math.min(buf.length, left);
                s.read(off, buf, 0, n);
                o.write(buf, 0, n);
                off += n;
                left -= n;
                done[0] += n;
                since += n;
                if (since >= (16 << 20) || left == 0) {
                    since = 0;
                    pr.at(what, done[0], total);
                }
            }
        } catch (IOException e) {
            if (size >= 4L << 30) throw new IOException(dst.getName() + " is 4 GB or more: a FAT32 card cannot hold it "
                    + "(format it as exFAT)", e);
            throw e;
        }
    }

    private NspExtract() {}
}
