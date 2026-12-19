"""Parity pins for the release-notes dual homes (TASK-1214 review).

Two surfaces must stay in agreement and nothing enforced it:
1. The Play-locale alias map {ar-SA: ar} lives in BOTH
   extract-release-notes.py (whatsnew filenames) and
   upload-store-listing.py (listing keys). A quirk fixed in one and not
   the other ships wrong on the second surface. This test fails on
   drift; a shared module remains the deeper fix if a third home appears.
2. Every fastlane changelog for the shipping version must equal its
   release-notes.xml section minus the heading line (the CLAUDE.md
   hand-merge rule; the 1.17.0 fastlane-only-locale miss is the incident
   class). The XML section for the SAME versionCode is the source.
"""
import importlib.util
import re
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent.parent


def _load(name: str, filename: str):
    """Both scripts are hyphenated filenames: spec-load, not import."""
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


extractor = _load("extract_release_notes", "extract-release-notes.py")
uploader = _load("upload_store_listing", "upload-store-listing.py")

REPO = SCRIPTS.parent


def test_play_locale_alias_maps_agree():
    assert extractor.PLAY_LOCALE_ALIASES == uploader.LISTING_LOCALE_ALIASES


def _version_code() -> int:
    gradle = (REPO / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    m = re.search(r"versionCode\s*=\s*(\d+)", gradle)
    assert m, "versionCode not found in build.gradle.kts"
    return int(m.group(1))


def test_fastlane_changelogs_match_their_xml_sections():
    code = _version_code()
    xml = (REPO / "docs" / "play-store" / "release-notes.xml").read_text(
        encoding="utf-8")
    sections = extractor.parse_locale_sections(xml)
    checked = 0
    # The fastlane dir uses the bare form where one exists. This is the
    # XML-to-DIR mapping, NOT the Play whatsnew alias map (which only
    # covers ar-SA: ar; reusing it silently skipped fi entirely - the
    # 1.17.0 hand-merge incident this test exists to catch, reborn).
    DIR_MAP = {"ar-SA": "ar", "fi-FI": "fi"}
    for locale, content in sections.items():
        dlocale = DIR_MAP.get(locale, locale)
        changelog = (
            REPO / "fastlane" / "metadata" / "android" / dlocale
            / "changelogs" / f"{code}.txt")
        if not changelog.is_file():
            continue
        # The changelog = the LATEST section's bullet lines, heading
        # removed; never the whole block's history (the review round
        # caught a whole-history dump failing the 500-char preflight).
        latest = extractor.extract_latest_version(content)
        assert latest, f"{locale}: no section found for the pin"
        bullets = [l for l in latest.splitlines() if l.startswith("• ")]
        expected = "\n".join(bullets) + "\n"
        actual = changelog.read_text(encoding="utf-8")
        assert actual == expected, (
            f"{locale}: fastlane changelog {code}.txt drifted from its "
            f"release-notes.xml section (hand-merge rule)")
        assert len(actual) <= 500, (
            f"{locale}: changelog {code}.txt is {len(actual)} chars, over "
            f"the F-Droid 500 cap")
        checked += 1
    assert checked >= 17, f"only {checked} changelogs compared; parser regression?"
    # uk is invisible to parse_locale_sections (PLAY_UNSUPPORTED skips
    # it at parse), so the loop above never compares its changelog; the
    # fastlane dir exists and the hand-merge rule applies all the same.
    # The 2026-12-19 review round caught exactly this blind spot: uk's
    # changelog carried the whole version history (4133 chars).
    uk_block = re.search(
        r"<uk>\n(.*?)\n?</uk>", xml, re.DOTALL)
    uk_changelog = (
        REPO / "fastlane" / "metadata" / "android" / "uk"
        / "changelogs" / f"{code}.txt")
    if uk_block and uk_changelog.is_file():
        lines = uk_block.group(1).splitlines()
        start = next(
            (i for i, l in enumerate(lines)
             if re.search(r"\d+\.\d+\.\d+", l) and l.rstrip().endswith(":")),
            None)
        assert start is not None, "uk block has no version heading"
        end = next(
            (i for i in range(start + 1, len(lines))
             if not lines[i].startswith("• ")
             and lines[i].rstrip().endswith(":")),
            len(lines))
        bullets = [l for l in lines[start:end] if l.startswith("• ")]
        expected = "\n".join(bullets) + "\n"
        actual = uk_changelog.read_text(encoding="utf-8")
        assert actual == expected, (
            "uk: fastlane changelog drifted from its release-notes.xml "
            "section (hand-merge rule; invisible to the parse loop)")
        assert len(actual) <= 500, "uk changelog over the F-Droid 500 cap"
