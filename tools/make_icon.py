#!/usr/bin/env python3
"""Convert freehand logo-on-dark.svg's mark into Android launcher icons.

Run on the build host only (not shipped). Freehand's brand is the mark -- the
outline path plus 9 glow paths filled with radial gradients -- followed by the
"Freehand" wordmark. The launcher icon uses just the mark, on a square dark
background, because a wordmark goes unreadable at icon size.

We emit:
  drawable/fh_mark.xml       the bare mark, no background, in the SVG's user
                             units (viewport 190x270). Used as the adaptive
                             icon's foreground, where the launcher masks it to
                             a shape; the mark sits inside a safe zone so no
                             mask crops it.
  drawable/fh_ic_bg.xml      the square background (Freehand's #0F0F11), drawn
                             larger than the viewport so every mask shape is
                             covered -- the adaptive background wants to fill,
                             not letterbox.
  mipmap-anydpi-v24/ic_launcher.xml   adaptive: bg + fg (API 26+ and any
                             launcher that takes adaptive icons).
  drawable/fh_ic.xml         a flat fallback (bg + mark) for launchers on
                             API 24/25, which predate adaptive icons.

The transform re-centres the mark on its own bounding box and fits it into the
square with a margin, so it reads as a tile rather than a tall sliver.
"""
import re, sys, os

SVG = sys.argv[1] if len(sys.argv) > 1 else \
    "rootfs-work/alpine-rootfs/usr/lib/python3.12/site-packages/freehand/web/logo-on-dark.svg"
RES = sys.argv[2] if len(sys.argv) > 2 else "apksrc/res"

s = open(SVG).read()

# The mark is every path except the last (the wordmark). We keep their `d` and
# fill as-is, including the url(#gN) gradient references.
paths = re.findall(r'<path ([^>]*)>', s)
mark = []
for a in paths:
    d = re.search(r'd="([^"]*)"', a).group(1)
    fill = re.search(r'fill="([^"]*)"', a).group(1)
    mark.append((fill, d))
wordmark = mark.pop()                      # the last one, #F5F5F2, is the word

# Mark bounding box, to centre it.
xs, ys = [], []
for _, d in mark:
    nums = [float(x) for x in re.findall(r'-?\d*\.?\d+', d)]
    xs += nums[::2]
    ys += nums[1::2]
minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
mw, mh = maxx - minx, maxy - miny

# Foreground viewport is square, VIEW. Fit the mark inside a SAFE square centred
# in it: adaptive-icon masks crop to a circle/squircle, so the mark must sit in
# the middle ~66% to survive every shape.
VIEW = 108.0
SAFE = 0.62
inner = VIEW * SAFE
scale = inner / max(mw, mh)
# centre the mark's box in the viewport
tx = (VIEW - mw * scale) / 2 - minx * scale
ty = (VIEW - mh * scale) / 2 - miny * scale

def txpt(x, y):
    return (x * scale + tx, y * scale + ty)

