#!/usr/bin/env python3
"""資源／Manifest／版面與程式碼的對照稽核（編譯器抓不到、但建置或執行期會出事的那一類）。"""
import os, re, sys, glob, collections
import xml.etree.ElementTree as ET

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'app', 'src', 'main'))
RES = ROOT + '/res'
JAVA = ROOT + '/java'
problems = []
notes = []

def P(msg): problems.append(msg)
def N(msg): notes.append(msg)

# ───────────── 1. XML 格式 ─────────────
xmls = glob.glob(RES + '/**/*.xml', recursive=True) + [ROOT + '/AndroidManifest.xml']
trees = {}
for f in xmls:
    try:
        trees[f] = ET.parse(f)
    except ET.ParseError as e:
        P('XML 格式錯誤 %s: %s' % (os.path.relpath(f, ROOT), e))
print('XML 檔案數: %d，格式錯誤: %d' % (len(xmls), len([p for p in problems if p.startswith('XML')])))

ANDROID = '{http://schemas.android.com/apk/res/android}'
APP = '{http://schemas.android.com/apk/res-auto}'
TOOLS = '{http://schemas.android.com/tools}'

# ───────────── 2. 定義的資源 ─────────────
defined = collections.defaultdict(set)   # type -> names
# 檔案型
for d in os.listdir(RES):
    typ = d.split('-')[0]
    if typ == 'values':
        continue
    for fn in os.listdir(os.path.join(RES, d)):
        defined[typ].add(os.path.splitext(fn)[0])
# values 型
for f in glob.glob(RES + '/values*/*.xml'):
    for el in trees[f].getroot():
        tag = el.tag
        name = el.get('name')
        if tag == 'string-array' or tag == 'array' or tag == 'integer-array':
            defined['array'].add(name)
        elif tag in ('string', 'color', 'dimen', 'bool', 'integer', 'style', 'plurals', 'attr', 'declare-styleable'):
            defined[tag].add(name)
            if tag == 'style' and name:
                # style 的 parent（點號繼承）
                pass
        elif tag == 'item' and el.get('type'):
            defined[el.get('type')].add(name)
# @+id 定義
for f, t in trees.items():
    if not f.startswith(RES):
        continue
    for el in t.iter():
        for k, v in el.attrib.items():
            if v.startswith('@+id/'):
                defined['id'].add(v[5:])
# 預設樣式：以符合 ?attr/ 的 library 屬性白名單
LIB_ATTRS = set('''
colorPrimary colorPrimaryDark colorAccent colorOnPrimary colorSurface colorOnSurface colorSecondary colorOnSecondary
colorControlNormal colorControlActivated colorControlHighlight actionBarSize selectableItemBackground
selectableItemBackgroundBorderless materialButtonOutlinedStyle materialButtonStyle textAppearanceBody1 textAppearanceBody2
textAppearanceHeadline6 textAppearanceCaption textAppearanceSubtitle1 textAppearanceSubtitle2 colorError colorBackground
textColorPrimary textColorSecondary
'''.split())

refs = collections.defaultdict(list)  # (type,name) -> [where]
for f, t in trees.items():
    rel = os.path.relpath(f, ROOT)
    for el in t.iter():
        vals = list(el.attrib.values()) + ([el.text.strip()] if (el.text and el.text.strip()) else [])
        for v in vals:
            for m in re.finditer(r'@(\+)?(?:(android):)?(\w+)/([\w.]+)', v):
                plus, android, typ, name = m.groups()
                if android or plus:
                    continue
                refs[(typ, name)].append(rel)
            for m in re.finditer(r'\?(?:(android):)?(?:attr/)?([\w.]+)', v):
                android, name = m.groups()
                if android:
                    continue
                refs[('attr', name)].append(rel)
        if el.tag == 'style' and el.get('parent'):
            refs[('styleparent', el.get('parent'))].append(rel)

missing = []
for (typ, name), where in sorted(refs.items()):
    if typ == 'styleparent':
        continue
    if typ == 'attr':
        if name not in LIB_ATTRS and name not in defined['attr']:
            missing.append(('attr?', name, sorted(set(where))))
        continue
    if name not in defined[typ]:
        # 'style' 在 values 內以點號命名，檔名型資源在 defined[typ] 內
        missing.append((typ, name, sorted(set(where))))
for typ, name, where in missing:
    P('參照不到的資源 @%s/%s（用於 %s）' % (typ, name, ', '.join(where)))
print('資源參照種類: %d，無法解析: %d' % (len(refs), len(missing)))
stylepar = sorted(set(k[1] for k in refs if k[0] == 'styleparent'))
N('style parent 清單（需存在於 material/appcompat）: ' + ', '.join(stylepar))

