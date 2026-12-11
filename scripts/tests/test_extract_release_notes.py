"""Unit tests for scripts/extract-release-notes.py."""

from __future__ import annotations

import importlib.util
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

_SCRIPT_PATH = str(Path(__file__).resolve().parent.parent / "extract-release-notes.py")
_spec = importlib.util.spec_from_file_location("extract_release_notes", _SCRIPT_PATH)
mod = importlib.util.module_from_spec(_spec)
sys.modules["extract_release_notes"] = mod
_spec.loader.exec_module(mod)

_SAMPLE_XML = """\
<en-US>
What's new in 1.4.0:

- Feature A
- Feature B

What's new in 1.3.1:

- Feature C
</en-US>

<it-IT>
Novità della versione 1.4.0:

- Funzionalità A
- Funzionalità B

Novità della versione 1.3.1:

- Funzionalità C
</it-IT>
"""

_XML_NO_EN_CONTENT = """\
<en-US>
</en-US>

<it-IT>
Novità della versione 1.4.0:

- Funzionalità A
</it-IT>
"""


def _write_xml(tmpdir: str, content: str = _SAMPLE_XML) -> str:
    """Write XML content to a temp file and return its path."""
    path = os.path.join(tmpdir, "release-notes.xml")
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    return path


class TestParseLocaleSections(unittest.TestCase):
    """Tests for parse_locale_sections."""

    def test_extracts_both_locales(self):
        result = mod.parse_locale_sections(_SAMPLE_XML)
        self.assertIn("en-US", result)
        self.assertIn("it-IT", result)

    def test_excludes_tags_from_content(self):
        result = mod.parse_locale_sections(_SAMPLE_XML)
        self.assertFalse(result["en-US"].startswith("<en-US>"))
        self.assertFalse(result["en-US"].endswith("</en-US>"))


class TestExtractLatestVersion(unittest.TestCase):
    """Tests for extract_latest_version."""

    def test_extracts_first_version_only(self):
        notes = (
            "What's new in 1.4.0:\n\n- Feature A\n\n"
            "What's new in 1.3.1:\n\n- Feature B"
        )
        result = mod.extract_latest_version(notes)
        self.assertIn("1.4.0", result)
        self.assertNotIn("1.3.1", result)
        self.assertNotIn("Feature B", result)

    def test_returns_all_if_single_version(self):
        notes = "What's new in 1.4.0:\n\n- Feature A"
        result = mod.extract_latest_version(notes)
        self.assertEqual(result, notes)

    def test_italian_heading_recognized(self):
        notes = (
            "Novità della versione 1.4.0:\n\n- A\n\n"
            "Novità della versione 1.3.1:\n\n- B"
        )
        result = mod.extract_latest_version(notes)
        self.assertIn("1.4.0", result)
        self.assertNotIn("1.3.1", result)

    def test_turkish_full_sentence_heading_recognized(self):
        # tr-TR ends the heading sentence with a colon ("... yenilikler:");
        # the shared tail must tolerate it or the locale's whole history ships
        # as one blob (masked through 1.11.0 by single-section locales).
        notes = (
            "Sürüm 1.4.0'deki yenilikler:\n\n- A\n\n"
            "Sürüm 1.3.1'daki yenilikler:\n\n- B"
        )
        result = mod.extract_latest_version(notes)
        self.assertIn("1.4.0", result)
        self.assertNotIn("1.3.1", result)
        self.assertNotIn("- B", result)

    def test_hindi_heading_with_mem_token_recognized(self):
        # hi-IN carries a "में" between the version and the rest of the phrase;
        # the pattern must include it (missing through 1.11.0).
        notes = (
            "संस्करण 1.4.0 में नया क्या है:\n\n- A\n\n"
            "संस्करण 1.3.1 में नया क्या है:\n\n- B"
        )
        result = mod.extract_latest_version(notes)
        self.assertIn("1.4.0", result)
        self.assertNotIn("1.3.1", result)
        self.assertNotIn("- B", result)

    def test_returns_input_if_no_heading(self):
        notes = "- Just some notes"
        result = mod.extract_latest_version(notes)
        self.assertEqual(result, notes)

    def test_strips_trailing_whitespace(self):
        notes = "What's new in 1.4.0:\n\n- Feature A\n\n"
        result = mod.extract_latest_version(notes)
        self.assertFalse(result.endswith("\n"))


