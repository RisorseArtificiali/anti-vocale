#!/usr/bin/env python3
"""TASK-1182: generate docs/accessibility-audit.md from ui/theme/Theme.kt.

Computes WCAG 2.1 contrast ratios for the color pairings Anti-Vocale
actually renders (the in-use list below comes from grepping the UI sources
for colorScheme role usage; keep it in sync when a new pairing ships).
Static themes only: the app defines three brands x light/dark and no
dynamic color, so every pairing is deterministic and JVM/python-computable.

Alpha composites use straight sRGB channel blending: an Icon tint
with alpha over an opaque surface is blended by the GPU render
pipeline in display (gamma-encoded sRGB) space, not by Compose's
Color.compositeOver (which composites in linear light; under that
model the light-scheme icon rows would fail 3:1, so the verdicts
hinge on the sRGB rendering path). TASK-1186 device-verified on
emulator-5600: the History no-results icon (onSurfaceVariant @0.65
over DefaultLight background) sampled as exactly #858F9C, the sRGB
prediction to the byte; the linear model lands 20-31/255 per channel
away (#A4A8B0). The 0.65 icons sit on the scaffold's container, and
M3 1.5.0's Scaffold default containerColor is the BACKGROUND role
(bytecode: ColorScheme.getBackground in ScaffoldKt), so those rows
blend over background, not surface.

Usage: python3 scripts/gen_accessibility_audit.py [--docs-page docs/accessibility-audit.md]
Prints the failures to stdout; exits 1 only on a parse error, never on a
contrast failure (the doc is the deliverable, follow-up tasks carry fixes).
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
THEME = REPO / "app/src/main/java/com/antivocale/app/ui/theme/Theme.kt"
DOCS_PAGE = REPO / "docs/accessibility-audit.md"

# (foreground, background, kind, where) for every pairing the UI renders.
# kind: text (>=4.5), large (>=3.0, large text 18pt+/14pt bold), ui (>=3.0,
# icons/bars/meaningful graphics), decorative (no requirement, recorded).
IN_USE_PAIRS = [
    ("onBackground", "background", "text", "screen scaffolds, base body text"),
    ("onSurface", "surface", "text", "cards, sheets, dialogs base text"),
    ("onSurface", "surfaceContainer", "text", "elevated containers (M3 dialogs)"),
    ("onSurface", "surfaceContainerHigh", "text", "elevated containers"),
    ("onSurface", "surfaceContainerHighest", "text", "highest containers"),
    ("onSurfaceVariant", "surface", "text", "secondary text: metric labels, subtitles"),
    ("onSurfaceVariant", "surfaceVariant", "text", "text on variant cards / header blocks"),
    ("onSurfaceVariant", "surfaceContainerHighest", "text", "text on highest containers"),
    ("primary", "surface", "text", "links; also icons/bars"),
    ("primary", "surfaceVariant", "ui", "filled metric segments on family cards"),
    ("outline", "surface", "ui", "empty metric segments (TASK-1183 fix)"),
    ("outline", "surfaceVariant", "ui", "empty metric segments (family cards)"),
    ("onPrimary", "primary", "text", "buttons, Active pill text"),
    ("onSecondaryContainer", "secondaryContainer", "text", "award chips (TASK-1185 fix)"),
    ("onSecondary", "secondary", "text", "brand-secondary sites: catalog variant badge, VadAdvisoryCard dismiss (TASK-1185 tradeoffs)"),
    ("onPrimaryContainer", "primaryContainer", "text", "primary containers"),
    ("error", "surface", "text", "error text on cards/sheets"),
    ("error", "surfaceVariant", "text", "error text on variant cards"),
    ("onErrorContainer", "errorContainer", "text", "error banners/cards/chips: interrupted banner, wiped-imports banner, OAuth error card, no-fit FitChip (TASK-1186)"),
    ("primary", "errorContainer", "text", "unstyled TextButton actions on error banners: Dismiss (interrupted), Forget (wiped imports); M3's TextButton default content color is primary (TASK-1186 review)"),
    ("error", "errorContainer", "text", "OAuth error-card icon tint on the errorContainer card (TASK-1186 review)"),
    ("secondary", "surfaceVariant", "ui", "History status icons: PROCESSING/PAUSED tint on row cards (TASK-1186)"),
    ("tertiary", "surface", "text", "tertiary accents"),
]
# Alpha composites: (foreground, alpha, background, kind, where).
# TASK-1183 removed the empty-segment alpha rows (they failed 3:1 in all
# six schemes; the fix uses the pinned full `outline` role, tracked in the
# IN_USE_PAIRS table above).
# TASK-1186 pixel-verified: the 0.65 History icons sit on the scaffold
# container (M3 default = background role), not surface.
IN_USE_ALPHAS = [
    ("onSurfaceVariant", 0.65, "background", "ui", "History empty/no-results state icons (TASK-1184 fix; the where-text corrected by TASK-1186 review: the 0.65 consumers are the empty-history and search-no-results icons)"),
    ("surfaceVariant", 0.3, "surface", "decorative", "ModelTab download veil"),
    ("primaryContainer", 0.5, "surface", "decorative", "PromptSettings row tint"),
    ("outlineVariant", 0.3, "surface", "decorative", "History dividers"),
]
REQUIRED = {"text": 4.5, "large": 3.0, "ui": 3.0, "decorative": 1.0}

SCHEME_RE = re.compile(
    r"(?P<name>\w+) = (?P<mode>dark|light)ColorScheme\((?P<body>.*?)\n\)", re.S)
ROLE_RE = re.compile(r"(\w+) = Color\(0x([0-9A-Fa-f]{8})\)")


def parse_schemes():
    schemes = {}
    for m in SCHEME_RE.finditer(THEME.read_text()):
        roles = {k: int(v, 16) for k, v in ROLE_RE.findall(m.group("body"))}
        schemes[m.group("name")] = roles
    if len(schemes) != 6:
        sys.exit(f"parse error: expected 6 schemes, found {sorted(schemes)}")
    return schemes


def channels(argb):
    return ((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF)


def linearize(c):
    c /= 255.0
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def luminance(argb):
    r, g, b = channels(argb)
    return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)


def ratio(fg, bg):
    l1, l2 = sorted((luminance(fg), luminance(bg)), reverse=True)
    return (l1 + 0.05) / (l2 + 0.05)


def blend(fg, bg, alpha):
    """sRGB straight alpha blend over an opaque background."""
    f, b = channels(fg), channels(bg)
    out = tuple(round(a * fc + (1 - a) * bc) for fc, bc, a in zip(f, b, (alpha,) * 3))
    return (0xFF << 24) | (out[0] << 16) | (out[1] << 8) | out[2]


def main():
    docs = sys.argv[sys.argv.index("--docs-page") + 1] if "--docs-page" in sys.argv else str(DOCS_PAGE)
    schemes = parse_schemes()
    failures = []
    lines = [
        "# Visual accessibility audit: text contrast per theme",
        "",
        "<!-- GENERATED by scripts/gen_accessibility_audit.py (TASK-1182); do not",
        "edit by hand. Ratios are WCAG 2.1 relative-luminance contrast over the",
        "static Theme.kt palettes (the app ships no dynamic color). Alpha rows",
        "are straight sRGB blends over the listed background. -->",
        "",
        "Thresholds: text 4.5:1; large text and meaningful graphics (icons,",
        "metric segments) 3:1; decorative elements carry no requirement and are",
        "recorded for completeness. FAIL rows need a follow-up fix task.",
        "",
    ]
    for name, roles in schemes.items():
        lines += [f"## {name}", "", "| Foreground | Background | Ratio | Needs | Where | Verdict |",
                  "|---|---|---|---|---|---|"]
        for fg, bg, kind, where in IN_USE_PAIRS:
            if fg not in roles or bg not in roles:
                lines.append(f"| {fg} | {bg} | (role missing) | {REQUIRED[kind]} | {where} | UNKNOWN |")
                continue
            r = ratio(roles[fg], roles[bg])
            ok = r >= REQUIRED[kind]
            if not ok:
                failures.append((name, fg, "", bg, r, REQUIRED[kind], where))
            lines.append(
                f"| {fg} | {bg} | {r:.2f} | {REQUIRED[kind]} | {where} | {'PASS' if ok else '**FAIL**'} |")
        for fg, alpha, bg, kind, where in IN_USE_ALPHAS:
            if fg not in roles or bg not in roles:
                # Roles the app does not override (outlineVariant) fall back
                # to the material3 baseline; the script does not guess their
                # values, the row stays UNKNOWN for the device-measured pass.
                lines.append(
                    f"| {fg} @{alpha} | {bg} | (M3 default) | {REQUIRED[kind]} | {where} | UNKNOWN |")
                continue
            composited = blend(roles[fg], roles[bg], alpha)
            r = ratio(composited, roles[bg])
            ok = r >= REQUIRED[kind]
            if not ok:
                failures.append((name, fg, f"@{alpha}", bg, r, REQUIRED[kind], where))
            lines.append(
                f"| {fg} @{alpha} | {bg} | {r:.2f} | {REQUIRED[kind]} | {where} | "
                f"{'PASS' if ok else ('**FAIL**' if kind != 'decorative' else 'n/a (decorative)')} |")
        # TASK-383 rating badges: fixed dark colors with white badge text.
        lines += ["", f"Fixed pairs ({name}): ", ""]
        for label, fg, bg in [
            ("SpeedRating FAST/green vs white text", 0xFF1B5E20, 0xFFFFFFFF),
            ("SpeedRating GOOD/green vs white text", 0xFF33691E, 0xFFFFFFFF),
            ("SpeedRating MODERATE/orange vs white text", 0xFF8E4B00, 0xFFFFFFFF),
            ("SpeedRating SLOW/red vs white text", 0xFFA31515, 0xFFFFFFFF),
        ]:
            r = ratio(fg, bg)
            ok = r >= 4.5
            if not ok:
                failures.append((name, label, "", "white", r, 4.5, "BenchmarkDialog rating badge"))
            lines.append(f"- {label}: {r:.2f} {'PASS' if ok else '**FAIL**'}")
        lines.append("")
    lines += ["## Failures", ""]
    if not failures:
        lines.append("None: every in-use pairing meets its threshold.")
    else:
        lines += ["| Theme | Foreground | Background | Ratio | Needs | Where |", "|---|---|---|---|---|---|"]
        for name, fg, alpha, bg, r, need, where in failures:
            lines.append(f"| {name} | {fg}{alpha} | {bg} | {r:.2f} | {need} | {where} |")
    lines.append("")
    Path(docs).write_text("\n".join(lines))
    print(f"{docs}: {len(failures)} failing pair(s)")
    for f in failures:
        print(f"FAIL {f[0]}: {f[1]}{f[2]} on {f[3]} = {f[4]:.2f} (needs {f[5]}) - {f[6]}")


if __name__ == "__main__":
    main()
