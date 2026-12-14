#!/usr/bin/env python3
"""
Builds BleedSeed's photo editor module from the Seedling web app.

    python3 tools/build_editor.py /path/to/seedling

Copies seedling/www into app/src/main/assets/editor and adapts it:
  * red accent and warm neutrals instead of Seedling's greens (light and dark)
  * no splash screen, no Seedling name or logo, no Seedling about/legal pages
  * only the light "Fast" AI model (U²-Net-p, 4.6 MB); the 46 MB Detailed model is left out
  * native.js (Capacitor glue) is replaced by bleedseed.js (the vault bridge)
Run it again whenever Seedling changes.
"""
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE.parent / "app/src/main/assets/editor"
BRIDGE = HERE / "editor/bleedseed.js"

# Seedling colour -> BleedSeed colour. Accent greens become reds; green-tinted greys become warm greys.
COLORS = {
    # light
    "#23864A": "#C7362F", "#DCEFE1": "#F6DEDB", "#DDF3E5": "#F7DFDC", "#F3FAF5": "#FCF4F3",
    "#E9EBE4": "#ECE9E7", "#FBFCF8": "#FCFAF9", "#1D2320": "#231D1D", "#5E6762": "#6A6060",
    "#CDD2CA": "#D8D0CE", "#F4F5F0": "#F6F3F2", "#DADDD5": "#DFDAD8", "#F2F4F2": "#F4F1F0",
    "#E9ECEA": "#EDE9E8", "#3FA36A": "#D9493F",
    # dark
    "#5FCF85": "#F06A62", "#1D3A28": "#3D1F1D", "#0E2416": "#2B0D0B", "#16301F": "#3A1A19",
    "#1A211D": "#221B1B", "#171B19": "#1B1717", "#232826": "#282322", "#EDEFEA": "#EFEBEA",
    "#9BA49E": "#A39A99", "#343B37": "#3C3433", "#101312": "#121010", "#1C211F": "#211C1B",
    "#232926": "#2A2423", "#1E2321": "#231E1D", "#4CD07D": "#F27C72",
}
RGBA = {"rgba(35,134,74,": "rgba(199,54,47,", "rgba(95,207,133,": "rgba(240,106,98,"}

HOME_ICON = ('<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.9" '
             'stroke-linecap="round" stroke-linejoin="round"><path d="M4 11 12 4l8 7"/><path d="M6 9.5V20h12V9.5"/></svg>')
BACK_BTN = ('<button class="icon" id="vaultBack" aria-label="Back to BleedSeed" style="color:var(--ink);margin-left:-8px">'
            '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round">'
            '<path d="M15 5l-7 7 7 7"/></svg></button>')


QUICK_ICONS = {
    "enhance": '<path d="M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1"/><circle cx="12" cy="12" r="3.2"/>',
    "retouch": '<circle cx="12" cy="10" r="5.5"/><path d="M9.6 9.5h.01M14.4 9.5h.01M9.8 12.3q2.2 1.6 4.4 0M6.5 21q1.8-3.5 5.5-3.5t5.5 3.5"/>',
    "blur": '<circle cx="12" cy="9" r="3.5"/><path d="M5.5 20q1.5-5 6.5-5t6.5 5"/><path d="M3 4.5h.01M3 9h.01M3 13.5h.01M21 4.5h.01M21 9h.01M21 13.5h.01" stroke-width="2.6"/>',
    "background": '<rect x="3.5" y="4.5" width="17" height="15" rx="3"/><path d="M3.5 15l5-4.5 4 3.5 3-2.5 5 4"/><circle cx="15.5" cy="9" r="1.5"/>',
    "remove": '<path d="M7 17.5l-3-3q-1-1 0-2l8.5-8.5q1-1 2 0l5 5q1 1 0 2l-8 8H8.5z"/><path d="M9.5 9.5l5.5 5.5M8.5 20.5h12"/>',
    "upscale": '<path d="M14 4h6v6M10 20H4v-6M20 4l-6.5 6.5M4 20l6.5-6.5"/>',
}


