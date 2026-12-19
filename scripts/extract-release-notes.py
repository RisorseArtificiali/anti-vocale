#!/usr/bin/env python3
"""Extract latest release notes per locale from pseudo-XML into Play Store files.

Parses docs/play-store/release-notes.xml, extracts the LATEST version's notes
from each locale section (<en-US>, <it-IT>, etc.), and writes whatsnew-<locale>
files suitable for the r0adkll/upload-google-play GitHub Action.

Usage:
    python3 scripts/extract-release-notes.py
    python3 scripts/extract-release-notes.py --output-dir build/whats-new
    python3 scripts/extract-release-notes.py --fallback "Bug fixes and improvements"
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

# Play's documented limit is 500, but the console form rejected a note that
# measured exactly 500 (it appears to count the trailing newline): ship with
# headroom instead of at the boundary (v1.11.0 fr-FR, 2026-08-30).
MAX_LENGTH = 490


# Play release-notes languages the XML deliberately does not ship.
PLAY_UNSUPPORTED = {"uk"}

# XML tags that must be ALIASED for the emitted whatsnew-<locale> file:
# the listing uploader does the same (ar-SA is the XML/listing form, the
# Play language code is bare ar).
PLAY_LOCALE_ALIASES = {"ar-SA": "ar"}

def parse_locale_sections(xml: str) -> dict[str, str]:
    """Extract locale tag content from pseudo-XML.

    Returns {locale: raw_content} for each <locale>...</locale> block.
    TASK-1214: bare two-letter tags (<uk> today, any future one) parse
    too; the PLAY_UNSUPPORTED skip keeps the uk exclusion intact (Play
    has no uk-UA what's-new; shipping one fails the whole publish,
    v1.11.0). fi ships as the full <fi-FI> tag (Play's Finnish code).
    """
    pattern = re.compile(r"<([a-z]{2}(?:-[A-Z]{2})?)>\n?(.*?)\n?</\1>", re.DOTALL)
    return {
        m.group(1): m.group(2).strip()
        for m in pattern.finditer(xml)
        if m.group(1) not in PLAY_UNSUPPORTED
    }



# The version-heading table, module-level so the recognition check below can
# share it with extract_latest_version. One alternative per shipped UI locale;
# a heading form the table does not know makes the locale ship as one giant
# blob (the masked-blob trap: tr-TR/hi-IN at 1.11.0, fa-IR/zh-CN at 1.14.0).
VERSION_HEADING = re.compile(
    r"^(?:What's new in|Novità della versione|Novità dalla versione|"
    r"Neuigkeiten in Version|Novedades de la versión|Nouveautés de la version|"
    r"Novidades da versão|Что нового в версии|Sürüm \S+ yenilikler|"
    r"Nowości w wersji|Новинки версії|संस्करण \S+ में नया क्या है|"
    r"چه چیز جدید‌های نسخه \S+|\S+ 版本更新|מה חדש בגרסה \S+|"
    r"Uutta versiossa|Nieuw in versie|バージョン \S+ の新機能|"
    r"ما الجديد في الإصدار)[：:]?\s",
    re.MULTILINE,
)


def check_headings_recognized(locale: str, notes: str) -> None:
    """Fail when a locale has version headings the table above cannot recognize.

    The heading heuristic is deliberately loose: a line that starts a section
    (no bullet), carries a version number, and ends like a heading. When such
    lines exist but none is recognized, the locale would ship as one giant
    blob; fail HERE with the offending line, not downstream with a confusing
    length error (or worse, silently while the blob is still short).
    """
    loose = re.compile(r"^[^\s•][^\n]*\d+\.\d+\.\d+\S*\s*[:：]\s*$", re.MULTILINE)
    suspicious = loose.findall(notes)
    if suspicious and not list(VERSION_HEADING.finditer(notes)):
        raise ValueError(
            f"locale {locale} has a version-heading line the extractor does not "
            f"recognize: {suspicious[0]!r}; add it to VERSION_HEADING in "
            "extract-release-notes.py or the locale ships as one giant blob"
        )


def extract_latest_version(notes: str) -> str:
    """Extract only the first (latest) version section from multi-version notes."""
    # NOTE: no uk-UA section on purpose: Play Console's release-notes form does
    # not support Ukrainian (rejected in the v1.11.0 edit, 2026-08-30); the app
    # itself and F-Droid/fastlane metadata remain localized in Ukrainian.
    # Headings must stay in sync with the locale blocks in release-notes.xml;
    # a heading the regex does not know is check_headings_recognized's failure
    # to raise now, not a silent blob here.
    headings = list(VERSION_HEADING.finditer(notes))
    if not headings:
        return notes
    start = headings[0].start()
    end = headings[1].start() if len(headings) > 1 else len(notes)
    return notes[start:end].strip()


def truncate(text: str, max_len: int = MAX_LENGTH) -> str:
    """Fail loudly when the latest section exceeds the Play Store 500-char limit.

    Silent truncation shipped a one-bullet "what's new" for 1.10.0 while the
    maintainer had written a six-bullet delta: the release looked like it carried
    a single change. Cutting release notes without telling anyone is never right,
    so over-length is a build error; keep the latest section per locale within
    MAX_LENGTH characters (the GitHub release body has no such limit and can
    stay long).
    """
    if len(text) <= max_len:
        return text
    raise ValueError(
        f"release notes for this locale are {len(text)} chars, over the "
        f"{max_len}-char Play Store limit; shorten the latest section in "
        "docs/play-store/release-notes.xml (the GitHub release body can stay long)"
    )


def extract_notes(
    xml_path: str,
    output_dir: str,
    fallback: str | None = None,
    xml: str | None = None,
) -> int:
    """Main extraction logic. Returns exit code.

    `xml` passes pre-read file content (main reads once for the version pin
    and reuses the text here); when omitted the file is read from xml_path.
    """
    if xml is None:
        path = Path(xml_path)
        if not path.is_file():
            print(f"Error: XML file not found: {xml_path}", file=sys.stderr)
            return 1
        xml = path.read_text(encoding="utf-8")
    sections = parse_locale_sections(xml)
    if not sections:
        print("Error: No locale sections found in XML", file=sys.stderr)
        return 1

    out = Path(output_dir)
    out.mkdir(parents=True, exist_ok=True)

    for locale, content in sorted(sections.items()):
        check_headings_recognized(locale, content)
        latest = extract_latest_version(content)
        if not latest and locale == "en-US" and fallback:
            latest = fallback
        elif not latest:
            print(f"Warning: No content for locale {locale}", file=sys.stderr)
        latest = truncate(latest)
        emit = PLAY_LOCALE_ALIASES.get(locale, locale)
        (out / f"whatsnew-{emit}").write_text(latest, encoding="utf-8")

    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Extract latest release notes per locale into Play Store files.",
    )
    parser.add_argument(
        "--xml-path",
        default="docs/play-store/release-notes.xml",
        help="Path to release-notes XML (default: docs/play-store/release-notes.xml)",
    )
    parser.add_argument(
        "--output-dir",
        default="whats-new",
        help="Output directory for whatsnew-<locale> files (default: whats-new)",
    )
    parser.add_argument(
        "--fallback",
        default=None,
        help="Fallback string for en-US when XML has no content",
    )
    parser.add_argument(
        "--expect-version",
        default=None,
        help=(
            "The version being released (defaults to versionName from "
            "app/build.gradle.kts). The heading of every locale's latest "
            "section must contain it: a heading the version-heading regex "
            "does not recognize makes the slicer silently ship the PREVIOUS "
            "version's notes for that locale (near-miss 2026-09-14, an "
            "it-IT header shortened to 'Novità della 1.12.0' fell outside "
            "the regex and the slice started at the 1.11.3 heading)"
        ),
    )
    parser.add_argument(
        "--skip-pin-if-snapshot",
        action="store_true",
        help=(
            "Skip only the version pin when the expected version ends in "
            "-SNAPSHOT (between releases the next version's notes do not "
            "exist yet). For callers that run on every push (the pre-push "
            "invariant gate): the heading-recognition and length checks "
            "still run, the pin fires exactly when a release is being "
            "prepared"
        ),
    )
    return parser


def read_version_name() -> str | None:
    gradle = Path("app/build.gradle.kts")
    if not gradle.exists():
        return None
    m = re.search(r'versionName\s*=\s*"([^"]+)"', gradle.read_text(encoding="utf-8"))
    return m.group(1) if m else None


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    expected = args.expect_version or read_version_name()
    if not expected:
        print(
            "Error: cannot determine the expected version (no --expect-version "
            "and app/build.gradle.kts unreadable); the heading pin cannot run",
            file=sys.stderr,
        )
        return 1
    try:
        xml = Path(args.xml_path).read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        print(f"Error: cannot read release-notes XML {args.xml_path}: {exc}", file=sys.stderr)
        return 1
    sections = parse_locale_sections(xml)
    skip_pin = args.skip_pin_if_snapshot and expected.endswith("-SNAPSHOT")
    for locale, content in sorted(sections.items()):
        latest = extract_latest_version(content)
        if not latest:
            print(
                f"Error: locale {locale}: no content section found in the XML "
                f"(an empty or untranslated block?); nothing to pin against "
                f"version {expected!r}",
                file=sys.stderr,
            )
            return 1
        if skip_pin:
            continue
        first_line = latest.splitlines()[0]
        if expected not in first_line:
            print(
                f"Error: locale {locale}: the latest section's heading "
                f"{first_line!r} does not contain the expected version "
                f"{expected!r}. Either the section for this version is "
                f"missing, or its heading wording does not match the "
                f"version-heading regex in extract_latest_version (a "
                f"non-matching heading silently ships the previous "
                f"version's notes).",
                file=sys.stderr,
            )
            return 1
    return extract_notes(
        args.xml_path, args.output_dir, args.fallback, xml=xml
    )


if __name__ == "__main__":
    raise SystemExit(main())
