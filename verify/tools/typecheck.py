"""Cross-check findViewById target types against the layout XML (catches the 1.0.7 launch crash class).

For every `findViewById<T>(R.id.x)` and every `field = findViewById(R.id.x)` whose field is declared
`lateinit var field: T`, compare T with the element class that every layout declaring @+id/x uses.
Under a Theme.MaterialComponents.*.Bridge theme the layout inflater swaps <TextView>/<Button>/... for the
AppCompat versions, so those are treated as their AppCompat subclass. A plain <Button> is therefore
AppCompatButton, never MaterialButton.

usage: python -I typecheck.py <project root>
exit 0 = all lookups match; 1 = mismatch; 2 = scanned nothing (guard against a silent pass).
"""
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

AUTO_UPGRADE = {
    'TextView': 'AppCompatTextView', 'Button': 'AppCompatButton', 'EditText': 'AppCompatEditText',
    'ImageView': 'AppCompatImageView', 'ImageButton': 'AppCompatImageButton', 'CheckBox': 'AppCompatCheckBox',
    'RadioButton': 'AppCompatRadioButton', 'Spinner': 'AppCompatSpinner', 'SeekBar': 'AppCompatSeekBar',
    'RatingBar': 'AppCompatRatingBar', 'CheckedTextView': 'AppCompatCheckedTextView',
    'AutoCompleteTextView': 'AppCompatAutoCompleteTextView',
    'MultiAutoCompleteTextView': 'AppCompatMultiAutoCompleteTextView',
    'ToggleButton': 'AppCompatToggleButton',
}
PARENT = {
    'AppCompatTextView': 'TextView', 'AppCompatButton': 'Button', 'AppCompatEditText': 'EditText',
    'AppCompatImageView': 'ImageView', 'AppCompatImageButton': 'ImageButton', 'AppCompatCheckBox': 'CheckBox',
    'AppCompatRadioButton': 'RadioButton', 'AppCompatSpinner': 'Spinner', 'AppCompatSeekBar': 'SeekBar',
    'AppCompatRatingBar': 'RatingBar', 'AppCompatCheckedTextView': 'CheckedTextView',
    'AppCompatAutoCompleteTextView': 'AutoCompleteTextView', 'AppCompatToggleButton': 'ToggleButton',
    'MaterialButton': 'AppCompatButton', 'Button': 'TextView', 'EditText': 'TextView', 'CheckBox': 'CompoundButton',
    'RadioButton': 'CompoundButton', 'ToggleButton': 'CompoundButton', 'CompoundButton': 'Button',
    'SwitchCompat': 'CompoundButton', 'SwitchMaterial': 'SwitchCompat', 'MaterialCheckBox': 'AppCompatCheckBox',
    'MaterialRadioButton': 'AppCompatRadioButton', 'Chip': 'AppCompatCheckBox',
    'CheckedTextView': 'TextView', 'AutoCompleteTextView': 'EditText', 'TextInputEditText': 'AppCompatEditText',
    'ImageButton': 'ImageView', 'FloatingActionButton': 'ImageButton', 'ExtendedFloatingActionButton': 'MaterialButton',
    'LinearLayout': 'ViewGroup', 'MaterialButtonToggleGroup': 'LinearLayout', 'RadioGroup': 'LinearLayout',
    'FrameLayout': 'ViewGroup', 'MaterialCardView': 'CardView', 'CardView': 'FrameLayout',
    'RelativeLayout': 'ViewGroup', 'ConstraintLayout': 'ViewGroup', 'CoordinatorLayout': 'ViewGroup',
    'ScrollView': 'FrameLayout', 'NestedScrollView': 'FrameLayout', 'RecyclerView': 'ViewGroup',
    'ProgressBar': 'View', 'SeekBar': 'ProgressBar', 'RatingBar': 'ProgressBar', 'Spinner': 'ViewGroup',
    'CircularProgressIndicator': 'ProgressBar', 'LinearProgressIndicator': 'ProgressBar',
    'Toolbar': 'ViewGroup', 'MaterialToolbar': 'Toolbar', 'ViewGroup': 'View', 'ImageView': 'View',
    'TextView': 'View', 'TextInputLayout': 'LinearLayout', 'View': None,
}


def simple(name):
    return name.split('.')[-1]


def is_a(actual, wanted):
    seen = set()
    while actual and actual not in seen:
        if actual == wanted:
            return True
        seen.add(actual)
        actual = PARENT.get(actual)
    return wanted == 'View'


def layout_types(root):
    ids = {}
    ns = '{http://schemas.android.com/apk/res/android}id'
    count = 0
    for f in sorted(root.glob('app/src/main/res/layout*/*.xml')):
        try:
            tree = ET.parse(f)
        except ET.ParseError as e:
            print('XML parse error in %s: %s' % (f, e))
            sys.exit(1)
        count += 1
        for el in tree.iter():
            v = el.attrib.get(ns)
            if v and v.startswith('@+id/'):
                tag = simple(el.tag)
                cls = AUTO_UPGRADE.get(tag, tag)
                ids.setdefault(v[5:], {})[f.parent.name + '/' + f.name] = cls
    return ids, count


def main():
    root = pathlib.Path(sys.argv[1])
    ids, nlayouts = layout_types(root)
    kt = sorted(root.glob('app/src/main/java/**/*.kt'))
    checked = bad = unknown = 0
    pat_generic = re.compile(r'findViewById<\s*([\w.]+)\s*>\(\s*R\.id\.(\w+)\s*\)')
    pat_decl = re.compile(r'(?:lateinit\s+)?(?:var|val)\s+(\w+)\s*:\s*([\w.]+)\??')
    pat_assign = re.compile(r'\b(\w+)\s*=\s*findViewById\(\s*R\.id\.(\w+)\s*\)')
    for f in kt:
        text = f.read_text(encoding='utf-8', errors='replace')
        decl = {m.group(1): simple(m.group(2)) for m in pat_decl.finditer(text)}
        lookups = [(simple(m.group(1)), m.group(2)) for m in pat_generic.finditer(text)]
        for m in pat_assign.finditer(text):
            t = decl.get(m.group(1))
            if t:
                lookups.append((t, m.group(2)))
        for want, rid in lookups:
            where = ids.get(rid)
            if where is None:
                continue  # id from a library layout or from another module
            checked += 1
            for lay, actual in where.items():
                if want not in PARENT and want not in AUTO_UPGRADE.values() and want not in ('View',):
                    unknown += 1
                    print('?  %s: R.id.%s wanted %s, layout %s has %s (type not in table)' % (f.name, rid, want, lay, actual))
                elif not is_a(actual, want):
                    bad += 1
                    print('XX %s: R.id.%s wants %s but %s declares %s' % (f.name, rid, want, lay, actual))
    print('layouts scanned: %d, kotlin files: %d, lookups checked: %d, mismatches: %d, unverifiable: %d'
          % (nlayouts, len(kt), checked, bad, unknown))
    if nlayouts == 0 or not kt or checked == 0:
        print('NOTHING CHECKED - refusing to report success')
        sys.exit(2)
    sys.exit(1 if bad else 0)


main()
