"""Unit tests for scripts/verify-play-api.py."""

from __future__ import annotations

import importlib.util
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from googleapiclient.errors import HttpError

# Load the hyphenated script as module "verify_play_api" so @patch targets resolve.
_SCRIPT_PATH = str(Path(__file__).resolve().parent.parent / "verify-play-api.py")
_spec = importlib.util.spec_from_file_location("verify_play_api", _SCRIPT_PATH)
mod = importlib.util.module_from_spec(_spec)
sys.modules["verify_play_api"] = mod
_spec.loader.exec_module(mod)


_SAMPLE_TRACKS = [
    {
        "track": "production",
        "releases": [
            {"status": "completed", "versionCodes": [15]},
        ],
    },
    {
        "track": "beta",
        "releases": [
            {"status": "inProgress", "versionCodes": [16], "userFraction": 0.1},
        ],
    },
    {
        "track": "internal",
        "releases": [],
    },
]


def _mock_creds() -> MagicMock:
    """Return a mock credentials object."""
    return MagicMock()


def _mock_service(tracks: list[dict] | None = None) -> MagicMock:
    """Build a mock googleapiclient service with edit operations."""
    service = MagicMock()
    edits = service.edits.return_value
    edits.insert.return_value.execute.return_value = {"id": "edit-123"}
    tracks_resp = {"tracks": tracks if tracks is not None else _SAMPLE_TRACKS}
    edits.tracks.return_value.list.return_value.execute.return_value = tracks_resp
    edits.delete.return_value.execute.return_value = None
    return service


def _mock_language_service() -> MagicMock:
    """Service mock for --language-state: details + listings + tracks."""
    service = _mock_service()
    edits = service.edits.return_value
    edits.details.return_value.get.return_value.execute.return_value = {
        "defaultLanguage": "en-US"
    }
    edits.listings.return_value.list.return_value.execute.return_value = {
        "listings": [{"language": "en-US"}, {"language": "it-IT"}]
    }
    edits.tracks.return_value.list.return_value.execute.return_value = {
        "tracks": [
            {
                "track": "internal",
                "releases": [
                    {
                        "name": "54",
                        "versionCodes": ["54"],
                        "status": "completed",
                        "releaseNotes": [{"language": "bn"}],
                    }
                ],
            }
        ]
    }
    return service


def _write_aab(tmpdir: Path) -> str:
    """Drop a fake AAB on disk for the probe modes."""
    aab = tmpdir / "app.aab"
    aab.write_bytes(b"fake bundle")
    return str(aab)


def _patch_file_creds():
    """Decorator: mock file-based credential loading so no real file is needed."""
    return patch(
        "verify_play_api.service_account.Credentials.from_service_account_file",
        return_value=_mock_creds(),
    )


