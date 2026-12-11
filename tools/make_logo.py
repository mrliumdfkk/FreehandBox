#!/usr/bin/env python3
"""Convert freehand logo-on-dark.svg into an Android VectorDrawable XML.

Run on the build host only (not shipped). The logo is a solid outline path
(the mark, #D43DD0) plus 9 identical glow paths, each filled with its own
userSpaceOnUse radial gradient, and finally the wordmark path (#F5F5F2).
VectorDrawable supports inline <radial-gradient> with a gradientRadius, so we
reproduce the whole stack faithfully -- crisp at any density, no rasterizer.

Q curves map straight over; we just rewrite the absolute numbers.
"""
import re, sys, os

SVG = sys.argv[1] if len(sys.argv) > 1 else \
    "rootfs-work/alpine-rootfs/usr/lib/python3.12/site-packages/freehand/web/logo-on-dark.svg"
OUT = sys.argv[2] if len(sys.argv) > 2 else "apksrc/res/drawable/fh_logo.xml"

s = open(SVG).read()

# viewBox / bounding box -> vector width/height
vb = re.search(r'viewBox="([^"]+)"', s).group(1).split()
vx, vy, vw, vh = (float(v) for v in vb)
# Shift so everything is non-negative (vector needs origin at 0,0).
# Use the viewBox origin; paths use absolute user coords.
# Gradient cx/cy/r are in the same user space -> shift them too.
DX, DY = -vx, -vy

def path_d(d):
    # normalize whitespace, shift M/Q/L/C coordinate pairs by (DX,DY).
    toks = re.findall(r'[A-Za-z]|-?\d*\.?\d+', d)
    out = []
    i = 0
    cmd = None
    while i < len(toks):
        t = toks[i]
        if re.match(r'[A-Za-z]$', t):
            cmd = t
            out.append(t)
            i += 1
            continue
        # read numbers per command arity
        if cmd in 'MLT':
            x, y = float(toks[i]), float(toks[i+1]); i += 2
            out.append(f"{x+DX:.2f} {y+DY:.2f}")
        elif cmd == 'Q':
            x1, y1, x, y = (float(toks[i+k]) for k in range(4)); i += 4
            out.append(f"{x1+DX:.2f} {y1+DY:.2f} {x+DX:.2f} {y+DY:.2f}")
        elif cmd == 'C':
            x1,y1,x2,y2,x,y = (float(toks[i+k]) for k in range(6)); i += 6
            out.append(f"{x1+DX:.2f} {y1+DY:.2f} {x2+DX:.2f} {y2+DY:.2f} {x+DX:.2f} {y+DY:.2f}")
        elif cmd == 'Z':
            i += 1
        else:
            raise SystemExit(f"unhandled cmd {cmd}")
    return " ".join(out)

# gradients
grads = {}
for m in re.finditer(r'<radialGradient id="([^"]+)"[^>]*cx="([^"]+)"[^>]*cy="([^"]+)"[^>]*r="([^"]+)"[^>]*>(.*?)</radialGradient>', s, re.S):
    gid, cx, cy, r, body = m.group(1), float(m.group(2)), float(m.group(3)), float(m.group(4)), m.group(5)
    stops = []
    for st in re.finditer(r'<stop offset="([^"]+)" stop-color="([^"]+)" stop-opacity="([^"]*)"', body):
        stops.append((float(st.group(1)), st.group(2), float(st.group(3) or 1)))
    grads[gid] = (cx+DX, cy+DY, r, stops)

paths = []
for m in re.finditer(r'<path ([^>]*)>', s):
    a = m.group(1)
    d = re.search(r'd="([^"]*)"', a).group(1)
    fill = re.search(r'fill="([^"]*)"', a).group(1)
    paths.append((fill, d))

def hex_to_android(h):
    h = h.lstrip('#')
    if len(h) == 6:
        return "#FF" + h.upper()
    return "#" + h.upper()

def argb(h, opacity):
    """#RRGGBB + opacity float -> #AARRGGBB (alpha = round(opacity*255))."""
    h = h.lstrip('#').upper()
    a = int(round(max(0.0, min(1.0, float(opacity))) * 255))
    return f"#{a:02X}{h[:6]}"

WDP = sys.argv[3] if len(sys.argv) > 3 else "240dp"
try:
    ratio = vh / vw
    HDP = f"{float(WDP.rstrip('dp')) * ratio:.2f}dp"
except Exception:
    WDP, HDP = f"{vw:.2f}dp", f"{vh:.2f}dp"
# viewport stays in user units
W = f"{vw:.2f}"
H = f"{vh:.2f}"

items = []
gcount = 0
gdefs = []
for fill, d in paths:
    dd = path_d(d)
    if fill.startswith('url(#'):
        gid = fill[5:-1]
        cx, cy, r, stops = grads[gid]
        gname = f"fhg{gcount}"; gcount += 1
        stopxml = "".join(
            f'\n        <item android:offset="{o}" android:color="{argb(c, op)}"/>'
            for o, c, op in stops)
        # path references the gradient as fillColor via aapt attr; vector uses
        # inline <aapt:attr name="android:fillColor">. Gradient children are
        # <item android:offset android:color #AARRGGBB> (opacity is baked into
        # the color's alpha; there is no stopOpacity on a vector gradient).
        items.append(
            f'    <path android:pathData="{dd}">\n'
            f'      <aapt:attr name="android:fillColor">\n'
            f'        <gradient android:type="radial" android:gradientRadius="{r:.2f}" '
            f'android:centerX="{cx:.2f}" android:centerY="{cy:.2f}">' + stopxml + '\n        </gradient>\n'
            f'      </aapt:attr>\n    </path>')
    else:
        col = hex_to_android(fill)
        items.append(f'    <path android:fillColor="{col}" android:pathData="{dd}"/>')

xml = (
'<?xml version="1.0" encoding="utf-8"?>\n'
'<!-- Auto-generated from logo-on-dark.svg by tools/make_logo.py. Do not edit by hand. -->\n'
'<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
'    xmlns:aapt="http://schemas.android.com/aapt"\n'
f'    android:width="{WDP}" android:height="{HDP}"\n'
f'    android:viewportWidth="{W}" android:viewportHeight="{H}">\n'
+ "\n".join(items) + '\n</vector>\n')

os.makedirs(os.path.dirname(OUT), exist_ok=True)
open(OUT, "w").write(xml)
print(f"wrote {OUT}: {len(paths)} paths, {gcount} gradients, viewport {W}x{H}")