# 屬性使用清單：列出 layout 內用到的所有 app: 屬性與 style，供對照函式庫
appattrs = collections.Counter()
for f, t in trees.items():
    if not f.startswith(RES + '/layout'):
        continue
    for el in t.iter():
        for k in el.attrib:
            if k.startswith(APP):
                appattrs[(el.tag.split('.')[-1], k[len(APP):])] += 1
N('layout 內的 app: 屬性（元件, 屬性）: ' + ', '.join('%s.%s' % k for k in sorted(appattrs)))

# ───────────── 3. 陣列長度 ─────────────
arrs = {}
for f in glob.glob(RES + '/values*/arrays.xml'):
    for el in trees[f].getroot():
        if el.tag == 'string-array':
            arrs[el.get('name')] = [i.text for i in el.findall('item')]
bad = 0
for name in arrs:
    if name.endswith('_entries'):
        base = name[:-len('_entries')]
        v = arrs.get(base + '_values')
        if v is None or len(v) != len(arrs[name]):
            P('ListPreference 陣列長度不一致 %s: %d vs %s' % (name, len(arrs[name]), None if v is None else len(v)))
            bad += 1
print('ListPreference 陣列對數:', len([n for n in arrs if n.endswith('_entries')]), '不一致:', bad)

# 偏好設定：defaultValue 是否在 entryValues 內
pref = trees[RES + '/xml/preferences.xml'].getroot()
for el in pref.iter():
    if el.tag == 'ListPreference':
        ev = el.get(ANDROID + 'entryValues')
        dv = el.get(ANDROID + 'defaultValue')
        arr = arrs.get(ev.split('/')[1])
        if dv not in arr:
            P('ListPreference %s 的 defaultValue=%s 不在 %s' % (el.get(ANDROID + 'key'), dv, arr))
# key 唯一
keys = [el.get(ANDROID + 'key') for el in pref.iter() if el.get(ANDROID + 'key')]
for k, c in collections.Counter(keys).items():
    if c > 1:
        P('preferences.xml key 重複: ' + k)

# ───────────── 4. strings 內容 ─────────────
for f in glob.glob(RES + '/values*/strings.xml'):
    raw = open(f, encoding='utf-8').read()
    for m in re.finditer(r'<string name="([^"]+)"[^>]*>(.*?)</string>', raw, flags=re.S):
        name, body = m.groups()
        # 未跳脫的單引號（整串用雙引號包住者除外）
        if not (body.startswith('"') and body.endswith('"')):
            if re.search(r"(?<!\\)'", body):
                P("strings.xml %s 含未跳脫的單引號: %r" % (name, body[:60]))
        if body.startswith('@') or body.startswith('?'):
            pass
        # 格式：未編號的多個 %s/%d 且沒有 formatted=false
        specs = re.findall(r'%(?:\d+\$)?[sd]', body)
        if len(specs) > 1 and not any(re.match(r'%\d+\$', s) for s in specs):
            N('strings.xml %s 有多個未編號格式 %s（lint 會警告，不影響執行）' % (name, specs))

# ───────────── 5. Manifest 元件 ↔ 類別 ─────────────
man = trees[ROOT + '/AndroidManifest.xml'].getroot()
pkg = 'com.surveillance.audio'
srcs = {}
for f in glob.glob(JAVA + '/**/*.kt', recursive=True):
    srcs[f] = open(f, encoding='utf-8').read()
allsrc = '\n'.join(srcs.values())
def class_defined(fq):
    simple = fq.split('.')[-1]
    return re.search(r'\b(class|object|interface)\s+%s\b' % re.escape(simple), allsrc) is not None
comp = 0
for el in man.iter():
    if el.tag in ('activity', 'service', 'receiver', 'provider'):
        nm = el.get(ANDROID + 'name')
        comp += 1
        if nm.startswith('.'):
            nm = pkg + nm
        if nm.startswith(pkg):
            if not class_defined(nm):
                P('Manifest 元件類別不存在: ' + nm)
            else:
                # 套件路徑對應檔案位置
                rel = nm[len(pkg) + 1:].replace('.', '/')
                guess = JAVA + '/com/surveillance/audio/' + rel + '.kt'
                if not os.path.exists(guess):
                    N('Manifest 元件 %s 不在預期檔名 %s（可能與其他類別同檔，檢查套件宣告）' % (nm, os.path.relpath(guess, ROOT)))
        # 帶 intent-filter 必須明確 exported
        if el.find('intent-filter') is not None and el.get(ANDROID + 'exported') is None:
            P('Manifest 元件含 intent-filter 但未宣告 exported（targetSdk 31+ 建置失敗）: ' + nm)