class TestTruncate(unittest.TestCase):
    """Tests for truncate."""

    def test_short_text_unchanged(self):
        text = "Short text"
        self.assertEqual(mod.truncate(text), text)

    def test_long_text_raises_instead_of_silent_truncation(self):
        # Silent truncation shipped a one-bullet "what's new" for 1.10.0; over-length
        # must be a build error, not a quiet cut (see truncate docstring).
        text = "x" * 600
        with self.assertRaises(ValueError) as ctx:
            mod.truncate(text)
        self.assertIn("490", str(ctx.exception))

    def test_exact_limit_unchanged(self):
        # The cap carries headroom below Play's 500 (the console form rejected a
        # note that measured exactly 500; v1.11.0 fr-FR, 2026-08-30).
        text = "x" * mod.MAX_LENGTH
        result = mod.truncate(text)
        self.assertEqual(len(result), mod.MAX_LENGTH)
        self.assertEqual(mod.MAX_LENGTH, 490)


class TestExtractNotes(unittest.TestCase):
    """Integration tests for extract_notes."""

    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.tmpdir)

    def _output_dir(self) -> str:
        return os.path.join(self.tmpdir, "output")

    def test_successful_extraction(self):
        xml_path = _write_xml(self.tmpdir)
        out = self._output_dir()
        exit_code = mod.extract_notes(xml_path, out)

        self.assertEqual(exit_code, 0)
        self.assertTrue(Path(out, "whatsnew-en-US").exists())
        self.assertTrue(Path(out, "whatsnew-it-IT").exists())

    def test_latest_version_only_in_output(self):
        xml_path = _write_xml(self.tmpdir)
        out = self._output_dir()
        mod.extract_notes(xml_path, out)

        en = Path(out, "whatsnew-en-US").read_text()
        self.assertIn("1.4.0", en)
        self.assertNotIn("1.3.1", en)
        self.assertNotIn("Feature C", en)

        it = Path(out, "whatsnew-it-IT").read_text()
        self.assertIn("1.4.0", it)
        self.assertNotIn("1.3.1", it)

    def test_truncation(self):
        long_notes = "What's new in 2.0.0:\n\n" + "- " + "x" * 100 + "\n"
        xml = f"<en-US>\n{long_notes}\n</en-US>\n<it-IT>\n{long_notes}\n</it-IT>\n"
        xml_path = _write_xml(self.tmpdir, xml)
        out = self._output_dir()
        mod.extract_notes(xml_path, out)

        en = Path(out, "whatsnew-en-US").read_text()
        self.assertLessEqual(len(en), 500)

    def test_fallback_for_en(self):
        xml_path = _write_xml(self.tmpdir, _XML_NO_EN_CONTENT)
        out = self._output_dir()
        mod.extract_notes(xml_path, out, fallback="Bug fixes and improvements")

        en = Path(out, "whatsnew-en-US").read_text()
        self.assertEqual(en, "Bug fixes and improvements")

    def test_fallback_not_used_when_en_has_content(self):
        xml_path = _write_xml(self.tmpdir)
        out = self._output_dir()
        mod.extract_notes(xml_path, out, fallback="Should not appear")

        en = Path(out, "whatsnew-en-US").read_text()
        self.assertNotIn("Should not appear", en)

    def test_fallback_only_applies_to_en(self):
        xml = "<en-US>\n</en-US>\n<it-IT>\n</it-IT>\n"
        xml_path = _write_xml(self.tmpdir, xml)
        out = self._output_dir()
        mod.extract_notes(xml_path, out, fallback="Fallback text")

        it = Path(out, "whatsnew-it-IT").read_text()
        self.assertEqual(it, "")

    def test_missing_xml_file(self):
        exit_code = mod.extract_notes("/nonexistent/path.xml", self._output_dir())
        self.assertEqual(exit_code, 1)

    def test_empty_locale_section_writes_empty_file(self):
        xml = "<en-US>\n</en-US>\n<it-IT>\n</it-IT>\n"
        xml_path = _write_xml(self.tmpdir, xml)
        out = self._output_dir()
        mod.extract_notes(xml_path, out)

        en = Path(out, "whatsnew-en-US").read_text()
        self.assertEqual(en, "")

    def test_custom_output_dir(self):
        xml_path = _write_xml(self.tmpdir)
        custom = os.path.join(self.tmpdir, "custom", "nested", "dir")
        exit_code = mod.extract_notes(xml_path, custom)

        self.assertEqual(exit_code, 0)
        self.assertTrue(Path(custom, "whatsnew-en-US").exists())
        self.assertTrue(Path(custom, "whatsnew-it-IT").exists())

    def test_no_locale_sections_returns_1(self):
        xml = "just some text without locale tags"
        xml_path = _write_xml(self.tmpdir, xml)
        exit_code = mod.extract_notes(xml_path, self._output_dir())
        self.assertEqual(exit_code, 1)


