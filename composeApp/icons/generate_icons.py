#!/usr/bin/env python3
"""Regenerate every YapYap brand asset from a single source: ``yap_icon.svg``.

Run from anywhere::

    python3 composeApp/icons/generate_icons.py

What it produces (do not hand-edit the outputs):

* ``src/commonMain/composeResources/drawable/yap_mark.xml``
  full-detail glyph (white + pink knockouts, **no disc** — the disc comes
  from the composable background, so one asset serves the pink logo and the
  themed-grey mono mark).
* ``src/commonMain/composeResources/drawable/yap_mark_mono.xml``
  white-only silhouette for the quiet mono mark (tinted by the theme; the
  dark side is theme grey, never pure black).
* ``androidApp/src/main/res/drawable-v24/ic_launcher_foreground.xml``
  the glyph without its disc, centred in the 108 dp adaptive viewport, the body
  continued to the canvas edge so any launcher mask crops it cleanly.
* ``androidApp/src/main/res/drawable/ic_launcher_background.xml``
  solid Yap pink (adaptive background: the icon's shape is the launcher's).
* ``androidApp/src/main/res/mipmap-*/ic_launcher{,_round}.png`` (48–192 px),
  iOS ``AppIcon`` 1024 px (a full square, iOS crops it), ``src/jvmMain/resources/app-icon.png`` (256 px,
  dev-window icon), ``icons/icon-linux.png`` (512), ``icons/icon-windows.ico``
  (multi-size), ``icons/icon-macos.icns`` (the iOS art cut to a rounded square).

Requirements: ``inkscape`` (SVG raster), ImageMagick ``magick``/``convert``
(ICO), and Pillow (``pip install pillow``, ICNS and iOS). The script fails loudly when
a tool is missing instead of writing half the assets.

After tweaking the icon: edit ``yap_icon.svg``, re-run, rebuild the app
(``./gradlew :composeApp:compileKotlinJvm`` picks up the CMP drawables).
"""

import math
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent  # repo root
SRC = HERE / "yap_icon.svg"

PINK = "#FF4A74"
SVG_NS = "{http://www.w3.org/2000/svg}"

# The source disc (yap_icon.svg's ellipse) and where the white body runs into its edge, in source units. The body's
# top edge meets the disc at BODY_TOP heading down-left at BODY_TOP_SLOPE (dy per dx); the neck's right edge meets
# it at NECK_BOTTOM flaring right at NECK_SLOPE (dx per dy). Measured from the source; re-measure if the glyph changes.
DISC_CX, DISC_CY, DISC_R = 460.286, 460.038, 460.286
BODY_TOP, BODY_TOP_SLOPE = (37.0, 640.0), 0.3
NECK_BOTTOM, NECK_SLOPE = (460.0, 920.0), 0.4
# The disc's diameter on the 108 dp adaptive canvas: the glyph stays inside the 72 dp a launcher's mask shows.
ADAPTIVE_DISC = 72


def body_extension(scale: float) -> str:
    """The white body continued beyond the disc to the adaptive canvas's left and bottom edges, as a polygon in
    source units: out along the body's top edge and the neck's right edge, back along the disc's arc."""
    margin = (108 - ADAPTIVE_DISC) / 2 / scale + 20  # source units from the disc to past the canvas edge
    left = DISC_CX - DISC_R - margin
    bottom = DISC_CY + DISC_R + margin
    (ax, ay), (bx, by) = BODY_TOP, NECK_BOTTOM
    pts = [(ax, ay), (left, ay + BODY_TOP_SLOPE * (ax - left)), (left, bottom),
           (bx + NECK_SLOPE * (bottom - by), bottom), (bx, by)]
    a0 = math.atan2(by - DISC_CY, bx - DISC_CX)
    a1 = math.atan2(ay - DISC_CY, ax - DISC_CX)
    steps = 24
    inner = DISC_R - 2  # just inside the edge, so no hairline shows between the fill and the glyph
    pts += [(DISC_CX + inner * math.cos(a0 + (a1 - a0) * i / steps),
             DISC_CY + inner * math.sin(a0 + (a1 - a0) * i / steps)) for i in range(steps + 1)]
    return "M" + "L".join(f"{x:.2f} {y:.2f}" for x, y in pts) + "Z"


# Apple's macOS icon grid on a 1024 px canvas: a rounded square with a transparent margin, which macOS doesn't add itself.
MAC_CANVAS, MAC_SQUARE, MAC_RADIUS = 1024, 824, 185