def must(pattern, repl, s, flags=re.S, count=0):
    out, n = re.subn(pattern, repl, s, count=count, flags=flags)
    if n == 0:
        sys.exit(f"build_editor: pattern not found, Seedling changed? -> {pattern[:70]}")
    return out


def recolor_greens(path):
    """Turns the green backdrop in a quick-action thumbnail into the matching soft red."""
    try:
        from PIL import Image
    except ImportError:
        print("build_editor: Pillow not installed, thumbnail left green"); return
    im = Image.open(path).convert("HSV")
    px = im.load()
    for y in range(im.height):
        for x in range(im.width):
            h, sat, v = px[x, y]
            if 38 <= h <= 135 and sat > 10:      # PIL hue 0-255: ~54-190 degrees = greens
                px[x, y] = ((h + 255 - 88) % 256 if h > 88 else 2, sat, v)
    im.convert("RGB").save(path, quality=90)


def lean_home(s):
    """Replaces Seedling's home with a lean one that matches BleedSeed: no sample photo, no hero art."""
    gear = re.search(r'<button class="icon gear" id="homeGear".*?</button>', s, re.S)
    if not gear:
        sys.exit("build_editor: settings button not found, Seedling changed?")
    home = (HERE / "editor/home.html").read_text(encoding="utf-8").replace("%GEAR%", gear.group(0))
    s = must(r'<div class="home" id="home"><div class="home-in">.*?<div class="galgrid" id="galGrid"></div>\s*</div>\s*</div></div>', home.strip(), s)
    s = must(r"</style>", (HERE / "editor/home.css").read_text(encoding="utf-8") + "</style>", s, count=1)
    icons = ",".join(
        f"{k}:'<svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"1.9\" stroke-linecap=\"round\" stroke-linejoin=\"round\">{v}</svg>'"
        for k, v in QUICK_ICONS.items())
    s = must(r"'Background Changer'", "'Background'", s, count=1)
    s = must(r"const QUICK = ", "const QI = {" + icons + "};\nconst QUICK = ", s, count=1)
    s = must(r'l\.innerHTML = `<img alt="" src="home/\$\{img\}\.jpg"><span>\$\{label\}</span>`',
             'l.innerHTML = `<i class="bs-badge">${QI[img] || ""}</i><span>${label}</span>`', s)
    # don't load the sample photo at start; the editor opens on a plain canvas until a photo is chosen
    s = must(r"try \{ const r = await fetch\('sample\.jpg'\);.*?catch \(e\) \{\}", "", s, count=1)
    return s


VIEW_JS = r"""
/* BleedSeed: two fingers always zoom and move the view of the canvas; a layer changes only through its handles */
var vpt = new Map(), VZ = 1, VX = 0, VY = 0;   // var: fitStage() can run before this line
function viewChip(){
  let c = document.getElementById('vzChip');
  if (!c) { c = document.createElement('button'); c.id = 'vzChip'; c.className = 'vz-chip'; c.onclick = () => viewReset(true); $('#stageArea').appendChild(c); }
  c.hidden = Math.abs(VZ - 1) < .01 && !VX && !VY; c.textContent = Math.round(VZ * 100) + '%  ·  Fit';
}
function viewApply(){ stage.style.transformOrigin = '0 0'; stage.style.transform = (VZ === 1 && !VX && !VY) ? '' : `translate(${VX}px,${VY}px) scale(${VZ})`; viewChip(); draw(); }
function viewReset(anim){
  VZ = 1; VX = 0; VY = 0;
  if (anim) { stage.style.transition = 'transform .2s ease'; setTimeout(() => { stage.style.transition = ''; }, 220); }
  viewApply();
}
function viewClamp(){
  const w = stage.offsetWidth, h = stage.offsetHeight, m = .35;
  VX = Math.min(Math.max(VX, Math.min(0, w - w * VZ) - w * m), Math.max(0, w - w * VZ) + w * m);
  VY = Math.min(Math.max(VY, Math.min(0, h - h * VZ) - h * m), Math.max(0, h - h * VZ) + h * m);
}
function viewStart(){
  const g = gesture;
  // a first finger may already have started moving or resizing a layer: put it back, the view takes over
  if (g && g.type === 'drag' && g.x0 !== undefined) { g.L.x = g.x0; g.L.y = g.y0; }
  if (g && g.type === 'handle') { g.L.scale = g.scale; g.L.rot = g.rot; }
  const [a, b] = [...vpt.values()]; if (!b) return;
  const r = stage.getBoundingClientRect();
  gesture = { type: 'view', d: Math.hypot(b[0] - a[0], b[1] - a[1]) || 1, mid: [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2], z: VZ, x: VX, y: VY, bx: r.left - VX, by: r.top - VY };
  draw();
}
function viewMove(){
  const g = gesture, [a, b] = [...vpt.values()]; if (!b) return;
  const mid = [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2];
  const z = Math.min(12, Math.max(.5, g.z * Math.hypot(b[0] - a[0], b[1] - a[1]) / g.d));
  // the canvas point that was under the fingers stays under them
  const qx = (g.mid[0] - g.bx - g.x) / g.z, qy = (g.mid[1] - g.by - g.y) / g.z;
  VZ = z; VX = mid[0] - g.bx - z * qx; VY = mid[1] - g.by - z * qy;
  viewClamp(); viewApply();
}
function viewEnd(){ if (VZ < 1) viewReset(true); else if (VZ < 1.04) viewReset(true); }
"""

