#!/usr/bin/env python3
"""
位元碼 API 相容掃描器。

用法：apiscan.py <app classes dir> <sdk.jar> [--prefix com/surveillance/audio] [--all]
  --all  每組疑點列出全部出處（預設只列前 6 個，其餘寫「另 N 處」）。
  出處前的標記：[G]＝該方法讀了 SDK_INT 或 Compat.has*（有版本保護）；[λ]＝lambda／內部類別（要看外層）；[!]＝沒看到保護，需人工確認。

對 <classes dir> 底下 --prefix 開頭的每個類別，走過每個方法的位元組碼，收集所有
  - 方法／欄位參照（getstatic/putstatic/getfield/putfield/invoke*）
  - 類別參照（new/checkcast/instanceof/anewarray/multianewarray/ldc class）
  - invokedynamic 的簽章中出現的類別
再逐一對照 sdk.jar（android.jar，內含 java.* 核心函式庫）：
  MISSING_CLASS   類別不存在
  MISSING_MEMBER  找得到類別但沿繼承鏈找不到該成員（名稱＋完整描述子）
  RET_MISMATCH    名稱與參數相同，但回傳型別不同（Dalvik/ART 一樣會 NoSuchMethodError）
只回報 owner 屬於平台命名空間（android/ java/ javax/ dalvik/ org/json 等）的參照。
"""
import sys, struct, zipfile, os, collections

PLATFORM_PREFIXES = ('android/', 'java/', 'javax/', 'dalvik/', 'org/json/', 'org/xml/', 'org/w3c/',
                     'org/apache/http/', 'junit/', 'libcore/', 'sun/')


class CF:
    __slots__ = ('name', 'super', 'ifaces', 'methods', 'fields', 'access', 'cp')


def read_u1(b, o): return b[o], o + 1
def read_u2(b, o): return (b[o] << 8) | b[o + 1], o + 2
def read_u4(b, o): return struct.unpack('>I', b[o:o + 4])[0], o + 4


def parse_class(data, with_code=False):
    o = 0
    magic, o = read_u4(data, o)
    if magic != 0xCAFEBABE:
        raise ValueError('bad magic')
    o += 4  # minor, major
    n, o = read_u2(data, o)
    cp = [None] * n
    i = 1
    while i < n:
        tag = data[o]; o += 1
        if tag == 1:
            ln, o = read_u2(data, o)
            cp[i] = (1, data[o:o + ln].decode('utf-8', 'replace')); o += ln
        elif tag in (3, 4):
            cp[i] = (tag, data[o:o + 4]); o += 4
        elif tag in (5, 6):
            cp[i] = (tag, data[o:o + 8]); o += 8; i += 1
        elif tag == 7:
            idx, o = read_u2(data, o); cp[i] = (7, idx)
        elif tag == 8:
            idx, o = read_u2(data, o); cp[i] = (8, idx)
        elif tag in (9, 10, 11):
            a, o = read_u2(data, o); b2, o = read_u2(data, o); cp[i] = (tag, a, b2)
        elif tag == 12:
            a, o = read_u2(data, o); b2, o = read_u2(data, o); cp[i] = (12, a, b2)
        elif tag == 15:
            k = data[o]; o += 1; r, o = read_u2(data, o); cp[i] = (15, k, r)
        elif tag == 16:
            idx, o = read_u2(data, o); cp[i] = (16, idx)
        elif tag in (17, 18):
            a, o = read_u2(data, o); b2, o = read_u2(data, o); cp[i] = (tag, a, b2)
        elif tag in (19, 20):
            idx, o = read_u2(data, o); cp[i] = (tag, idx)
        else:
            raise ValueError('bad cp tag %d' % tag)
        i += 1

    def utf(idx): return cp[idx][1]
    def cname(idx): return utf(cp[idx][1])

    cf = CF()
    cf.cp = cp
    cf.access, o = read_u2(data, o)
    this_idx, o = read_u2(data, o)
    sup_idx, o = read_u2(data, o)
    cf.name = cname(this_idx)
    cf.super = cname(sup_idx) if sup_idx else None
    ic, o = read_u2(data, o)
    cf.ifaces = []
    for _ in range(ic):
        x, o = read_u2(data, o); cf.ifaces.append(cname(x))
    cf.fields = {}
    cf.methods = {}
    fc, o = read_u2(data, o)
    for _ in range(fc):
        acc, o = read_u2(data, o); nm, o = read_u2(data, o); ds, o = read_u2(data, o)
        ac, o = read_u2(data, o)
        for _ in range(ac):
            _n, o = read_u2(data, o); ln, o = read_u4(data, o); o += ln
        cf.fields[(utf(nm), utf(ds))] = acc
    mc, o = read_u2(data, o)
    for _ in range(mc):
        acc, o = read_u2(data, o); nm, o = read_u2(data, o); ds, o = read_u2(data, o)
        ac, o = read_u2(data, o)
        code = None
        for _ in range(ac):
            an, o = read_u2(data, o); ln, o = read_u4(data, o)
            if with_code and utf(an) == 'Code':
                # max_stack u2, max_locals u2, code_length u4, code
                cl = struct.unpack('>I', data[o + 4:o + 8])[0]
                code = data[o + 8:o + 8 + cl]
            o += ln
        cf.methods[(utf(nm), utf(ds))] = (acc, code)
    return cf


