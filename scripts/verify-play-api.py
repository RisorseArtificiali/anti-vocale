#!/usr/bin/env python3
"""Verify Google Play Developer API v3 access for an Android app.

Creates a temporary edit, lists all tracks with their releases, then
deletes the edit. Exits 0 on success, 1 on any failure.

The probe modes (--probe-bundle, --probe-internal-sharing) exit 0 whenever
the probe COMPLETED, whether or not the upload succeeded: the verdict
travels in the printed "PROBE ..." line, so one run can carry a reproduced
failure and the follow-up probe together.

Usage:
    python3 scripts/verify-play-api.py /path/to/service-account.json
    PLAY_SERVICE_ACCOUNT_JSON='<json>' python3 scripts/verify-play-api.py
    python3 scripts/verify-play-api.py --json --package-name com.example.app key.json
    python3 scripts/verify-play-api.py --language-state
    python3 scripts/verify-play-api.py --probe-bundle app-release.aab
    python3 scripts/verify-play-api.py --probe-internal-sharing app-release.aab
"""

from __future__ import annotations

import argparse
import json
import os
import socket
import sys
from pathlib import Path

from google.oauth2 import service_account
from googleapiclient.discovery import build
from googleapiclient.errors import HttpError
from googleapiclient.http import MediaFileUpload

SCOPES = ["https://www.googleapis.com/auth/androidpublisher"]
DEFAULT_PACKAGE = "com.antivocale.app"
API_NAME = "androidpublisher"
API_VERSION = "v3"

# googleapiclient pins httplib2 to a 60s timeout (DEFAULT_HTTP_TIMEOUT_SEC in
# its own http.py); a ~220MB bundle upload's server-side processing exceeds
# it on GitHub runners (measured four times on 2026-12-08, all four probes
# read-timed-out while the fast internal-sharing endpoint answered in ~22s).
# The library's documented override is the process socket default, set
# BEFORE build().
UPLOAD_TIMEOUT_SEC = 300


def _build_service(creds: service_account.Credentials):
    socket.setdefaulttimeout(UPLOAD_TIMEOUT_SEC)
    return build(API_NAME, API_VERSION, credentials=creds)


def load_credentials(key_source: str, *, is_json_string: bool = False) -> service_account.Credentials:
    """Load service-account credentials from a file path or raw JSON string."""
    if is_json_string:
        info = json.loads(key_source)
        return service_account.Credentials.from_service_account_info(info, scopes=SCOPES)
    key_path = Path(key_source)
    if not key_path.is_file():
        raise FileNotFoundError(f"Service account key file not found: {key_path}")
    return service_account.Credentials.from_service_account_file(
        str(key_path), scopes=SCOPES
    )


def resolve_key_source(args: argparse.Namespace) -> tuple[str, bool]:
    """Return (source, is_json_string) from CLI args or env var."""
    if args.key_file:
        return args.key_file, False
    env_json = os.environ.get("PLAY_SERVICE_ACCOUNT_JSON", "").strip()
    if env_json:
        return env_json, True
    raise ValueError(
        "No credentials provided. Pass a key file as argument or set "
        "PLAY_SERVICE_ACCOUNT_JSON environment variable."
    )


def list_tracks(package_name: str, creds: service_account.Credentials) -> list[dict]:
    """Create an edit, list tracks, then delete the edit. Returns track list."""
    service = _build_service(creds)
    try:
        edit = service.edits().insert(packageName=package_name).execute()
        edit_id = edit["id"]
        try:
            tracks_resp = service.edits().tracks().list(
                packageName=package_name, editId=edit_id
            ).execute()
            return tracks_resp.get("tracks", [])
        finally:
            service.edits().delete(
                packageName=package_name, editId=edit_id
            ).execute()
    finally:
        service.close()


def format_tracks_human(tracks: list[dict]) -> str:
    """Format tracks for human-readable output."""
    if not tracks:
        return "No tracks found."
    lines: list[str] = []
    for track in tracks:
        name = track.get("track", "unknown")
        lines.append(f"  Track: {name}")
        for release in track.get("releases", []):
            status = release.get("status", "unknown")
            version_codes = release.get("versionCodes", [])
            user_frac = release.get("userFraction")
            parts = [f"    Release: status={status}"]
            if version_codes:
                parts.append(f" versions={version_codes}")
            if user_frac is not None:
                parts.append(f" userFraction={user_frac}")
            lines.append("".join(parts))
    return "\n".join(lines)