VIEW_CSS = (".vz-chip{position:absolute;top:10px;left:50%;transform:translateX(-50%);z-index:6;border:0;border-radius:99px;"
            "padding:7px 14px;background:color-mix(in srgb, var(--ink) 82%, transparent);color:var(--sheet);"
            "font:600 12.5px var(--mono);letter-spacing:.02em}.vz-chip[hidden]{display:none}")


def canvas_view(s):
    """Two fingers zoom and pan the canvas view (never a layer); layers change only through their handles."""
    s = must(r"const ptrs = new Map\(\); let gesture = null;", lambda m: VIEW_JS + m.group(0), s, count=1)
    s = must(r"if \(e\.isPrimary\) \{ ptrs\.clear\(\); gesture = null; \}", "if (e.isPrimary) { ptrs.clear(); vpt.clear(); gesture = null; }", s, count=1)
    s = must(r"const p = docPt\(e\); ptrs\.set\(e\.pointerId, p\);", "const p = docPt(e); ptrs.set(e.pointerId, p); vpt.set(e.pointerId, [e.clientX, e.clientY]);", s)
    s = must(r"  if \(ptrs\.size === 2 && L && !L\.locked\) \{\n    const \[a, b\] = \[\.\.\.ptrs\.values\(\)\];\n    gesture = \{ type: 'pinch'.*?\n    return;\n  \}",
             "  if (ptrs.size >= 2) { viewStart(); return; }", s, count=1)
    s = must(r"gesture = \{ type: 'drag', L: hit, off: \[p\[0\] - hit\.x, p\[1\] - hit\.y\] \}",
             "gesture = { type: 'drag', L: hit, off: [p[0] - hit.x, p[1] - hit.y], x0: hit.x, y0: hit.y }", s, count=1)
    s = must(r"gesture = \{ type: 'drag', L, off: gesture\.off \}", "gesture = { type: 'drag', L, off: gesture.off, x0: L.x, y0: L.y }", s, count=1)
    s = must(r"  if \(!gesture \|\| gesture\.type === 'act'\) return; const L = gesture\.L;",
             "  if (gesture && gesture.type === 'view') { viewMove(); return; }\n  if (!gesture || gesture.type === 'act') return; const L = gesture.L;", s, count=1)
    s = must(r"const p = ptrs\.get\(e\.pointerId\); ptrs\.delete\(e\.pointerId\);",
             "const p = ptrs.get(e.pointerId); ptrs.delete(e.pointerId); vpt.delete(e.pointerId);\n"
             "  if (gesture && gesture.type === 'view') { if (ptrs.size < 2) { gesture = null; viewEnd(); } return; }", s, count=1)
    s = must(r"stage\.addEventListener\('wheel', e => \{ const L = sel\(\); if \(!L \|\| L\.locked\) return; e\.preventDefault\(\); L\.scale = Math\.max\(\.05, L\.scale \* Math\.exp\(-e\.deltaY \* \.0015\)\); draw\(\); \}, \{ passive: false \}\);",
             "stage.addEventListener('wheel', e => { e.preventDefault(); const r = stage.getBoundingClientRect(), z0 = VZ, bx = r.left - VX, by = r.top - VY;"
             " const z = Math.min(12, Math.max(1, VZ * Math.exp(-e.deltaY * .0015))), qx = (e.clientX - bx - VX) / z0, qy = (e.clientY - by - VY) / z0;"
             " VZ = z; VX = e.clientX - bx - z * qx; VY = e.clientY - by - z * qy; if (VZ < 1.04) { VZ = 1; VX = 0; VY = 0; } viewClamp(); viewApply(); }, { passive: false });", s, count=1)
    s = must(r"function fitStage\(\)\{ fitInto\(stage, \$\('#stageArea'\), W, H\); draw\(\); \}",
             "function fitStage(){ fitInto(stage, $('#stageArea'), W, H); if (typeof viewReset === 'function') viewReset(); draw(); }", s, count=1)
    s = must(r"</style>", VIEW_CSS + "</style>", s, count=1)
    return s