# 每個 opcode 後面運算元的位元組數（-1 = 特殊處理）
OPLEN = {}
for op in range(256):
    OPLEN[op] = 0
for op in (0x10, 0x12, 0xbc):
    OPLEN[op] = 1
for op in (0x11, 0x13, 0x14, 0x84):
    OPLEN[op] = 2
for op in range(0x15, 0x1a): OPLEN[op] = 1
for op in range(0x36, 0x3b): OPLEN[op] = 1
OPLEN[0xa9] = 1
for op in range(0x99, 0xa9): OPLEN[op] = 2
for op in (0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8): OPLEN[op] = 2
OPLEN[0xb9] = 4; OPLEN[0xba] = 4
for op in (0xbb, 0xbd, 0xc0, 0xc1): OPLEN[op] = 2
OPLEN[0xc5] = 3
OPLEN[0xc6] = 2; OPLEN[0xc7] = 2; OPLEN[0xc8] = 4; OPLEN[0xc9] = 4
OPLEN[0xaa] = -1; OPLEN[0xab] = -1; OPLEN[0xc4] = -1


def walk_code(code):
    """產生 (offset, opcode, cp_index_or_None)。"""
    o = 0
    n = len(code)
    while o < n:
        op = code[o]
        start = o
        ref = None
        if op in (0x12,):
            ref = code[o + 1]
        elif op in (0x13, 0x14, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xbb, 0xbd, 0xc0, 0xc1, 0xc5):
            ref = (code[o + 1] << 8) | code[o + 2]
        ln = OPLEN[op]
        if ln >= 0:
            o += 1 + ln
        elif op == 0xc4:  # wide
            sub = code[o + 1]
            o += 6 if sub == 0x84 else 4
        elif op == 0xaa:  # tableswitch
            o = (o + 4) & ~3
            lo = struct.unpack('>i', code[o + 4:o + 8])[0]
            hi = struct.unpack('>i', code[o + 8:o + 12])[0]
            o += 12 + 4 * (hi - lo + 1)
        else:  # lookupswitch
            o = (o + 4) & ~3
            npairs = struct.unpack('>i', code[o + 4:o + 8])[0]
            o += 8 + 8 * npairs
        yield start, op, ref


def desc_classes(desc):
    """從描述子取出所有 L...; 類別名。"""
    out = []
    i = 0
    while True:
        j = desc.find('L', i)
        if j < 0:
            break
        # 必須是型別開頭：前一字元是 ( ) [ 或 ; 或起點
        k = desc.find(';', j)
        if k < 0:
            break
        if j == 0 or desc[j - 1] in '()[;':
            out.append(desc[j + 1:k])
            i = k + 1
        else:
            i = j + 1
    return out


class Sdk:
    def __init__(self, jar):
        self.classes = {}
        with zipfile.ZipFile(jar) as z:
            for n in z.namelist():
                if n.endswith('.class') and not n.startswith('META-INF'):
                    try:
                        cf = parse_class(z.read(n))
                    except Exception:
                        continue
                    self.classes[cf.name] = cf
        self._memo = {}

    def has_class(self, name):
        return name in self.classes

    def find_method(self, owner, name, desc):
        """沿繼承鏈找。回傳 'OK' / 'RET_MISMATCH:<實際描述子>' / None。"""
        key = (owner, name, desc)
        if key in self._memo:
            return self._memo[key]
        params = desc[:desc.index(')') + 1]
        seen = set()
        ret_mm = []

        def visit(c):
            if c in seen or c not in self.classes:
                return False
            seen.add(c)
            cf = self.classes[c]
            if (name, desc) in cf.methods:
                return True
            for (n2, d2) in cf.methods:
                if n2 == name and d2.startswith(params):
                    ret_mm.append(d2)
            if cf.super and visit(cf.super):
                return True
            for i in cf.ifaces:
                if visit(i):
                    return True
            return False

        res = None
        if visit(owner):
            res = 'OK'
        elif owner in ('java/lang/Object',):
            res = None
        else:
            # 介面型別的物件也可呼叫 Object 的方法
            if self.classes.get(owner) and 'java/lang/Object' in self.classes and \
                    (name, desc) in self.classes['java/lang/Object'].methods:
                res = 'OK'
            elif ret_mm:
                res = 'RET_MISMATCH:' + ret_mm[0]
        self._memo[key] = res
        return res

    def find_field(self, owner, name, desc):
        seen = set()

        def visit(c):
            if c in seen or c not in self.classes:
                return False
            seen.add(c)
            cf = self.classes[c]
            if (name, desc) in cf.fields:
                return True
            if cf.super and visit(cf.super):
                return True
            for i in cf.ifaces:
                if visit(i):
                    return True
            return False

        return visit(owner)