def format_tracks_json(tracks: list[dict], package_name: str) -> str:
    """Format tracks as a JSON object."""
    payload = {
        "package_name": package_name,
        "tracks": [
            {
                "track": t.get("track", "unknown"),
                "releases": [
                    {
                        "status": r.get("status", "unknown"),
                        "versionCodes": r.get("versionCodes", []),
                        "userFraction": r.get("userFraction"),
                    }
                    for r in t.get("releases", [])
                ],
            }
            for t in tracks
        ],
    }
    return json.dumps(payload, indent=2)


def language_state(package_name: str, creds: service_account.Credentials) -> dict:
    """Snapshot every language-bearing field in one aborted edit.

    Returns {"default_language", "listing_languages", "tracks"}; the edit is
    always deleted, so nothing is committed. Each read carries its own error
    string into the state (instead of unwinding the whole dump) so one bad
    endpoint cannot hide the other two inventories.
    """
    service = _build_service(creds)
    try:
        edit = service.edits().insert(packageName=package_name).execute()
        edit_id = edit["id"]

        def safe_read(call):
            try:
                return call().execute()
            except HttpError as exc:
                return {"_error": str(exc)}

        try:
            details = safe_read(
                lambda: service.edits().details().get(
                    packageName=package_name, editId=edit_id
                )
            )
            listings = safe_read(
                lambda: service.edits().listings().list(
                    packageName=package_name, editId=edit_id
                )
            )
            tracks_resp = safe_read(
                lambda: service.edits().tracks().list(
                    packageName=package_name, editId=edit_id
                )
            )
            listing_languages: list = (
                [listings["_error"]] if "_error" in listings else sorted(
                    l["language"] for l in listings.get("listings", [])
                )
            )
            tracks = [] if "_error" in tracks_resp else tracks_resp.get("tracks", [])
            return {
                "default_language": (
                    details["_error"] if "_error" in details
                    else details.get("defaultLanguage")
                ),
                "listing_languages": listing_languages,
                "tracks": tracks,
                "tracks_error": tracks_resp.get("_error"),
            }
        finally:
            service.edits().delete(
                packageName=package_name, editId=edit_id
            ).execute()
    finally:
        service.close()


def format_language_state_human(state: dict) -> str:
    """Format the language snapshot for humans."""
    lines = [
        f"DEFAULT LANGUAGE: {state.get('default_language')}",
        f"LISTING LANGUAGES ({len(state.get('listing_languages', []))}): "
        f"{state.get('listing_languages')}",
    ]
    if state.get("tracks_error"):
        lines.append(f"TRACKS: read failed: {state['tracks_error']}")
    for track in state.get("tracks", []):
        for release in track.get("releases", []):
            note_langs = sorted(
                n["language"] for n in release.get("releaseNotes") or []
            )
            lines.append(
                f"TRACK {track.get('track', 'unknown')}: "
                f"{release.get('name')} versions={release.get('versionCodes')} "
                f"status={release.get('status')} noteLangs={note_langs}"
            )
    return "\n".join(lines)


def _probe_media(aab_path: str) -> MediaFileUpload:
    """One upload source per probe call (a MediaFileUpload is single-use).

    Resumable with 16MB chunks: a single POST exceeds the client's 60s
    socket timeout on a ~220MB AAB, and the DEFAULT 100MB chunk did too on
    a slow runner (measured twice, 2026-12-08: both bundle probes timed out
    while internal sharing of the same bytes finished in 24s). 16MB keeps
    every request well under the timeout at runner throughput.
    """
    return MediaFileUpload(
        aab_path,
        mimetype="application/octet-stream",
        resumable=True,
        chunksize=16 * 1024 * 1024,
    )


def probe_bundle_upload(
    package_name: str, creds: service_account.Credentials, aab_path: str
) -> bool:
    """Reproduce edits.bundles.upload inside an edit that is always aborted.

    Returns True when the upload succeeded. The API error of a failed upload
    is the diagnostic payload, so it is printed, not swallowed.
    """
    service = _build_service(creds)
    try:
        edit = service.edits().insert(packageName=package_name).execute()
        edit_id = edit["id"]
        try:
            bundle = service.edits().bundles().upload(
                packageName=package_name,
                editId=edit_id,
                media_body=_probe_media(aab_path),
            ).execute()
            print(f"PROBE bundle-upload: OK versionCode={bundle.get('versionCode')}")
            return True
        except (HttpError, OSError) as exc:
            # OSError catches the socket-timeout class so a flaky transport
            # reads as a probe verdict instead of killing the step.
            print(f"PROBE bundle-upload: FAILED {exc}")
            return False
        finally:
            service.edits().delete(
                packageName=package_name, editId=edit_id
            ).execute()
            print("Edit aborted (no release state changed).")
    finally:
        service.close()