print('Manifest 元件數:', comp)

# 套件宣告與目錄一致
for f, s in srcs.items():
    m = re.search(r'^package\s+([\w.]+)', s, flags=re.M)
    exp = os.path.dirname(os.path.relpath(f, JAVA)).replace('/', '.')
    if not m or m.group(1) != exp:
        N('套件宣告與目錄不同 %s: %s vs %s（Kotlin 允許，但提示一下）' % (os.path.relpath(f, JAVA), m and m.group(1), exp))

# FileProvider 授權字串
for f, s in srcs.items():
    for m in re.finditer(r'"\$\{?\w*\.?packageName\}?\.([a-z]+)"|\.packageName\s*\+\s*"\.([a-z]+)"|"\.([a-z]+provider)"', s):
        N('授權字串 %s: %s' % (os.path.basename(f), m.group(0)))

# ───────────── 6. findViewById ↔ 版面 ─────────────
def layout_ids(name):
    f = RES + '/layout/%s.xml' % name
    if f not in trees:
        return None
    ids = {}
    for el in trees[f].iter():
        v = el.get(ANDROID + 'id')
        if v:
            ids[v.split('/')[-1]] = el.tag
    return ids

# class -> 使用的 layouts
cls_layouts = collections.defaultdict(set)
for f, s in srcs.items():
    cname = os.path.basename(f)[:-3]
    for m in re.finditer(r'R\.layout\.(\w+)', s):
        cls_layouts[f].add(m.group(1))
checked = 0
mismatch_notes = []
for f, s in srcs.items():
    layouts = cls_layouts.get(f, set())
    for m in re.finditer(r'R\.id\.(\w+)', s):
        idname = m.group(1)
        checked += 1
        # 先看是否在任何 layout / menu 中
        found_in = [l for l in glob.glob(RES + '/layout/*.xml') if idname in (layout_ids(os.path.basename(l)[:-4]) or {})]
        in_menu = any(el.get(ANDROID + 'id', '').endswith('/' + idname) for mf in glob.glob(RES + '/menu/*.xml') for el in trees[mf].iter())
        if not found_in and not in_menu:
            P('R.id.%s 在 %s 使用，但任何版面／選單都沒有定義' % (idname, os.path.relpath(f, JAVA)))
            continue
        if layouts:
            ok = any(idname in (layout_ids(l) or {}) for l in layouts) or in_menu
            if not ok:
                mismatch_notes.append('R.id.%s 用於 %s（使用版面 %s），但該版面沒有此 id；存在於 %s' % (
                    idname, os.path.relpath(f, JAVA), sorted(layouts), [os.path.basename(x) for x in found_in]))
print('R.id 參照檢查數:', checked)
for m in mismatch_notes:
    N(m)

# ───────────── 7. 版面中的自訂 View 類別存在於程式或函式庫 ─────────────
custom = set()
for f, t in trees.items():
    if f.startswith(RES + '/layout'):
        for el in t.iter():
            if '.' in el.tag:
                custom.add(el.tag)
N('layout 使用的自訂／函式庫元件: ' + ', '.join(sorted(custom)))
for c in sorted(custom):
    if c.startswith(pkg) and not class_defined(c):
        P('layout 使用的自訂元件類別不存在: ' + c)

# ───────────── 8. 安全相關設定的鎖定（第二十輪：第二份審查） ─────────────
def read(path):
    with open(path, encoding='utf-8') as fh:
        return fh.read()

def all_kotlin():
    return {f: read(f) for f in glob.glob(JAVA + '/**/*.kt', recursive=True)}

ktext = all_kotlin()
joined = '\n'.join(ktext.values())

# 8.1 FileProvider：不得開放整個目錄樹（path="."、"/"、空字串）；必須涵蓋實際會分享的資料夾
fp = RES + '/xml/file_paths.xml'
if fp in trees:
    roots = []
    for el in trees[fp].getroot():
        roots.append((el.tag, el.get('path') or ''))
        if (el.get('path') or '').strip() in ('', '.', './', '/'):
            P('file_paths.xml 的 <%s name=%s> 開放了整個目錄樹（path="%s"）：只准列出錄音資料夾' % (el.tag, el.get('name'), el.get('path')))
    need = [('external-files-path', 'recordings/'), ('files-path', 'recordings/')]
    m = re.search(r'const val SUBDIR\s*=\s*"([^"]+)"', joined)
    if m:
        need.append(('external-path', 'Music/%s/' % m.group(1)))   # Android 4.4～9 的 Music 存放（MusicFolderStore.legacyDir）
    for want in need:
        if want not in roots:
            P('file_paths.xml 缺少 %s path="%s"（列表的播放／分享會因 FileProvider 找不到根目錄而失敗）' % want)
    N('FileProvider 根目錄: ' + ', '.join('%s:%s' % r for r in roots))