def square_art(paths, vb_w: float, size: float) -> str:
    """The icon without its disc, filling a size x size square: pink to the edges, the body continued into the corner."""
    s = size / vb_w
    fills = [("#FFFFFF", body_extension(ADAPTIVE_DISC / vb_w)), *paths]
    return (f'<rect width="{size}" height="{size}" fill="{PINK}"/><g transform="scale({s})">'
            + "".join(f'<path fill="{fill}" d="{d}"/>' for fill, d in fills) + "</g>")


def ios_svg(paths, vb_w: float) -> str:
    """A full square: iOS crops it to its own shape."""
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">{square_art(paths, vb_w, 1024)}</svg>'


def mac_svg(paths, vb_w: float) -> str:
    """The same art cut to a rounded square."""
    edge = (MAC_CANVAS - MAC_SQUARE) / 2
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {MAC_CANVAS} {MAC_CANVAS}">'
            f'<clipPath id="shape"><rect width="{MAC_SQUARE}" height="{MAC_SQUARE}" rx="{MAC_RADIUS}"/></clipPath>'
            f'<g transform="translate({edge} {edge})"><g clip-path="url(#shape)">'
            f'{square_art(paths, vb_w, MAC_SQUARE)}</g></g></svg>')


# ---------------------------------------------------------------- SVG parsing

def parse_icon(src: Path):
    """Return (fills, viewbox): fills is [(fill_hex, path_d)] for every filled
    path (stroke-only hairlines are sub-pixel at icon sizes — dropped)."""
    tree = ET.parse(src)
    root = tree.getroot()
    fills = {}
    for style in root.iter(f"{SVG_NS}style"):
        for m in re.finditer(r"\.(cls-\d+)\{([^}]*)\}", style.text or ""):
            props = dict(p.split(":") for p in m.group(2).split(";") if p)
            fills[m.group(1)] = props.get("fill", "none").strip().upper()
    paths = []
    for p in root.iter():
        if p.tag != f"{SVG_NS}path":
            continue
        fill = fills.get(p.get("class"), "NONE")
        if fill in ("NONE", "") or not p.get("d"):
            continue
        if not re.fullmatch(r"#[0-9A-F]{6}", fill):
            raise ValueError(f"unexpected paint {fill!r} — extend the script first")
        paths.append((fill, p.get("d")))
    vb = [float(v) for v in root.get("viewBox").split()]
    return paths, vb


def fmt(v: float) -> str:
    t = f"{v:.2f}".rstrip("0").rstrip(".")
    return "0" if t in ("-0", "") else t


def scale_path(d: str, s: float, tx: float = 0.0, ty: float = 0.0) -> str:
    """Affine-transform absolute path data. Only M/C/L/Z occur in our source;
    anything else aborts instead of silently mangling the artwork."""
    toks = re.findall(r"[MLCZmlcz]|-?\d*\.?\d+", d)
    out, cmd, nums = [], None, []

    def flush() -> str:
        coords = [float(n) for n in nums]
        pts = [
            fmt(coords[i] * s + tx) + "," + fmt(coords[i + 1] * s + ty)
            for i in range(0, len(coords), 2)
        ]
        return cmd + ",".join(pts)

    for t in toks:
        if t in "MLCZ":
            if cmd is not None:
                out.append(flush())
                nums = []
            cmd = t
        elif t in "mlcz":
            raise ValueError(f"relative path command {t!r} — extend scale_path first")
        else:
            nums.append(t)
    if cmd is not None:
        out.append(flush())
    return "".join(out)


def vector_xml(items, viewport: int, dp: str) -> str:
    lines = [
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
        f'        android:width="{dp}" android:height="{dp}"',
        f'        android:viewportWidth="{viewport}" android:viewportHeight="{viewport}">',
    ]
    lines += [
        f'    <path android:fillColor="{fill}" android:pathData="{d}"/>'
        for fill, d in items
    ]
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


# ------------------------------------------------------------------ rastering

def need(prog: str, why: str) -> str:
    path = shutil.which(prog)
    if path is None:
        sys.exit(f"error: {prog!r} not found ({why}); install it and re-run")
    return path


def raster(svg: Path, png: Path, size: int) -> None:
    inkscape = need("inkscape", "SVG rasterization")
    subprocess.run(
        [inkscape, str(svg), "--export-type=png",
         f"--export-filename={png}", "-w", str(size), "-h", str(size)],
        check=True, capture_output=True,
    )


def make_ico(png256: Path, ico: Path) -> None:
    magick = shutil.which("magick") or shutil.which("convert")
    if magick is None:
        sys.exit("error: neither 'magick' nor 'convert' found (ICO export)")
    subprocess.run(
        [magick, str(png256), "-define",
         "icon:auto-resize=256,128,64,48,32,16", str(ico)],
        check=True, capture_output=True,
    )