def main():
    args = sys.argv[1:]
    classes_dir, jar = args[0], args[1]
    prefix = 'com/surveillance/audio'
    if '--prefix' in args:
        prefix = args[args.index('--prefix') + 1]
    sdk = Sdk(jar)
    problems = collections.OrderedDict()  # (kind, owner, member) -> set of "class.method"
    total_refs = 0
    for root, _, files in os.walk(os.path.join(classes_dir, prefix)):
        for f in files:
            if not f.endswith('.class'):
                continue
            path = os.path.join(root, f)
            data = open(path, 'rb').read()
            cf = parse_class(data, with_code=True)
            if cf.name.endswith('/R') or '/R$' in cf.name:
                continue
            cp = cf.cp

            def utf(i): return cp[i][1]
            def cname(i): return utf(cp[i][1])
            def nat(i): return utf(cp[i][1]), utf(cp[i][2])

            for (mname, mdesc), (acc, code) in cf.methods.items():
                where = '%s.%s%s' % (cf.name, mname, mdesc)
                ev = False
                if code is not None:
                    for _o, _op, _r in walk_code(code):
                        if _r is None or cp[_r][0] not in (9, 10, 11):
                            continue
                        _ow = cname(cp[_r][1]); _nm, _ds = nat(cp[_r][2])
                        if (_ow == 'android/os/Build$VERSION' and _nm == 'SDK_INT') or \
                           (_ow == 'com/surveillance/audio/Compat' and _nm.startswith('getHas')):
                            ev = True; break
                tag_g = '[G]' if ev else ('[λ]' if ('lambda$' in mname or '$' in cf.name) else '[!]')
                where = tag_g + ' ' + where
                # 方法簽章中的平台類別（參數、回傳）
                for c in desc_classes(mdesc):
                    if c.startswith(PLATFORM_PREFIXES) and not sdk.has_class(c):
                        problems.setdefault(('MISSING_CLASS(sig)', c, ''), set()).add(where)
                if code is None:
                    continue
                for off, op, ref in walk_code(code):
                    if ref is None:
                        continue
                    ent = cp[ref]
                    tag = ent[0]
                    if tag in (9, 10, 11):
                        owner = cname(ent[1])
                        nm, ds = nat(ent[2])
                        if owner.startswith('['):
                            continue
                        if not owner.startswith(PLATFORM_PREFIXES):
                            continue
                        total_refs += 1
                        if not sdk.has_class(owner):
                            problems.setdefault(('MISSING_CLASS', owner, ''), set()).add(where)
                            continue
                        if tag == 9:
                            if not sdk.find_field(owner, nm, ds):
                                problems.setdefault(('MISSING_FIELD', owner, nm + ':' + ds), set()).add(where)
                        else:
                            r = sdk.find_method(owner, nm, ds)
                            if r is None:
                                problems.setdefault(('MISSING_METHOD', owner, nm + ds), set()).add(where)
                            elif r.startswith('RET_MISMATCH'):
                                problems.setdefault(('RET_MISMATCH', owner, nm + ds + '  → SDK有: ' + r.split(':', 1)[1]), set()).add(where)
                    elif tag == 7:
                        nm = utf(ent[1])
                        base = nm.lstrip('[')
                        if base.startswith('L'):
                            base = base[1:-1]
                        elif len(nm) - len(base) > 0 and not base.startswith('L'):
                            continue  # 原生陣列
                        if base.startswith(PLATFORM_PREFIXES):
                            total_refs += 1
                            if not sdk.has_class(base):
                                problems.setdefault(('MISSING_CLASS', base, ''), set()).add(where)
                    elif tag == 18:
                        nm, ds = nat(ent[2])
                        for c in desc_classes(ds):
                            if c.startswith(PLATFORM_PREFIXES) and not sdk.has_class(c):
                                problems.setdefault(('MISSING_CLASS(indy)', c, ''), set()).add(where)
    print('掃描的平台參照數: %d，疑點: %d 組' % (total_refs, len(problems)))
    for (kind, owner, member), wheres in sorted(problems.items()):
        print('%-18s %s %s' % (kind, owner, member))
        shown = sorted(wheres) if '--all' in args else sorted(wheres)[:6]
        for w in shown:
            print('      ← %s' % w)
        if len(shown) < len(wheres):
            print('      ← …另 %d 處' % (len(wheres) - len(shown)))


if __name__ == '__main__':
    main()