def main():
    seed = Path(sys.argv[1] if len(sys.argv) > 1 else "../seedling").resolve()
    www = seed / "www"
    if not (www / "index.html").exists():
        sys.exit(f"build_editor: no Seedling web app at {www}")

    if OUT.exists():
        shutil.rmtree(OUT)
    shutil.copytree(www, OUT, ignore=shutil.ignore_patterns("models", "native.js", "config.js", ".*"))

    p = OUT / "index.html"
    s = p.read_text(encoding="utf-8")

    for a, b in COLORS.items():
        s = re.sub(re.escape(a), b, s, flags=re.I)
    for a, b in RGBA.items():
        s = s.replace(a, b)

    # identity: no name, no splash
    s = must(r"<title>Seedling</title>", "<title>Editor</title>", s)
    s = re.sub(r'<meta name="(description|application-name|author|apple-mobile-web-app-title)"[^>]*>\n?', "", s)
    s = re.sub(r'<link rel="icon"[^>]*>\n?', "", s)
    s = must(r'<div class="splash" id="splash".*?by SlopLVI</div></div></div>\n?', "", s)
    s = must(r'(<button class="brand brandbtn" id="homeBtn" aria-label="Home">)<svg class="sprout-ic".*?</svg>Seedling(</button>)',
             r"\g<1>" + HOME_ICON + r"\g<2>", s)
    s = lean_home(s)
    s = canvas_view(s)
    s = must(r"const APP = \{ name: 'Seedling'", "const APP = { name: 'BleedSeed'", s)
    s = must(r"const IS_NATIVE = [^;]+;", "const IS_NATIVE = true;", s)
    # the home screen no longer waits for a splash to finish
    s = re.sub(r"animation-delay:1\.(\d\d?)s", lambda m: f"animation-delay:{(int(m.group(1).ljust(2, '0')) - 10) / 100:.2f}s", s)
    # no config.js; the vault bridge replaces the Capacitor glue
    s = must(r'<script src="config\.js"></script>\n?', "", s)
    s = must(r'<script src="native\.js"></script>', '<script src="bleedseed.js"></script>', s)

    p.write_text(s, encoding="utf-8")
    shutil.copy(BRIDGE, OUT / "bleedseed.js")
    # the lean home uses icons, so the sample photo and thumbnails aren't needed
    for f in ["sample.jpg", "home"]:
        t = OUT / f
        shutil.rmtree(t) if t.is_dir() else t.unlink(missing_ok=True)

    # sanity: nothing green or Seedling-branded left in what the user sees
    left = [c for c in COLORS if c.lower() in s.lower()]
    if left:
        sys.exit(f"build_editor: colours left behind: {left}")
    size = sum(f.stat().st_size for f in OUT.rglob("*") if f.is_file())
    print(f"editor built: {OUT} ({size / 1e6:.1f} MB)")


if __name__ == "__main__":
    main()