def probe_internal_sharing(
    package_name: str, creds: service_account.Credentials, aab_path: str
) -> bool:
    """Upload the same bytes via internal app sharing (no edit, no listing).

    Returns True when the upload succeeded. Success here means the AAB bytes
    are innocent and the failure lives in edit-scoped app state.
    """
    service = _build_service(creds)
    try:
        shared = service.internalappsharingartifacts().uploadbundle(
            packageName=package_name, media_body=_probe_media(aab_path)
        ).execute()
        print(f"PROBE internal-sharing: OK versionCode={shared.get('versionCode')}")
        return True
    except (HttpError, OSError) as exc:
        print(f"PROBE internal-sharing: FAILED {exc}")
        return False
    finally:
        service.close()


def delete_listing_language(
    package_name: str,
    creds: service_account.Credentials,
    language: str,
    *,
    write: bool = False,
) -> int:
    """Delete one listing language (committed: this is a live-store write).

    Without --write, prints what would happen and changes nothing. Returns 0
    when the language is gone (deleted, or already absent), 1 on API failure.
    """
    service = _build_service(creds)
    try:
        edit = service.edits().insert(packageName=package_name).execute()
        edit_id = edit["id"]
        committed = False
        try:
            listings = service.edits().listings().list(
                packageName=package_name, editId=edit_id
            ).execute()
            present = language in [
                l["language"] for l in listings.get("listings", [])
            ]
            if not present:
                print(f"LISTING {language}: already absent; nothing to do")
                return 0
            if not write:
                print(f"LISTING {language}: present; would delete "
                      f"(pass --write to execute)")
                return 0
            service.edits().listings().delete(
                packageName=package_name, editId=edit_id, language=language
            ).execute()
            service.edits().commit(
                packageName=package_name, editId=edit_id
            ).execute()
            committed = True
            print(f"LISTING {language}: DELETED and committed")
            return 0
        except HttpError as exc:
            print(f"LISTING {language}: delete FAILED {exc}")
            return 1
        finally:
            if not committed:
                try:
                    service.edits().delete(
                        packageName=package_name, editId=edit_id
                    ).execute()
                except HttpError:
                    pass
    finally:
        service.close()