# 8.2 無障礙服務：只准「掛名」——不收事件、不讀視窗、不加任何能力
acc = RES + '/xml/call_accessibility_service.xml'
if acc in trees:
    root = trees[acc].getroot()
    attrs = {k.replace(ANDROID, 'android:'): v for k, v in root.attrib.items()}
    for forbidden in ('android:accessibilityEventTypes', 'android:accessibilityFlags', 'android:canPerformGestures',
                      'android:canRequestTouchExplorationMode', 'android:canRequestFilterKeyEvents',
                      'android:canControlMagnification', 'android:canRequestEnhancedWebAccessibility',
                      'android:packageNames'):
        if forbidden in attrs:
            P('call_accessibility_service.xml 不該有 %s（本服務只是掛名的無障礙身分）' % forbidden)
    if attrs.get('android:canRetrieveWindowContent') != 'false':
        P('call_accessibility_service.xml 的 canRetrieveWindowContent 必須明確寫 false')
    svc = ktext.get(JAVA + '/com/surveillance/audio/callrec/CallAccessibilityService.kt', '')
    m = re.search(r'override fun onAccessibilityEvent\([^)]*\)\s*\{([^}]*)\}', svc)
    if not m or re.sub(r'/\*.*?\*/|//[^\n]*', '', m.group(1), flags=re.S).strip():
        P('CallAccessibilityService.onAccessibilityEvent 必須是空的')

# 8.3 helper 認得的本 App 套件名稱必須與 applicationId 一致（不一致會讓握手檢查把自己人擋在門外）
gradle = read(os.path.normpath(os.path.join(ROOT, '..', '..', '..', 'app', 'build.gradle')))
mid = re.search(r"applicationId\s+[\"']([^\"']+)[\"']", gradle)
mpk = re.search(r'const val APP_PACKAGE\s*=\s*"([^"]+)"', joined)
if not mid or not mpk:
    P('找不到 applicationId 或 HelperAuth.APP_PACKAGE')
elif mid.group(1) != mpk.group(1):
    P('HelperAuth.APP_PACKAGE（%s）與 applicationId（%s）不同' % (mpk.group(1), mid.group(1)))

# 8.4 Manifest：開機接收器要認 QUICKBOOT；不宣告沒用到的權限
mf = trees.get(ROOT + '/AndroidManifest.xml')
if mf is not None:
    perms = {el.get(ANDROID + 'name', '').split('.')[-1] for el in mf.getroot().iter('uses-permission')}
    if 'BLUETOOTH_SCAN' in perms and 'BLUETOOTH_SCAN' not in joined:
        P('Manifest 宣告了 BLUETOOTH_SCAN，但沒有任何程式碼用它（多餘的權限）')
    boot_actions = set()
    for rcv in mf.getroot().iter('receiver'):
        if rcv.get(ANDROID + 'name', '').endswith('BootReceiver'):
            for a in rcv.iter('action'):
                boot_actions.add(a.get(ANDROID + 'name'))
    for want in ('android.intent.action.BOOT_COMPLETED', 'android.intent.action.QUICKBOOT_POWERON',
                 'com.htc.intent.action.QUICKBOOT_POWERON'):
        if want not in boot_actions:
            P('BootReceiver 沒有訂閱 ' + want)

# 8.5 備份只受「不計量網路」限制（需求是連上 WiFi 就傳；電量條件會讓低電量時悄悄停擺）
worker = ktext.get(JAVA + '/com/surveillance/audio/upload/AudioUploadWorker.kt', '')
if re.search(r'^[^/\n]*setRequiresBatteryNotLow\(true\)', worker, flags=re.M):
    P('AudioUploadWorker 不該要求 setRequiresBatteryNotLow(true)')

# 8.6 串流伺服器必須檢查來源位址
srv = ktext.get(JAVA + '/com/surveillance/audio/streaming/AudioStreamingServer.kt', '')
if 'PrivateNet.isAllowed' not in srv:
    P('AudioStreamingServer 沒有檢查來源位址（PrivateNet.isAllowed）')

print()
print('=== 問題 (%d) ===' % len(problems))
for p in problems:
    print(' -', p)
print()
print('=== 備註 (%d) ===' % len(notes))
for n in notes:
    print(' *', n)

# 有「問題」就以非零狀態結束（備註只是資訊）
sys.exit(1 if problems else 0)