def path_d(d):
    """Shift Q/L/M/C absolute coords by the centre/fit transform."""
    toks = re.findall(r'[A-Za-z]|-?\d*\.?\d+', d)
    out, i, cmd = [], 0, None
    ARITY = {'M': 2, 'L': 2, 'T': 2, 'Q': 4, 'C': 6}
    while i < len(toks):
        t = toks[i]
        if re.match(r'[A-Za-z]$', t):
            cmd = t
            if cmd == 'Z':
                out.append('Z')
            else:
                out.append(cmd)
            i += 1
            continue
        if cmd not in ARITY:
            raise SystemExit(f"unhandled cmd {cmd!r} in mark path")
        n = ARITY[cmd]
        pts = []
        for k in range(n // 2):
            x, y = float(toks[i]), float(toks[i + 1])
            px, py = txpt(x, y)
            pts.append(f"{px:.2f} {py:.2f}")
            i += 2
        out.append(" ".join(pts))
    return " ".join(out)

# Gradients: copy the radialGradient defs, shifted the same way. VectorDrawable
# gradient children are <item android:offset android:color="#AARRGGBB">, with
# opacity folded into the colour's alpha.
grads = {}
for g in re.finditer(
        r'<radialGradient id="([^"]+)"[^>]*cx="([^"]+)"[^>]*cy="([^"]+)"[^>]*r="([^"]+)"[^>]*>(.*?)</radialGradient>',
        s, re.S):
    gid, cx, cy, r, body = g.group(1), float(g.group(2)), float(g.group(3)), float(g.group(4)), g.group(5)
    stops = []
    for st in re.finditer(r'<stop offset="([^"]+)" stop-color="([^"]+)" stop-opacity="([^"]*)"', body):
        stops.append((float(st.group(1)), st.group(2), float(st.group(3) or 1)))
    grads[gid] = (cx, cy, r, stops)

def argb(h, opacity):
    h = h.lstrip('#').upper()
    a = int(round(max(0.0, min(1.0, opacity)) * 255))
    return f"#{a:02X}{h[:6]}"

def emit_path(fill, d, indent="      "):
    dd = path_d(d)
    if fill.startswith('url(#'):
        gid = fill[5:-1]
        cx, cy, r, stops = grads[gid]
        # gradient coords are userSpaceOnUse: transform like the path points
        gx, gy = txpt(cx, cy)
        gr = r * scale
        stopxml = "".join(
            f'\n{indent}  <item android:offset="{o}" android:color="{argb(c, op)}"/>'
            for o, c, op in stops)
        return (f'{indent}<path android:pathData="{dd}">\n'
                f'{indent}  <aapt:attr name="android:fillColor">\n'
                f'{indent}    <gradient android:type="radial" android:gradientRadius="{gr:.2f}" '
                f'android:centerX="{gx:.2f}" android:centerY="{gy:.2f}">' + stopxml +
                f'\n{indent}    </gradient>\n{indent}  </aapt:attr>\n{indent}</path>\n')
    return f'{indent}<path android:fillColor="{fill}" android:pathData="{dd}"/>\n'

mark_xml = "".join(emit_path(f, d) for f, d in mark)

HEADER = ('<?xml version="1.0" encoding="utf-8"?>\n'
          '<!-- Generated from logo-on-dark.svg by tools/make_icon.py. Do not edit by hand. -->\n')

# Foreground: the mark alone, in the SVG's transformed user units. Intrinsic
# size is a nominal 108dp -- launchers scale it anyway.
fg = (HEADER +
      '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
      '    xmlns:aapt="http://schemas.android.com/aapt"\n'
      '    android:width="108dp" android:height="108dp"\n'
      f'    android:viewportWidth="{VIEW:.0f}" android:viewportHeight="{VIEW:.0f}">\n'
      + mark_xml + '</vector>\n')

# Background: a plain fill, larger than the viewport so every mask shape is
# covered. Adaptive-icon backgrounds should be drawn beyond the visible tile.
BG = '#0F0F11'
pad = -VIEW * 0.25
big = VIEW - 2 * pad
bg = (HEADER +
      '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
      '    android:width="108dp" android:height="108dp"\n'
      f'    android:viewportWidth="{VIEW:.0f}" android:viewportHeight="{VIEW:.0f}">\n'
      f'  <path android:fillColor="{BG}" '
      f'android:pathData="M{pad:.0f} {pad:.0f}h{big:.0f}v{big:.0f}h{-big:.0f}z"/>\n'
      '</vector>\n')

# Flat fallback for pre-adaptive launchers: bg + mark, sized 48dp.
fb = (HEADER +
      '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
      '    xmlns:aapt="http://schemas.android.com/aapt"\n'
      '    android:width="48dp" android:height="48dp"\n'
      f'    android:viewportWidth="{VIEW:.0f}" android:viewportHeight="{VIEW:.0f}">\n'
      f'  <path android:fillColor="{BG}" '
      f'android:pathData="M0 0h{VIEW:.0f}v{VIEW:.0f}H0z"/>\n'
      + mark_xml + '</vector>\n')

DRAW = os.path.join(RES, "drawable")
ANY = os.path.join(RES, "mipmap-anydpi-v26")     # adaptive-icon needs API 26+
LEGACY = os.path.join(RES, "mipmap-anydpi")      # flat fallback for API 24/25
os.makedirs(DRAW, exist_ok=True)
os.makedirs(ANY, exist_ok=True)
os.makedirs(LEGACY, exist_ok=True)
open(os.path.join(DRAW, "fh_mark.xml"), "w").write(fg)
open(os.path.join(DRAW, "fh_ic_bg.xml"), "w").write(bg)
open(os.path.join(LEGACY, "ic_launcher.xml"), "w").write(fb)
open(os.path.join(ANY, "ic_launcher.xml"), "w").write(
    HEADER +
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
    '  <background android:drawable="@drawable/fh_ic_bg"/>\n'
    '  <foreground android:drawable="@drawable/fh_mark"/>\n'
    '</adaptive-icon>\n')

print(f"mark bbox {mw:.1f}x{mh:.1f} scale={scale:.4f} -> viewport {VIEW:.0f}; "
      f"wrote drawable/fh_mark.xml fh_ic_bg.xml + mipmap-anydpi-v26/ic_launcher.xml + "
      f"mipmap-anydpi/ic_launcher.xml ({len(mark)} paths, {len(grads)} gradients)")