class TestVerifyPlayAPI(unittest.TestCase):
    """Tests for verify_play_api module."""

    # ------------------------------------------------------------------
    # Track listing
    # ------------------------------------------------------------------

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_successful_track_listing(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()
        exit_code = mod.main(["fake-key.json"])
        self.assertEqual(exit_code, 0)
        mock_creds.assert_called_once()
        mock_build.assert_called_once()

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_tracks_printed_human_readable(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        with patch("builtins.print") as mock_print:
            mod.main(["fake-key.json"])

        output = " ".join(call.args[0] for call in mock_print.call_args_list)
        self.assertIn("production", output)
        self.assertIn("beta", output)
        self.assertIn("internal", output)

    # ------------------------------------------------------------------
    # Auth failure
    # ------------------------------------------------------------------

    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_auth_failure_returns_1(self, mock_is_file, mock_creds):
        mock_creds.side_effect = Exception("Invalid key file")
        exit_code = mod.main(["bad-key.json"])
        self.assertEqual(exit_code, 1)

    # ------------------------------------------------------------------
    # Missing credentials
    # ------------------------------------------------------------------

    def test_missing_credentials_no_file_no_env(self):
        env = {"PLAY_SERVICE_ACCOUNT_JSON": ""}
        with patch.dict(os.environ, env, clear=True):
            exit_code = mod.main([])
        self.assertEqual(exit_code, 1)

    # ------------------------------------------------------------------
    # API error
    # ------------------------------------------------------------------

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_api_error_handled(self, mock_is_file, mock_creds, mock_build):
        from googleapiclient.errors import HttpError

        mock_creds.return_value = _mock_creds()
        service = MagicMock()
        service.edits.return_value.insert.return_value.execute.side_effect = HttpError(
            resp=MagicMock(status=403), content=b'{"error": "forbidden"}'
        )
        mock_build.return_value = service

        exit_code = mod.main(["key.json"])
        self.assertEqual(exit_code, 1)

    # ------------------------------------------------------------------
    # JSON output mode
    # ------------------------------------------------------------------

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_json_output_mode(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        with patch("builtins.print") as mock_print:
            mod.main(["--json", "key.json"])

        printed = mock_print.call_args_list[0].args[0]
        parsed = json.loads(printed)
        self.assertIn("tracks", parsed)
        self.assertEqual(parsed["package_name"], "com.antivocale.app")
        self.assertEqual(len(parsed["tracks"]), 3)
        self.assertEqual(parsed["tracks"][0]["track"], "production")

    # ------------------------------------------------------------------
    # Custom package name
    # ------------------------------------------------------------------

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_custom_package_name(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        with patch("builtins.print") as mock_print:
            mod.main(["--package-name", "com.example.app", "--json", "key.json"])

        printed = mock_print.call_args_list[0].args[0]
        parsed = json.loads(printed)
        self.assertEqual(parsed["package_name"], "com.example.app")
        insert_call = mock_build.return_value.edits.return_value.insert.return_value
        insert_call.execute.assert_called_once()

    # ------------------------------------------------------------------
    # Env var JSON credentials
    # ------------------------------------------------------------------

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_info")
    def test_env_var_json_credentials(self, mock_creds_info, mock_build):
        mock_creds_info.return_value = _mock_creds()

        env = {"PLAY_SERVICE_ACCOUNT_JSON": '{"type": "service_account"}'}
        with patch.dict(os.environ, env, clear=True):
            exit_code = mod.main([])

        self.assertEqual(exit_code, 0)
        mock_creds_info.assert_called_once()

    # ------------------------------------------------------------------
    # Empty tracks
    # ------------------------------------------------------------------

    @patch("verify_play_api.build", return_value=_mock_service(tracks=[]))
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_empty_tracks_human_output(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        with patch("builtins.print") as mock_print:
            mod.main(["key.json"])

        output = " ".join(call.args[0] for call in mock_print.call_args_list)
        self.assertIn("No tracks found", output)

    # ------------------------------------------------------------------
    # Format helpers (pure functions, no mocking needed)
    # ------------------------------------------------------------------

    def test_format_tracks_human_with_user_fraction(self):
        output = mod.format_tracks_human(_SAMPLE_TRACKS)
        self.assertIn("userFraction=0.1", output)

    def test_format_tracks_json_roundtrip(self):
        raw = mod.format_tracks_json(_SAMPLE_TRACKS, "com.test.app")
        parsed = json.loads(raw)
        self.assertEqual(parsed["tracks"][1]["releases"][0]["userFraction"], 0.1)

    # ------------------------------------------------------------------
    # Network error
    # ------------------------------------------------------------------

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_network_error_returns_1(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()
        mock_build.side_effect = OSError("Connection refused")

        exit_code = mod.main(["key.json"])
        self.assertEqual(exit_code, 1)


class TestLanguageStateMode(unittest.TestCase):
    """Tests for --language-state."""

    @patch("verify_play_api.build", return_value=_mock_language_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_dumps_all_language_fields(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--language-state", "key.json"])

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("DEFAULT LANGUAGE: en-US", output)
        self.assertIn("LISTING LANGUAGES (2): ['en-US', 'it-IT']", output)
        self.assertIn("TRACK internal: 54", output)
        self.assertIn("noteLangs=['bn']", output)

    @patch("verify_play_api.build", return_value=_mock_language_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_edit_always_aborted(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()

        mod.main(["--language-state", "key.json"])

        edits = mock_build.return_value.edits.return_value
        edits.delete.return_value.execute.assert_called_once()


class TestProbeModes(unittest.TestCase):
    """Tests for --probe-bundle and --probe-internal-sharing."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.aab = _write_aab(Path(self._tmp.name))

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_probe_bundle_success_prints_ok(
        self, mock_is_file, mock_creds, mock_build
    ):
        mock_creds.return_value = _mock_creds()
        service = mock_build.return_value
        service.edits.return_value.bundles.return_value.upload.return_value.execute \
            .return_value = {"versionCode": 54}

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--probe-bundle", self.aab, "key.json"])

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("PROBE bundle-upload: OK versionCode=54", output)
        # The edit is aborted even after a successful upload.
        service.edits.return_value.delete.return_value.execute \
            .assert_called_once()

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_probe_bundle_failure_still_aborts_and_exits_0(
        self, mock_is_file, mock_creds, mock_build
    ):
        mock_creds.return_value = _mock_creds()
        service = mock_build.return_value
        service.edits.return_value.bundles.return_value.upload.return_value.execute \
            .side_effect = HttpError(
                resp=MagicMock(status=400), content=b"language not supported"
            )

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--probe-bundle", self.aab, "key.json"])

        # The verdict travels in the printed line, not the exit code.
        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("PROBE bundle-upload: FAILED", output)
        service.edits.return_value.delete.return_value.execute \
            .assert_called_once()

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_probe_internal_sharing_success(
        self, mock_is_file, mock_creds, mock_build
    ):
        mock_creds.return_value = _mock_creds()
        service = mock_build.return_value
        service.internalappsharingartifacts.return_value.uploadbundle \
            .return_value.execute.return_value = {"versionCode": 54}

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--probe-internal-sharing", self.aab, "key.json"])

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("PROBE internal-sharing: OK versionCode=54", output)

    @patch("verify_play_api.build", return_value=_mock_service())
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_probe_internal_sharing_failure_prints_and_exits_0(
        self, mock_is_file, mock_creds, mock_build
    ):
        mock_creds.return_value = _mock_creds()
        service = mock_build.return_value
        service.internalappsharingartifacts.return_value.uploadbundle \
            .return_value.execute.side_effect = HttpError(
                resp=MagicMock(status=400), content=b"language not supported"
            )

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--probe-internal-sharing", self.aab, "key.json"])

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("PROBE internal-sharing: FAILED", output)

    def test_probe_missing_file_returns_1(self):
        # Env-JSON credentials bypass Path.is_file entirely, so the probe's
        # own file check runs against the real (missing) path.
        env = {"PLAY_SERVICE_ACCOUNT_JSON": '{"type": "service_account"}'}
        with patch.dict(os.environ, env, clear=True), patch(
            "verify_play_api.service_account.Credentials.from_service_account_info",
            return_value=_mock_creds(),
        ), patch("sys.stderr") as mock_stderr:
            exit_code = mod.main(["--probe-bundle", "/nonexistent.aab"])

        self.assertEqual(exit_code, 1)
        err = "\n".join(str(c.args[0]) for c in mock_stderr.write.call_args_list)
        self.assertIn("Probe file not found", err)


class TestDeleteListingMode(unittest.TestCase):
    """Tests for --delete-listing (dry-run default, committed with --write)."""

    def _service_with_listing(self, languages: list[str]) -> MagicMock:
        service = _mock_language_service()
        edits = service.edits.return_value
        edits.listings.return_value.list.return_value.execute.return_value = {
            "listings": [{"language": lang} for lang in languages]
        }
        return service

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_dry_run_deletes_nothing(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_listing(["bn-BD"])

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(["--delete-listing", "bn-BD", "key.json"])

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("would delete", output)
        edits = mock_build.return_value.edits.return_value
        edits.listings.return_value.delete.return_value.execute \
            .assert_not_called()
        edits.commit.return_value.execute.assert_not_called()

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_write_deletes_and_commits(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_listing(["bn-BD"])

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(
                ["--delete-listing", "bn-BD", "--write", "key.json"]
            )

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("DELETED and committed", output)
        edits = mock_build.return_value.edits.return_value
        edits.listings.return_value.delete.return_value.execute \
            .assert_called_once()
        edits.commit.return_value.execute.assert_called_once()

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_absent_language_is_a_no_op(self, mock_is_file, mock_creds, mock_build):
        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_listing(["en-US"])

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(
                ["--delete-listing", "bn-BD", "--write", "key.json"]
            )

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("already absent", output)
        edits = mock_build.return_value.edits.return_value
        edits.listings.return_value.delete.return_value.execute \
            .assert_not_called()

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_api_failure_aborts_edit_and_returns_1(
        self, mock_is_file, mock_creds, mock_build
    ):
        from googleapiclient.errors import HttpError

        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_listing(["bn-BD"])
        edits = mock_build.return_value.edits.return_value
        edits.listings.return_value.delete.return_value.execute.side_effect = (
            HttpError(resp=MagicMock(status=400), content=b"nope")
        )

        with patch("builtins.print") as mock_print:
            exit_code = mod.main(
                ["--delete-listing", "bn-BD", "--write", "key.json"]
            )

        self.assertEqual(exit_code, 1)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("delete FAILED", output)
        edits.commit.return_value.execute.assert_not_called()
        edits.delete.return_value.execute.assert_called_once()


class TestUploadWhatsnewMode(unittest.TestCase):
    """Tests for --upload-whatsnew (dry-run default, committed with --write)."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        for lang, text in [("en-US", "merged notes"), ("it-IT", "note unite")]:
            Path(self._tmp.name, f"whatsnew-{lang}").write_text(text, encoding="utf-8")
        self.dir = self._tmp.name

    def _service_with_track(self):
        service = MagicMock()
        edits = service.edits.return_value
        edits.insert.return_value.execute.return_value = {"id": "e1"}
        edits.tracks.return_value.get.return_value.execute.return_value = {
            "track": "internal",
            "releases": [
                {
                    "name": "55",
                    "versionCodes": ["55"],
                    "status": "completed",
                    "releaseNotes": [{"language": "en-US", "text": "old"}],
                },
                {
                    "name": "54",
                    "versionCodes": ["54"],
                    "status": "completed",
                    "releaseNotes": [],
                },
            ],
        }
        edits.tracks.return_value.update.return_value.execute.return_value = {}
        edits.commit.return_value.execute.return_value = {"id": "e1"}
        edits.delete.return_value.execute.return_value = None
        return service

    def _run(self, *extra):
        service = self._service_with_track()
        with patch.object(mod, "build", return_value=service), patch(
            "verify_play_api.service_account.Credentials.from_service_account_file",
            return_value=_mock_creds(),
        ), patch("verify_play_api.Path.is_file", return_value=True):
            exit_code = mod.main(
                ["--upload-whatsnew", "internal", self.dir, *extra, "key.json"]
            )
        return exit_code, service.edits.return_value

    def test_dry_run_touches_nothing(self):
        with patch("builtins.print") as mock_print:
            exit_code, edits = self._run()

        self.assertEqual(exit_code, 0)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("dry run", output)
        self.assertIn("['en-US'] -> ['en-US', 'it-IT']", output)
        self.assertIn("release=55", output)
        edits.tracks.return_value.update.return_value.execute.assert_not_called()
        edits.commit.return_value.execute.assert_not_called()

    def test_write_updates_newest_release_notes_and_commits(self):
        with patch("builtins.print"):
            exit_code, edits = self._run("--write")

        self.assertEqual(exit_code, 0)
        update_call = edits.tracks.return_value.update.call_args
        # Pin the exact kwargs: the real API rejects requestBody (the
        # 2026-12-08 dispatch lesson; MagicMock would accept anything).
        self.assertEqual(
            update_call.kwargs.get("packageName"), "com.antivocale.app"
        )
        self.assertEqual(update_call.kwargs.get("track"), "internal")
        body = update_call.kwargs.get("body")
        release = body["releases"][0]
        self.assertEqual(release["versionCodes"], ["55"])
        self.assertEqual(release["status"], "completed")
        self.assertEqual(
            sorted(n["language"] for n in release["releaseNotes"]),
            ["en-US", "it-IT"],
        )
        edits.commit.return_value.execute.assert_called_once()
        edits.delete.return_value.execute.assert_not_called()

    def test_empty_dir_returns_1(self):
        empty = tempfile.TemporaryDirectory()
        self.addCleanup(empty.cleanup)
        service = self._service_with_track()
        with patch.object(mod, "build", return_value=service), patch(
            "verify_play_api.service_account.Credentials.from_service_account_file",
            return_value=_mock_creds(),
        ), patch("verify_play_api.Path.is_file", return_value=True), patch(
            "builtins.print"
        ):
            exit_code = mod.main(
                ["--upload-whatsnew", "internal", empty.name, "key.json"]
            )
        self.assertEqual(exit_code, 1)

    def test_write_preserves_sibling_releases(self):
        service = self._service_with_track()
        # A halted rollout sibling must survive the committed write.
        halted = {
            "name": "54",
            "versionCodes": ["54"],
            "status": "halted",
            "releaseNotes": [],
        }
        service.edits.return_value.tracks.return_value.get.return_value.execute \
            .return_value["releases"].append(halted)
        with patch.object(mod, "build", return_value=service), patch(
            "verify_play_api.service_account.Credentials.from_service_account_file",
            return_value=_mock_creds(),
        ), patch("verify_play_api.Path.is_file", return_value=True), patch(
            "builtins.print"
        ):
            exit_code = mod.main(
                ["--upload-whatsnew", "internal", self.dir, "--write", "key.json"]
            )
        self.assertEqual(exit_code, 0)
        update_call = service.edits.return_value.tracks.return_value.update.call_args
        body = update_call.kwargs.get("body")
        # Two originals plus the appended halted sibling: none dropped.
        self.assertEqual(len(body["releases"]), 3)
        self.assertIn(halted, body["releases"])

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_update_failure_prints_aborts_and_returns_1(
        self, mock_is_file, mock_creds, mock_build
    ):
        from googleapiclient.errors import HttpError

        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_track()
        edits = mock_build.return_value.edits.return_value
        edits.tracks.return_value.update.return_value.execute.side_effect = (
            HttpError(resp=MagicMock(status=400), content=b"nope")
        )
        with patch("builtins.print") as mock_print:
            exit_code = mod.main(
                ["--upload-whatsnew", "internal", self.dir, "--write", "key.json"]
            )
        self.assertEqual(exit_code, 1)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("WHATSNEW: FAILED", output)
        edits.commit.return_value.execute.assert_not_called()
        edits.delete.return_value.execute.assert_called_once()

    @patch("verify_play_api.build")
    @patch("verify_play_api.service_account.Credentials.from_service_account_file")
    @patch("verify_play_api.Path.is_file", return_value=True)
    def test_empty_track_returns_1_without_writing(
        self, mock_is_file, mock_creds, mock_build
    ):
        mock_creds.return_value = _mock_creds()
        mock_build.return_value = self._service_with_track()
        edits = mock_build.return_value.edits.return_value
        edits.tracks.return_value.get.return_value.execute.return_value = {
            "track": "internal",
            "releases": [],
        }
        with patch("builtins.print") as mock_print:
            exit_code = mod.main(
                ["--upload-whatsnew", "internal", self.dir, "key.json"]
            )
        self.assertEqual(exit_code, 1)
        output = "\n".join(str(c.args[0]) for c in mock_print.call_args_list)
        self.assertIn("no releases", output)
        edits.tracks.return_value.update.return_value.execute.assert_not_called()
        edits.delete.return_value.execute.assert_called_once()


if __name__ == "__main__":
    unittest.main()