class TestMainCLI(unittest.TestCase):
    """Tests for the CLI entry point."""

    def setUp(self):
        self.tmpdir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.tmpdir)

    def test_main_with_explicit_version(self):
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        exit_code = mod.main([
            "--xml-path", xml_path, "--output-dir", out,
            "--expect-version", "1.4.0",
        ])
        self.assertEqual(exit_code, 0)

    def test_main_default_version_resolution(self):
        """The production path (no --expect-version) reads the version from
        app/build.gradle.kts; hermetic via a patched read_version_name."""
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        with patch.object(mod, "read_version_name", return_value="1.4.0"):
            exit_code = mod.main(["--xml-path", xml_path, "--output-dir", out])
        self.assertEqual(exit_code, 0)

    def test_main_default_version_unresolvable_returns_1(self):
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        with patch.object(mod, "read_version_name", return_value=None):
            exit_code = mod.main(["--xml-path", xml_path, "--output-dir", out])
        self.assertEqual(exit_code, 1)

    def test_read_version_name_parses_gradle(self):
        """Direct coverage of the production version source (cwd-relative)."""
        cwd = os.getcwd()
        try:
            os.chdir(self.tmpdir)
            self.assertIsNone(mod.read_version_name())  # no gradle file
            os.makedirs(os.path.join(self.tmpdir, "app"), exist_ok=True)
            with open(
                os.path.join(self.tmpdir, "app", "build.gradle.kts"),
                "w", encoding="utf-8",
            ) as fh:
                fh.write('versionName = "1.16.0-SNAPSHOT"\n')
            self.assertEqual(mod.read_version_name(), "1.16.0-SNAPSHOT")
        finally:
            os.chdir(cwd)

    def test_main_empty_locale_block_returns_1(self):
        """An empty <it-IT> block fails with the empty-block message, not the
        heading-wording one."""
        xml_path = _write_xml(self.tmpdir)
        with open(xml_path, "r", encoding="utf-8") as fh:
            xml = fh.read()
        xml = xml.replace("<it-IT>", "<it-IT>   ").replace(
            "Novità della versione 1.4.0:", "", 1
        )
        with open(xml_path, "w", encoding="utf-8") as fh:
            fh.write(xml)
        out = os.path.join(self.tmpdir, "out")
        with patch.object(mod, "read_version_name", return_value="1.4.0"):
            exit_code = mod.main(["--xml-path", xml_path, "--output-dir", out])
        self.assertEqual(exit_code, 1)

    def test_main_missing_xml_returns_1(self):
        exit_code = mod.main([
            "--xml-path", "/nonexistent.xml", "--output-dir", self.tmpdir,
            "--expect-version", "1.4.0",
        ])
        self.assertEqual(exit_code, 1)

    def test_main_snapshot_flag_skips_pin(self):
        """--skip-pin-if-snapshot passes on a -SNAPSHOT versionName whose
        notes do not exist yet (the pre-push gate runs on every push; the
        heading-recognition and length checks still apply)."""
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        exit_code = mod.main([
            "--xml-path", xml_path, "--output-dir", out,
            "--skip-pin-if-snapshot",
            "--expect-version", "1.5.0-SNAPSHOT",
        ])
        self.assertEqual(exit_code, 0)

    def test_main_snapshot_without_flag_still_pins(self):
        """Without the flag the default stays frozen: a -SNAPSHOT expected
        version no locale carries is a pin failure (CI and the runbook rely
        on this loud behavior at release time)."""
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        exit_code = mod.main([
            "--xml-path", xml_path, "--output-dir", out,
            "--expect-version", "1.5.0-SNAPSHOT",
        ])
        self.assertEqual(exit_code, 1)

    def test_main_snapshot_flag_does_not_skip_real_versions(self):
        """The flag skips ONLY snapshots: a missing release-version section
        must still fail with it passed (the v1.18.2 re-tag class)."""
        xml_path = _write_xml(self.tmpdir)
        out = os.path.join(self.tmpdir, "out")
        exit_code = mod.main([
            "--xml-path", xml_path, "--output-dir", out,
            "--skip-pin-if-snapshot",
            "--expect-version", "1.5.0",
        ])
        self.assertEqual(exit_code, 1)


if __name__ == "__main__":
    unittest.main()