def pillow_image():
    try:
        from PIL import Image
    except ImportError:
        sys.exit("error: Pillow missing (ICNS and iOS export); pip install pillow")
    return Image


def make_icns(png1024: Path, icns: Path) -> None:
    pillow_image().open(png1024).save(icns)


def drop_alpha(png: Path) -> None:
    """An iOS app icon must not have an alpha channel."""
    pillow_image().open(png).convert("RGB").save(png)


# ---------------------------------------------------------------------- main

def main() -> None:
    if not SRC.is_file():
        sys.exit(f"error: source not found: {SRC}")
    paths, vb = parse_icon(SRC)
    if not paths:
        sys.exit("error: no filled paths parsed — source format changed?")
    _, _, vb_w, vb_h = vb
    assert vb_w == vb_h, "non-square viewBox — extend the script first"
    written = []

    def write(dest: Path, content: str | bytes) -> None:
        dest.parent.mkdir(parents=True, exist_ok=True)
        mode = "wb" if isinstance(content, bytes) else "w"
        with open(dest, mode) as f:
            f.write(content)
        written.append(dest)

    # 1–2. CMP glyph vectors (viewport 920, no disc).
    k = 920 / vb_w
    write(ROOT / "composeApp/src/commonMain/composeResources/drawable/yap_mark.xml",
          vector_xml([(f, scale_path(d, k)) for f, d in paths], 920, "48dp"))
    write(ROOT / "composeApp/src/commonMain/composeResources/drawable/yap_mark_mono.xml",
          vector_xml([(f, scale_path(d, k)) for f, d in paths if f == "#FFFFFF"], 920, "48dp"))

    # 3–4. Android adaptive icon (viewport 108). The launcher crops it to its own shape (a rounded square on most),
    # so the disc is not drawn: the pink background is the shape, and the glyph sits in the middle at
    # ADAPTIVE_DISC dp, inside what every mask keeps. Where the glyph meets the disc's edge (the body, lower left)
    # it is continued to the canvas edge instead of being cut along a circle no one sees.
    s = ADAPTIVE_DISC / vb_w
    tx, ty = 54 - DISC_CX * s, 54 - DISC_CY * s
    fg = [("#FFFFFF", scale_path(body_extension(s), s, tx, ty))]
    fg += [(f, scale_path(d, s, tx, ty)) for f, d in paths]
    res = ROOT / "androidApp/src/main/res"
    write(res / "drawable-v24/ic_launcher_foreground.xml", vector_xml(fg, 108, "108dp"))
    write(res / "drawable/ic_launcher_background.xml",
          '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
          '        android:width="108dp"\n'
          '        android:height="108dp"\n'
          '        android:viewportWidth="108"\n'
          '        android:viewportHeight="108">\n'
          '    <path\n'
          f'            android:fillColor="{PINK}"\n'
          '            android:pathData="M0,0h108v108h-108z"/>\n'
          "</vector>\n")

    # 5–8. Rasters, all from the single SVG.
    with tempfile.TemporaryDirectory(prefix="yapicons") as tmp:
        tmp = Path(tmp)
        p256 = tmp / "icon-256.png"
        raster(SRC, p256, 256)

        for d, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72),
                        ("mipmap-xhdpi", 96), ("mipmap-xxhdpi", 144),
                        ("mipmap-xxxhdpi", 192)]:
            png = tmp / f"icon-{size}.png"
            raster(SRC, png, size)
            data = png.read_bytes()
            for name in ("ic_launcher.png", "ic_launcher_round.png"):
                write(res / d / name, data)  # disc is circular; round == square

        square_svg = tmp / "square.svg"
        ios1024 = tmp / "ios-1024.png"
        square_svg.write_text(ios_svg(paths, vb_w))
        raster(square_svg, ios1024, 1024)
        drop_alpha(ios1024)
        write(ROOT / "iosApp/iosApp/Assets.xcassets/AppIcon.appiconset/app-icon-1024.png",
              ios1024.read_bytes())
        write(ROOT / "composeApp/src/jvmMain/resources/app-icon.png", p256.read_bytes())
        p512 = tmp / "icon-512.png"
        raster(SRC, p512, 512)
        write(HERE / "icon-linux.png", p512.read_bytes())

        make_ico(p256, HERE / "icon-windows.ico")
        written.append(HERE / "icon-windows.ico")
        mac1024 = tmp / "mac-1024.png"
        square_svg.write_text(mac_svg(paths, vb_w))
        raster(square_svg, mac1024, 1024)
        make_icns(mac1024, HERE / "icon-macos.icns")
        written.append(HERE / "icon-macos.icns")

    print(f"source: {SRC}")
    for dest in written:
        print(f"  wrote {dest.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
