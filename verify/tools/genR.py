#!/usr/bin/env python3
# Generate a Kotlin R.kt covering every resource id/name under res/, so the
# stub compile can resolve R.* references. Superset is fine.
import os, re, sys

RES = sys.argv[1]
OUT = sys.argv[2]

ids = set()
layouts = set(); menus = set(); drawables = set(); mipmaps = set()
xmls = set(); strings = set(); colors = set(); styles = set()
arrays = set(); bools = set(); integers = set(); dimens = set(); raws = set()

id_re = re.compile(r'@\+?id/([A-Za-z0-9_]+)')
name_re = re.compile(r'\bname="([A-Za-z0-9_\.]+)"')

for root, _, files in os.walk(RES):
    base = os.path.basename(root)
    for f in files:
        path = os.path.join(root, f)
        stem = os.path.splitext(f)[0]
        if base.startswith('layout'):
            layouts.add(stem)
        elif base.startswith('menu'):
            menus.add(stem)
        elif base.startswith('drawable'):
            drawables.add(stem)
        elif base.startswith('mipmap'):
            mipmaps.add(stem)
        elif base.startswith('xml'):
            xmls.add(stem)
        elif base.startswith('raw'):
            raws.add(stem)
        # scan file text for @+id and value names
        if f.endswith('.xml'):
            try:
                txt = open(path, encoding='utf-8').read()
            except Exception:
                continue
            for m in id_re.findall(txt):
                ids.add(m)
            if base.startswith('values'):
                for tag, bucket in (('string', strings), ('color', colors),
                                    ('style', styles), ('string-array', arrays),
                                    ('array', arrays), ('bool', bools),
                                    ('integer', integers), ('dimen', dimens)):
                    for mm in re.findall(r'<%s\b[^>]*\bname="([A-Za-z0-9_\.]+)"' % tag, txt):
                        bucket.add(mm)

def obj(name, items):
    lines = [f"    object {name} {{"]
    for it in sorted(items):
        field = it.replace('.', '_')
        lines.append(f"        const val {field}: Int = 0")
    lines.append("    }")
    return "\n".join(lines)

with open(OUT, 'w', encoding='utf-8') as o:
    o.write("package com.surveillance.audio\n\n")
    o.write("// 自動產生：僅供 stub 編譯解析 R.* 參照，值無意義。\n")
    o.write("object R {\n")
    o.write(obj("id", ids) + "\n")
    o.write(obj("layout", layouts) + "\n")
    o.write(obj("menu", menus) + "\n")
    o.write(obj("drawable", drawables | mipmaps) + "\n")
    o.write(obj("mipmap", mipmaps) + "\n")
    o.write(obj("xml", xmls) + "\n")
    o.write(obj("string", strings) + "\n")
    o.write(obj("color", colors) + "\n")
    o.write(obj("style", styles) + "\n")
    o.write(obj("array", arrays) + "\n")
    o.write(obj("bool", bools) + "\n")
    o.write(obj("integer", integers) + "\n")
    o.write(obj("dimen", dimens) + "\n")
    o.write(obj("raw", raws) + "\n")
    o.write("}\n")

print("ids:", len(ids), "layouts:", len(layouts), "menus:", len(menus),
      "colors:", len(colors), "strings:", len(strings), "styles:", len(styles))
