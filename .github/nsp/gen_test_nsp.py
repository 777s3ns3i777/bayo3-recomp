#!/usr/bin/env python3
"""Builds fake Bayonetta 3 base + update NSPs (random keys, random content) to test NspExtract.java end to end.
Writes out/prod.keys, out/base.nsp, out/update.nsp and out/expect/{base,update}/{exefs,romfs}."""
import os, struct, sys
from pathlib import Path
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

R = os.urandom
TITLE = 0x01004A4010FEA000
GEN = 0x0B           # header key generation -> master key rev 0x0A
REV = GEN - 1
out = Path(sys.argv[1])
header_key, kaek, titlekek = R(32), R(16), R(16)


def ecb(k, d, enc=True):
    c = Cipher(algorithms.AES(k), modes.ECB())
    x = c.encryptor() if enc else c.decryptor()
    return x.update(d) + x.finalize()


def ctr(k, iv, d):
    x = Cipher(algorithms.AES(k), modes.CTR(iv)).encryptor()
    return x.update(d) + x.finalize()


def xts_enc(key32, data, sector_size=0x200):
    o = b''
    for s in range(len(data) // sector_size):
        tweak = s.to_bytes(16, 'big')
        e = Cipher(algorithms.AES(key32), modes.XTS(tweak)).encryptor()
        o += e.update(data[s * sector_size:(s + 1) * sector_size]) + e.finalize()
    return o


def pad(b, a):
    return b + b'\0' * (-len(b) % a)


def pfs0(files):
    names = b''
    entries = b''
    data = b''
    for n, d in files:
        entries += struct.pack('<QQII', len(data), len(d), len(names), 0)
        names += n.encode() + b'\0'
        data += d
    names = pad(names, 0x20)
    return b'PFS0' + struct.pack('<III', len(files), len(names), 0) + entries + names + data


def romfs(files):
    """files: list of (path, bytes). Builds dir/file tables (hash tables zero-filled, unused by the reader)."""
    tree = {'': {'dirs': [], 'files': []}}
    for p, d in files:
        parts = p.split('/')
        cur = ''
        for part in parts[:-1]:
            nxt = cur + part + '/'
            if nxt not in tree:
                tree[nxt] = {'dirs': [], 'files': []}
                tree[cur]['dirs'].append(nxt)
            cur = nxt
        tree[cur]['files'].append((parts[-1], d))
    order = ['']
    i = 0
    while i < len(order):
        order.extend(tree[order[i]]['dirs'])
        i += 1
    doff = {}
    o = 0
    for d in order:
        name = d.rstrip('/').split('/')[-1].encode() if d else b''
        doff[d] = o
        o += 0x18 + len(pad(name, 4))
    foff = {}
    o = 0
    flist = []
    for d in order:
        for n, data in tree[d]['files']:
            foff[(d, n)] = o
            flist.append((d, n, data))
            o += 0x20 + len(pad(n.encode(), 4))
    N = 0xFFFFFFFF
    dtab = b''
    for d in order:
        name = d.rstrip('/').split('/')[-1].encode() if d else b''
        parent = doff['/'.join(d.rstrip('/').split('/')[:-1]) + '/' if d.count('/') > 1 else ''] if d else 0
        sibs = tree[parent_key(d)]['dirs'] if d else []
        sib = N
        if d:
            k = sibs.index(d)
            sib = doff[sibs[k + 1]] if k + 1 < len(sibs) else N
        cd = doff[tree[d]['dirs'][0]] if tree[d]['dirs'] else N
        cf = foff[(d, tree[d]['files'][0][0])] if tree[d]['files'] else N
        dtab += struct.pack('<IIIIII', parent, sib, cd, cf, N, len(name)) + pad(name, 4)
    ftab = b''
    blob = b''
    for d, n, data in flist:
        fl = tree[d]['files']
        k = [x[0] for x in fl].index(n)
        sib = foff[(d, fl[k + 1][0])] if k + 1 < len(fl) else N
        blob = pad(blob, 16)
        ftab += struct.pack('<IIQQII', doff[d], sib, len(blob), len(data), N, len(n.encode())) + pad(n.encode(), 4)
        blob += data
    dh, fh = b'\0' * 0x10, b'\0' * 0x10
    o = 0x50
    dho = o; o += len(dh)
    dto = o; o += len(dtab)
    fho = o; o += len(fh)
    fto = o; o += len(ftab)
    o = (o + 15) & ~15
    hdr = struct.pack('<10Q', 0x50, dho, len(dh), dto, len(dtab), fho, len(fh), fto, len(ftab), o)
    img = hdr + dh + dtab + fh + ftab
    return pad(img, 16) + blob


def parent_key(d):
    parts = d.rstrip('/').split('/')
    return '/'.join(parts[:-1]) + '/' if len(parts) > 1 else ''


def ivfc_fs(level_off, level_size):
    f = bytearray(0x200)
    f[0:2] = struct.pack('<H', 2); f[2] = 0; f[3] = 3
    f[8:12] = b'IVFC'
    struct.pack_into('<IIII', f, 8, 0x43465649, 0x20000, 0x20, 7)
    for i in range(6):
        off, size = (level_off, level_size) if i == 5 else (i * 0x100, 0x100)
        struct.pack_into('<QQII', f, 0x18 + i * 0x18, off, size, 14, 0)
    return f


def pfs_fs(pfs_off, pfs_size):
    f = bytearray(0x200)
    f[0:2] = struct.pack('<H', 2); f[2] = 1; f[3] = 2
    struct.pack_into('<II', f, 0x28, 0x1000, 2)
    struct.pack_into('<QQ', f, 0x30, 0, pfs_off)
    struct.pack_into('<QQ', f, 0x40, pfs_off, pfs_size)
    return f


def iv(fs, at, gen=None):
    v = bytearray(bytes(fs[0x140:0x148])[::-1] + (at >> 4).to_bytes(8, 'big'))
    if gen is not None:
        v[4:8] = gen.to_bytes(4, 'big')
    return bytes(v)


def nca(ctype, pid, sections, key, rights=None, prepared=None):
    """sections: list of (fs_header bytearray, plaintext). Section key `key`; rights: rights ID (title key) or None
    (key area). prepared: section index -> function(start) -> already encrypted bytes."""
    h = bytearray(0xC00)
    h[0x200:0x204] = b'NCA3'
    h[0x204] = 0; h[0x205] = ctype; h[0x206] = 2; h[0x207] = 0
    struct.pack_into('<Q', h, 0x210, pid)
    h[0x220] = GEN
    if rights:
        h[0x230:0x240] = rights
    else:
        h[0x320:0x330] = ecb(kaek, key)
    body = b''
    pos = 0xC00
    for i, (fs, data) in enumerate(sections):
        fs[4] = fs[4] or 3
        fs[0x140:0x148] = R(8)
        start = pos
        if prepared and i in prepared:
            enc = prepared[i](start, fs)
        else:
            plain = pad(data, 0x200)
            enc = ctr(key, iv(fs, start), plain)
        enc = pad(enc, 0x200)
        struct.pack_into('<II', h, 0x240 + i * 0x10, start // 0x200, (start + len(enc)) // 0x200)
        h[0x400 + i * 0x200:0x600 + i * 0x200] = fs
        body += enc
        pos += len(enc)
    struct.pack_into('<Q', h, 0x208, pos)
    return xts_enc(header_key, bytes(h)) + body


def ticket(rights, titlekey):
    t = bytearray(0x2C0)
    struct.pack_into('<I', t, 0, 0x10004)
    d = 0x140
    t[d + 0x40:d + 0x50] = ecb(titlekek, titlekey)
    t[d + 0x141] = 0
    t[d + 0x145] = REV
    t[d + 0x160:d + 0x170] = rights
    return bytes(t)


def meta(pid, version):
    cnmt = struct.pack('<QI', pid, version) + b'\0' * 0x20
    p = pfs0([('Application_%016x.cnmt' % pid, cnmt)])
    return nca(1, pid, [(pfs_fs(0x200, len(p)), b'\0' * 0x200 + p)], R(16))


def exefs(tag):
    return [('main', R(30000) + tag), ('main.npdm', R(800)), ('sdk', R(50000)), ('subsdk0', R(7000))]


def write_tree(root, files):
    for p, d in files:
        f = root / p
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_bytes(d)


out.mkdir(parents=True, exist_ok=True)
(out / 'prod.keys').write_text(f'header_key = {header_key.hex()}\n'
                               f'key_area_key_application_{REV:02x} = {kaek.hex()}\n'
                               f'titlekek_{REV:02x} = {titlekek.hex()}\nmaster_key_00 = {R(16).hex()}\n')

# --- base ---
base_files = [('root_000.pkz', R(5000)), ('a/x.pkz', R(300000)), ('b/y.pkz', R(700000)), ('b/z.pkz', R(1234)),
              ('c/d/e.bin', R(1200000)), ('c/f.pkz', b'')]
base_rom = romfs(base_files)
LVL = 0x8000
base_section = R(LVL) + base_rom
base_exe = exefs(b'BASE')
pe = pfs0(base_exe)
rights_b = struct.pack('>Q', TITLE) + b'\0' * 7 + bytes([REV])
tk_b = R(16)
base_prog = nca(0, TITLE, [(pfs_fs(0x200, len(pe)), R(0x200) + pe), (ivfc_fs(LVL, len(base_rom)), base_section)],
                tk_b, rights_b)
(out / 'base.nsp').write_bytes(pfs0([('aaaa.nca', base_prog), ('bbbb.cnmt.nca', meta(TITLE, 0)),
                                    (rights_b.hex() + '.tik', ticket(rights_b, tk_b))]))
write_tree(out / 'expect/base/exefs', base_exe)
write_tree(out / 'expect/base/romfs', base_files)

# --- update: y.pkz changed in place, root_000 replaced, a new file ---
y = bytearray(dict(base_files)['b/y.pkz'])
y[100000:160000] = R(60000)
upd_files = [('root_000.pkz', R(5000)), ('a/x.pkz', dict(base_files)['a/x.pkz']), ('b/y.pkz', bytes(y)),
             ('b/z.pkz', dict(base_files)['b/z.pkz']), ('c/d/e.bin', dict(base_files)['c/d/e.bin']),
             ('c/f.pkz', b''), ('c/new.pkz', R(90000))]
upd_rom = romfs(upd_files)
LVU = 0x9000
V = R(LVU) + upd_rom      # the patched section image
CH = 0x400
base_plain = pad(base_section, 0x200)
relocs = []                # (virt, phys, from_patch)
patch_data = b''
for v in range(0, len(V), CH):
    chunk = V[v:v + CH]
    # look for the chunk in the base section at a few candidate offsets (same place, or shifted as the RomFS moved)
    hit = None
    f = base_plain.find(chunk)
    if f >= 0 and len(chunk) == CH:
        hit = f
    if hit is not None:
        relocs.append((v, hit, 0))
    else:
        relocs.append((v, len(patch_data), 1))
        patch_data += chunk
patch_data = pad(patch_data, 0x10)
print(f'update: {len(relocs)} relocations, {sum(1 for r in relocs if not r[2])} from base, patch data {len(patch_data)}')


def bucket_tree(entries, stride, per_bucket, end_total, pack):
    buckets = [entries[i:i + per_bucket] for i in range(0, len(entries), per_bucket)]
    head = struct.pack('<IIQ', 0, len(buckets), end_total)
    offs = b''.join(struct.pack('<Q', b[0][0]) for b in buckets)
    head = pad(head + offs, 0x4000)
    body = b''
    for i, b in enumerate(buckets):
        end = buckets[i + 1][0][0] if i + 1 < len(buckets) else end_total
        bb = struct.pack('<IIQ', i, len(b), end) + b''.join(pack(e) for e in b)
        body += pad(bb, 0x4000)
    return head + body


rel_tab = bucket_tree(relocs, 0x14, 0x3FF0 // 0x14, len(V), lambda e: struct.pack('<QQI', *e))
SUB = 0x10000
subs = [(o, 0, 0x100 + i) for i, o in enumerate(range(0, len(patch_data), SUB))]
data_end = (len(patch_data) + 0x3FFF) & ~0x3FFF
rel_off = data_end
sub_off = rel_off + len(rel_tab)
subs_tab_entries = subs
sub_tab = bucket_tree(subs_tab_entries, 0x10, 0x3FF0 // 0x10, rel_off, lambda e: struct.pack('<QII', *e))

ufs = ivfc_fs(LVU, len(upd_rom))
ufs[4] = 4
struct.pack_into('<QQ', ufs, 0x100, rel_off, len(rel_tab))
ufs[0x110:0x114] = b'BKTR'
struct.pack_into('<III', ufs, 0x114, 1, len(relocs), 0)
struct.pack_into('<QQ', ufs, 0x120, sub_off, len(sub_tab))
ufs[0x130:0x134] = b'BKTR'
struct.pack_into('<III', ufs, 0x134, 1, len(subs), 0)
tk_u = R(16)


def build_patch_section(start, fs):
    enc = b''
    for i, (o, _, gen) in enumerate(subs):
        e = subs[i + 1][0] if i + 1 < len(subs) else len(patch_data)
        enc += ctr(tk_u, iv(fs, start + o, gen), patch_data[o:e])
    enc = enc + b'\0' * (data_end - len(enc))
    tables = rel_tab + sub_tab
    enc += ctr(tk_u, iv(fs, start + rel_off), tables)
    return enc


upd_exe = exefs(b'UPDATE')
pu = pfs0(upd_exe)
rights_u = struct.pack('>Q', TITLE | 0x800) + b'\0' * 7 + bytes([REV])
upd_prog = nca(0, TITLE, [(pfs_fs(0x200, len(pu)), R(0x200) + pu), (ufs, b'')], tk_u, rights_u,
               prepared={1: build_patch_section})
(out / 'update.nsp').write_bytes(pfs0([(rights_u.hex() + '.tik', ticket(rights_u, tk_u)), ('cccc.nca', upd_prog),
                                      ('dddd.cnmt.nca', meta(TITLE | 0x800, (1 << 26) | (2 << 20)))]))
write_tree(out / 'expect/update/exefs', upd_exe)
write_tree(out / 'expect/update/romfs', upd_files)
print('ok')

# --- XCI: the cartridge layout (root HFS0 > secure HFS0 > NCAs; key-area NCAs, no tickets) ---


def hfs0(files):
    names = b''
    entries = b''
    data = b''
    for n, d in files:
        entries += struct.pack('<QQII', len(data), len(d), len(names), 0x200) + b'\0' * 8 + R(32)
        names += n.encode() + b'\0'
        data += d
    names = pad(names, 0x20)
    return b'HFS0' + struct.pack('<III', len(files), len(names), 0) + entries + names + data


def xci(secure_files, key_area_in_front=False):
    secure = hfs0(secure_files)
    root = hfs0([('update', hfs0([])), ('normal', hfs0([])), ('secure', secure)])
    root_off = 0xF000
    hdr = bytearray(0x200)
    hdr[0x100:0x104] = b'HEAD'
    struct.pack_into('<QQ', hdr, 0x130, root_off, 0x10 + 3 * 0x40 + 0x20)
    img = bytes(hdr) + b'\0' * (root_off - len(hdr)) + root
    return (R(0x1000) + img) if key_area_in_front else img


pe2 = pfs0(base_exe)
base_prog_ka = nca(0, TITLE, [(pfs_fs(0x200, len(pe2)), R(0x200) + pe2), (ivfc_fs(LVL, len(base_rom)), base_section)],
                   tk_b)          # no rights ID: the key area holds the key (cartridge NCAs)
ufs2 = ivfc_fs(LVU, len(upd_rom))
ufs2[4] = 4
ufs2[0x100:0x140] = ufs[0x100:0x140]
upd_prog_ka = nca(0, TITLE, [(pfs_fs(0x200, len(pu)), R(0x200) + pu), (ufs2, b'')], tk_u, None,
                  prepared={1: build_patch_section})
secure = [('aaaa.nca', base_prog_ka), ('bbbb.cnmt.nca', meta(TITLE, 0)),
          ('cccc.nca', upd_prog_ka), ('dddd.cnmt.nca', meta(TITLE | 0x800, (1 << 26) | (2 << 20)))]
(out / 'game.xci').write_bytes(xci(secure))                          # base game + update on one cartridge
(out / 'game_keyarea.xci').write_bytes(xci(secure, True))            # the same, key area in front
(out / 'base_only.xci').write_bytes(xci(secure[:2]))                 # base game only (the update from update.nsp)
print('xci ok')