def upload_whatsnew(
    package_name: str,
    creds: service_account.Credentials,
    track: str,
    whatsnew_dir: str,
    *,
    write: bool = False,
) -> int:
    """Replace the releaseNotes of a track's newest release (committed).

    The documented gap this closes: a notes-only re-upload. Re-running the
    publish workflow creates a NEW release; editing the existing one keeps
    versionCode and status untouched and swaps only the whatsnew text.
    Reads whatsnew-<locale> files exactly like the upload action does.
    Without --write, prints the planned change and touches nothing.
    Sibling releases on the track (drafts, halted rollouts) are preserved:
    only the chosen release's notes change.
    """
    whatsnew_path = Path(whatsnew_dir)
    if not whatsnew_path.is_dir():
        print(f"WHATSNEW: not a directory: {whatsnew_dir}")
        return 1
    notes = []
    for f in sorted(whatsnew_path.iterdir()):
        if not f.name.startswith("whatsnew-") or not f.is_file():
            continue
        notes.append(
            {"language": f.name.removeprefix("whatsnew-"), "text": f.read_text(encoding="utf-8")}
        )
    if not notes:
        print(f"WHATSNEW: no whatsnew-* files under {whatsnew_dir}")
        return 1

    service = _build_service(creds)
    try:
        edit = service.edits().insert(packageName=package_name).execute()
        edit_id = edit["id"]
        committed = False
        try:
            track_resp = service.edits().tracks().get(
                packageName=package_name, editId=edit_id, track=track
            ).execute()
            releases = track_resp.get("releases", [])
            if not releases:
                print(f"WHATSNEW: track '{track}' has no releases")
                return 1
            # Prefer completed releases: a draft or halted rollout can carry
            # a higher versionCode than the release the operator means.
            newest = max(
                releases,
                key=lambda r: (
                    r.get("status") == "completed",
                    max(int(v) for v in r.get("versionCodes", [0])),
                ),
            )
            old_langs = sorted(n["language"] for n in newest.get("releaseNotes") or [])
            new_langs = sorted(n["language"] for n in notes)
            print(f"WHATSNEW track={track} release={newest.get('name')} "
                  f"versions={newest.get('versionCodes')} status={newest.get('status')}")
            print(f"WHATSNEW languages {old_langs} -> {new_langs}")
            if not write:
                print("WHATSNEW: dry run; pass --write to commit")
                return 0
            newest["releaseNotes"] = notes
            # Rebuild in place: the releases field is the COMPLETE set for the
            # track, so dropping siblings would retire them server-side.
            track_resp["releases"] = [
                newest if r is newest else r for r in releases
            ]
            service.edits().tracks().update(
                packageName=package_name,
                editId=edit_id,
                track=track,
                requestBody=track_resp,
            ).execute()
            service.edits().commit(
                packageName=package_name, editId=edit_id
            ).execute()
            committed = True
            print(f"WHATSNEW: UPDATED and committed on track '{track}'")
            return 0
        except HttpError as exc:
            print(f"WHATSNEW: FAILED {exc}")
            return 1
        finally:
            if not committed:
                try:
                    service.edits().delete(
                        packageName=package_name, editId=edit_id
                    ).execute()
                except HttpError:
                    pass
    finally:
        service.close()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Verify Google Play Developer API v3 access."
    )
    parser.add_argument(
        "key_file",
        nargs="?",
        default=None,
        help="Path to service account JSON key file",
    )
    parser.add_argument(
        "--package-name",
        default=DEFAULT_PACKAGE,
        help=f"Android package name (default: {DEFAULT_PACKAGE})",
    )
    parser.add_argument(
        "--json",
        dest="output_json",
        action="store_true",
        help="Output track data as JSON",
    )
    parser.add_argument(
        "--language-state",
        dest="language_state",
        action="store_true",
        help=(
            "Dump the default language, listing languages, and per-track "
            "release-note languages instead of the plain track list"
        ),
    )
    parser.add_argument(
        "--probe-bundle",
        dest="probe_bundle",
        metavar="AAB",
        default=None,
        help=(
            "Reproduce edits.bundles.upload for AAB inside an edit that is "
            "always aborted; the printed PROBE line carries the verdict"
        ),
    )
    parser.add_argument(
        "--probe-internal-sharing",
        dest="probe_internal_sharing",
        metavar="AAB",
        default=None,
        help=(
            "Upload AAB via internal app sharing (no edit, no listing state); "
            "the printed PROBE line carries the verdict"
        ),
    )
    parser.add_argument(
        "--delete-listing",
        dest="delete_listing",
        metavar="LANG",
        default=None,
        help=(
            "Delete one listing language (a committed live-store write); "
            "dry-run unless --write is also passed"
        ),
    )
    parser.add_argument(
        "--write",
        action="store_true",
        help="Execute the write modes' commit (default: dry-run)",
    )
    parser.add_argument(
        "--upload-whatsnew",
        dest="upload_whatsnew",
        nargs=2,
        metavar=("TRACK", "DIR"),
        default=None,
        help=(
            "Replace the releaseNotes of TRACK's newest release with the "
            "whatsnew-<locale> files under DIR (committed; dry-run without "
            "--write)"
        ),
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    try:
        key_source, is_json_string = resolve_key_source(args)
        creds = load_credentials(key_source, is_json_string=is_json_string)
    except (FileNotFoundError, ValueError, json.JSONDecodeError) as exc:
        print(f"Credentials error: {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"Unexpected credentials error: {exc}", file=sys.stderr)
        return 1

    for probe_path in (args.probe_bundle, args.probe_internal_sharing):
        if probe_path and not Path(probe_path).is_file():
            print(f"Probe file not found: {probe_path}", file=sys.stderr)
            return 1

    # A probe's exit code says the probe COMPLETED, not that the upload
    # succeeded: the verdict travels in the printed PROBE line so one CI run
    # can carry a reproduced failure and the follow-up probe together.
    mode_requested = bool(
        args.language_state
        or args.probe_bundle
        or args.probe_internal_sharing
        or args.delete_listing
        or args.upload_whatsnew
    )
    try:
        if args.language_state:
            state = language_state(args.package_name, creds)
            print(format_language_state_human(state))
        elif not mode_requested:
            tracks = list_tracks(args.package_name, creds)
            if args.output_json:
                print(format_tracks_json(tracks, args.package_name))
            else:
                print(f"Tracks for {args.package_name}:")
                print(format_tracks_human(tracks))
        if args.probe_bundle:
            probe_bundle_upload(args.package_name, creds, args.probe_bundle)
        if args.probe_internal_sharing:
            probe_internal_sharing(
                args.package_name, creds, args.probe_internal_sharing
            )
        if args.delete_listing:
            return delete_listing_language(
                args.package_name, creds, args.delete_listing, write=args.write
            )
        if args.upload_whatsnew:
            track, whatsnew_dir = args.upload_whatsnew
            return upload_whatsnew(
                args.package_name, creds, track, whatsnew_dir, write=args.write
            )
    except HttpError as exc:
        print(f"API error: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"Network error: {exc}", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"Unexpected error: {exc}", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
