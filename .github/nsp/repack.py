#!/usr/bin/env python3
"""The upstream release APK with this fork's code: every entry kept as it was (the manifest, resources, the native
libraries and assets/ondevice.zip, ondevice.zip still stored), the old signature dropped and classes.dex replaced.
zipalign and apksigner follow (nsp-build.yml).

    python3 repack.py <upstream.apk> <classes.dex> <out.apk>
"""
import sys
import zipfile

src, dex, dst = sys.argv[1:4]
with zipfile.ZipFile(src) as s, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for i in s.infolist():
        if i.filename.startswith('META-INF/') or i.filename == 'classes.dex':
            continue
        z.writestr(zipfile.ZipInfo(i.filename, i.date_time), s.read(i), compress_type=i.compress_type)
    z.write(dex, 'classes.dex')
print('repacked', dst)
