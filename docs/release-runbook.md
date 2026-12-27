# Coordinated Release Runbook (F-Droid + Play Store)

End-to-end procedure for shipping a new Anti-Vocale version to both stores in
sync, so that when the F-Droid MR is approved the new version is already online.

**First formalized for v1.9.0** (2026-08-01). Each step lists the mechanical
proof required before it is considered done.

## Prerequisites

- Working tree on `main`, clean or with only intended changes committed.
- `keystore.properties` present locally (release signing key).
- GitLab token at `~/.config/gl-token` (F-Droid MR polling; Pipeline:Read + MR read).
- F-Droid data fork checked out at `~/data/repo/personal/fdroid-data`, on the current recipe branch (`anti-vocale-1.10.0` as of v1.11.0; check `git branch --show-current` there).

## Step -1. Fresh host bootstrap (run once per host; nothing to remember)

```bash
scripts/release-fork-bootstrap.sh
```

One command produces the sanctioned fork-checkout state on any host. Why it
exists (all learned running 1.14.0 from the Mac for the first time):

- A fresh clone of the fork lands on its DEFAULT branch `com.antivocale.app`,
  which is a **1.8.1-era fossil**: nobody has pushed it since the
  checkupdates-bot flow started (the bot writes releases to fdroiddata
  master; the fork branch is written only by finalize, and only when the bot
  has not done the work). The mirror-sync guard fires on it, and its old
  advice ("reset onto it") would have resurrected the fossil. The guard now
tells fossils from maintainer edits by newest recipe version; the bootstrap
simply never lands you there.
- The sanctioned state is a **LOCAL-ONLY** recipe branch the origin does not
  have (that is why the sync guard passes "at or past origin's" on bird).
- The pre-push hook (signed-APK-URL gate) is installed in the clone.
- The mirror checkout's push URL is re-pointed to SSH: GitHub https token
  auth is not configured on every host, SSH is.
- Host quirks already fixed in the scripts: BSD `wc` padding broke
  check-fdroid-release.sh's srclib-pin compare on macOS (2026-10-09).

**Why we still touch the recipe at every release (and why we no longer open
MRs).** The two facts are easy to conflate into "the recipe is static now":
the **MR is the bot's job** (Step 7b; AutoUpdateMode + CurrentVersionCode),
but the **recipe block itself is still ours to generate**: our own
reproducible-fdroid reference build clones the recipe from the MIRROR and
builds exactly the block we wrote, producing the signed APKs the bot's
pipeline then verifies against. Nobody's memory required: the guard and the
bootstrap above encode both facts.

## The two stores, and what must stay in sync

| Concern | F-Droid | Play Store |
|---|---|---|
| Source commit | same tag | same tag |
| versionName / versionCode | per-ABI codes (base*10+abi) | base versionCode |
| Timing | when MR approved | independent |
| Artifact | unsigned APK (F-Droid resigns) | signed AAB |

Only the **version number and commit** must match. The two stores can be
published at different times; there is no hard coupling. The one hard
dependency: the F-Droid recipe `binary:` URLs must resolve (HTTP 200) **before**
the recipe is pushed to the fork, otherwise the F-Droid pipeline fails.

## Step 0. Version-scoped catalog index (TASK-643, at the version bump)

The community-catalog index is version-scoped: the app reads
index-<versionName>.json (derived by gradle from the release bump, SNAPSHOT
stripped) and bundles that same file as its offline asset. At the version
bump: copy the newest existing index file to the new version's name, add the
entries the new app supports (the previous release's entry additions wait
here), and update ExternalCatalogTest's count pin + the docs row + the
model-inventory note. The unsuffixed index.json stays FROZEN: it is the
remote index every installed app <=1.13.x reads, and it never receives new
entries (only compatible fixes, e.g. a broken mirror URL). Dev builds point
at the not-yet-published versioned file and fall back to the bundled asset,
so an entry cannot reach installed apps before the release that supports it.

**Three mechanical duties around the versioned files (all fail loudly if
forgotten: the pre-push guard check-release-version.py now verifies the
versioned asset exists and parses):**
- RELEASE bump: copy the newest index to the new version's name (the guard
  fails the push otherwise).
- SNAPSHOT bump (the post-release same-day bump): copy the CURRENT released
  version's index to the new snapshot name too, or every dev build of the
  window hard-fails its catalog load (remote 404 + missing asset).
- RELEASE cleanup: DELETE the previous release's versioned index (the running
  build only ever reads its own versionName's file; keeping old ones ships
  dead KB in every APK). The assets dir must hold exactly index.json + one
  index-<version>.json, pinned by a test.
- Compatible fixes (e.g. a broken mirror URL) must be applied to EVERY live
  file carrying the entry: the frozen index.json AND every shipped versioned
  index (1.14.0-installed apps read index-1.14.0.json forever).

## Step 1. Version bump (in the app repo)

In `app/build.gradle.kts`:
- `versionCode = N` (base; Play Store uses this directly).
- `versionName = "X.Y.Z"`.
- The per-ABI mapping in `androidComponents.onVariants` derives `base*10 + abiCode`
  (1=armeabi-v7a, 2=arm64-v8a, 4=x86_64). No hardcoding; a version bump does not
  require editing the mapping: the derivation reads `defaultConfig.versionCode`
  itself and fails the build when it is unset (TASK-683.2 removed the `?: N`
  fallback literal, which sat at 44 from the v1.13.0 bump while the base moved
  to 45 then 46: it kept the preflight check red through two shipped releases,
  and any consumer resolving the base from it would have emitted the live
  v1.13.0 codes).
- The `versionCode = N` literal form is load-bearing: scripts/new-fdroid-version.py,
  scripts/check-fdroid-release.sh, scripts/release-preflight.sh, and
  scripts/check-release-version.py all parse it from this file.

Proof: `./gradlew :app:assembleFdroidDebug` succeeds; the per-ABI APKs report the
expected versionCodes in their filenames.

## Step 2. Release notes + changelogs

Three audiences, three artifacts (learned shipping v1.11.0):
1. **Play what's-new**: all sections of `docs/play-store/release-notes.xml` FIRST, then `scripts/extract-release-notes.py --output-dir /tmp/whatsnew` (enforces <=490 chars per locale; uk-UA is NOT supported by the console form, keep it out). The publish workflow reads the XML; forgetting to add the version ships the PREVIOUS notes. If notes are edited after publishing, dispatch the `Upload whatsnew` workflow (`gh workflow run upload-whatsnew.yml -f track=internal`): it replaces the notes of the track's newest completed release in place; re-publishing instead would create a new release.
2. **GitHub release body**: two sections, "For everyone" (user-facing bullets, measurements) and "For developers" (families, policies, docs pointers, closed-issue list). Diff vs the PREVIOUS TAG, not the rc.
3. **Fastlane changelogs** (`fastlane/metadata/android/<locale>/changelogs/<code>.txt`): F-Droid new-version notes, one file per locale directory that exists, named after the **base** versionCode.

Proof: the XML contains the new version in every locale section; the extractor runs green (it pins the released versionName against every locale's latest heading: a wording the heading regex does not recognize fails the build instead of silently shipping the previous version's notes, the 2026-09-14 near-miss); the changelog files exist and reference the correct versionCode.

## Step 3. Commit and push main (build-first: NO tag here)

The tag is created LATER, by Step 5b's publish act, together with the release
and all binaries. Until then no tag exists, so the fdroid checkupdates bot
(`UpdateCheckMode: Tags`) cannot see the version at all; when the tag appears,
every `binary:` URL already resolves. This ordering replaced the old
tag-then-build flow, which the bot's sweep could race (2026-09-04: bot MR at
06:23 UTC, signed APKs attached ~07:20, pipeline 404).

```bash
git commit -m "release: vX.Y.Z (versionCode N) - <summary>"
git push origin main
SHA=$(git rev-parse HEAD)   # the bump commit: recipe, dispatch and tag all anchor here
```

Proof: `git ls-remote origin main` shows origin/main at `$SHA`; `git ls-remote --tags origin | grep -c vX.Y.Z` prints 0 (the tag must NOT exist yet).

## Step 4. Update the F-Droid recipe (BEFORE building references)

The `reproducible-fdroid` job clones the recipe **from the mirror**
(`paoloantinori/fdroid-data-mirror`, branch `av1100-slim`) and builds whatever
`commit:` it points to. Therefore the MIRROR must be pushed before the
reference build runs. The FORK push comes later, after Step 6's gate: the fork
push is what triggers the fdroiddata pipeline, and that pipeline must not
start until the signed reference APKs exist (the 2026-08-31 race).

```bash
cd ~/data/repo/personal/fdroid-data
# FIRST sync the recipe branch from upstream master (research 2026-09-01:
# fdroiddata accepts per-app or per-version branch names, but the MR diffs
# against master, and master keeps moving via rewritemeta and bot merges; a
# branch left at the previous merge shows reversions in the MR diff. The
# recipe file itself is normally identical to master right after a merge, so
# the reset discards nothing):
git fetch upstream master
git diff HEAD upstream/master -- metadata/com.antivocale.app.yml   # expect empty
git reset --hard upstream/master
# Generate the three per-ABI blocks with the repo script (NEVER hand-append:
# the 2026-08-30 hand edit landed the blocks inside VercodeOperation's list
# and cost three failed reference builds). BUILD-FIRST: pass the bump commit
# explicitly (--commit); the default peels the tag from origin, and no tag
# exists yet.
cd ~/data/repo/personal/anti-vocale
python3 scripts/new-fdroid-version.py \
  --recipe ~/data/repo/personal/fdroid-data/metadata/com.antivocale.app.yml \
  --commit "$SHA" --write
cd - && git diff metadata/com.antivocale.app.yml   # review the generated blocks
```

**Cross-check BEFORE pushing anywhere (TASK-420):** run
`SKIP_BINARY_URLS=1 EXPECT_COMMIT="$SHA" scripts/check-fdroid-release.sh vX.Y.Z`
from the repo root and require
ALL CHECKS PASSED. It pins the invariants that drifted silently on 2026-08-31
(stale sherpa srclib pin cloned from the old blocks: 1.13.4 in the recipe vs
1.13.5 in the app; issue #38) and rejects consecutive blank lines, the
formatting class that made the fork CI's `fdroid rewritemeta` job red on
1.11.1 (a generator join bug fixed 2026-09-01). SKIP_BINARY_URLS=1 because on a fresh release the
signed assets only exist after step 5b's publish act; the FULL checker (URLs included,
no env var) is the post-build, pre-bot-MR gate. If the pin check fails, the
generator should already have synced it: a failure means the recipe was edited by
hand, fix the blocks and re-run.

Run `/simplify` and `/code-review high` on the diff before pushing. Check:
- Three versionName/versionCode blocks; the commit SHA matches the tag.
- `binary:` is a multi-line block (trailing space after the key, URL on next line).
- `CurrentVersion` / `CurrentVersionCode` updated (CurrentVersionCode = the MAX per-ABI code).
- No stale `fix-pg-map-id` or other postbuild experiments left over.

**VersionCode consistency check (mandatory).** The app derives per-ABI codes as
`base*10 + abi` (1=armeabi-v7a, 2=arm64-v8a, 4=x86_64). The recipe hardcodes all
three plus `CurrentVersionCode`. A transposed digit would silently mispublish an
ABI. Verify before every push:

```bash
base=$(grep -m1 'versionCode = ' app/build.gradle.kts | grep -oE '[0-9]+')
echo "armeabi-v7a=$((base*10+1)) arm64-v8a=$((base*10+2)) x86_64=$((base*10+4))"
# CurrentVersionCode must == base*10+4 (the MAX/x86_64 code; fdroiddata convention, licaon-corrected on MR 47391).
```

Then commit (do NOT push the fork yet; Step 6 gates the push):

```bash
git add metadata/com.antivocale.app.yml
git commit -m "Update to vX.Y.Z (versionCode ABC/ABD/ABF): <summary>"
# NO fork push here: the fork push triggers the fdroiddata pipeline, which
# 404s until the signed reference APKs exist. Push after Step 6's gate.
# INVARIANT (2026-09-01 incident): the fork remote is written ONLY at finalize
# (Step 6), with --force-with-lease. prepare and sync-fdroid-mirror never touch
# it; a manual reconciliation push mid-flow is what started the doomed 404
# pipeline. The branch is reset onto fdroid/master each release, so the
# finalize push is non-FF BY DESIGN; the lease plus the recipe-content guard in
# the script keep a maintainer's suggestion commits (!47391-style) safe.
# On a fresh fork clone, install the pre-push hook (backup + shim; exact
# commands in the header of scripts/fdroid-recipe-pre-push.sh): it refuses ANY
# push of a recipe-carrying branch until the signed APK URLs resolve, so the
# premature-push class cannot recur even by hand.
```

**THEN the mirror (the step the workflow actually reads):** the reproducible
job clones the GitHub mirror `paoloantinori/fdroid-data-mirror`, branch
`av1100-slim`, NOT this fork. Pushing only the fork fails the recipe-commit
guard (2026-08-30, twice). The sync requires the COMMIT above (it stamps the
mirror commit with the fork SHA that must contain the synced content):

```bash
cd ~/data/repo/personal/anti-vocale
scripts/sync-fdroid-mirror.sh
# cp + commit + push of the recipe to the mirror (branch av1100-slim). Fails
# loudly on an uncommitted fork recipe, a diverged checkout, or a mirror not
# on av1100-slim; verifies the remote branch matches before declaring sync.
# DRY_RUN=1 prints the actions instead (fetches, guard and diff still run).
```

## Step 4b. Verify the LIVE fdroiddata pins (post-release watch)

Our recipe copy and the nightly sync check validate OUR side only. The build
that ships runs from fdroiddata, and the checkupdates-bot MR carries the NEW
version's blocks: the GH #175 failure (2026-10-31) lived in the bot MR's
added blocks while our copy was already correct. After a release lands, run:

```bash
./scripts/check-fdroid-pin.sh
```

It compares `.sherpa-version` against the LIVE fdroiddata master (newest
block) and every open MR's ADDED pins. On a mismatch: fix the master via MR
(see Step 4's flow), and comment the correct pin on the bot MR (pushing to
the bot's branch needs fdroiddata rights we do not have). Answer F-Droid
maintainers' questions in the same day: their cycles are volunteer time.
Re-run until both checks pass and the F-Droid build goes green; only then
close the tracking issue.

## Step 5. Build reference APKs (reproducible F-Droid, pre-tag dispatch)

Dispatch the workflow with the bump COMMIT (no tag exists yet). The job clones
the mirror recipe (which points at that commit), builds, signs, and uploads
every release asset as workflow ARTIFACTS; nothing is published.

```
gh workflow run android-release.yml -f commit=$SHA
```

One command chains the whole pre-build half: gate A (the SKIP_BINARY_URLS=1
checker in EXPECT_COMMIT mode), the mirror sync above, the stale-asset cleanup
below (a no-op while the release does not exist), and this dispatch:

```
scripts/release-fdroid-references.sh prepare vX.Y.Z $SHA
```

A built-in guard step fails the job fast if the recipe's `commit:` does not match
the dispatched SHA, so a stale-recipe reference cannot ship silently.

**Stale-asset rule:** before ANY re-dispatch after publishing, DELETE the
canonical `app-fdroid-*` release assets (signed + unsigned): the workflow's
uploads are the `binary:` targets, and whatever is attached when the recipe
pushes is what F-Droid ships. The script cannot tell a "right" prior asset
from a wrong one, so the cleanup is unconditional; `prepare` does it
automatically (pattern-matched against the live asset list).

Two jobs:
1. `Build` assembles the unsigned APKs (artifact `app-fdroid-release`) and the
   tester APKs (artifact `tester-apks`).
2. `reproducible-fdroid` rebuilds inside the F-Droid buildserver image, signs the
   three per-ABI APKs with `apksigner` (v2/v3 only, `--alignment-preserved`),
   and uploads them as the `fdroid-signed-references` artifact.

This is the slowest step: sherpa-onnx is compiled from source for 3 ABIs (~3h:
3h02m on v1.12.0, 3h20m on v1.12.1; the historical 25-40 min figures described
a prebuilt-AAR era recipe).

**Post-publish variant (v1.13.1, 2026-09-23):** when the release already exists
(the Step-8 discovery path), the references dispatch MUST carry `-f tag=vX.Y.Z`:

```
gh workflow run android-release.yml --ref vX.Y.Z -f tag=vX.Y.Z
```

The signed-APK attach step is gated on the tag input; a publish-only dispatch
(with `-f play-store-track` or with no inputs) builds and signs the references
in the container and then DISCARDS them at cleanup: on v1.13.1 one such run
produced all three signed APKs and attached none (70 minutes lost). With the
tag input the Publish job stays skipped (no track) and the attach steps fire.
In every case the dispatch goes through the script or this exact form; the
project hook `block-raw-release-dispatch.py` now blocks hand-typed
`gh workflow run android-release.yml` in agent sessions (escape marker
`#release-script-escape` records a justified exception).

Proof: `scripts/release-run-verdict.sh <id>` prints VERDICT OK (the signing
job's verdict, not the run's: a green run can carry a SKIPPED signing job and
`gh run watch --exit-status` exits 0 on it; run 37921765037 at 1.14.0 did
exactly that until c4d43dbb fixed the cause and this script closed the
detection gap; prepare now runs it automatically ~5 min after dispatch), and
the three artifacts are present. NOTE the run id prepare printed at dispatch
(the time-pinned capture; a bare `gh run list --limit 1` can return a
concurrent run, the race TASK-879 closed) for Step 5b; if prepare printed
NOT CAPTURED (a missed poll), recover the id with
`gh run list --event workflow_dispatch --created ">=<dispatch instant>"`.
`gh release view vX.Y.Z` still 404s: nothing is public yet.

## Step 5b. Publish: tag + release + all binaries in one act

The device model matrix must already be green (Preflight and verify gates);
it runs before the Step 5 dispatch so a failure never wastes the reproducible
run.

`scripts/release-create.sh` downloads the three artifacts, verifies the 12-file
set, and creates the tag, the release, and every asset with ONE `gh release
create`. That single command is the moment the version becomes public; from it
on, the recipe's `binary:` URLs all resolve, so the checkupdates bot cannot hit
a partial release whatever its schedule. (Window that remains: GitHub
publishes the release before the asset uploads finish, and the 2026-09-23
v1.13.1 bot MR proved fdroid CAN build inside that window: its verifier got a
404 on `app-fdroid-armeabi-v7a-release.apk` and the MR went red with the
binary still landing minutes later. If a bot MR comes red with
"Downloading Binaries ... failed", HEAD-check the three `binary:` URLs first:
they resolve once uploads settle, and the fix is asking fdroid for a re-run,
not touching the recipe.)

```
scripts/release-create.sh vX.Y.Z --run-id <id> --commit $SHA --notes-file <github-body.md>
```

`--notes-file` is the curated GitHub release body from Step 2.2 saved to a file.

Proof: the script's post-checks pass (tag at `$SHA`, 12 assets). `gh release
view vX.Y.Z --json assets --jq '.assets[].name'` lists the three **signed** (no
`-unsigned`) APKs among them. If `gh release create` dies mid-upload the post
checks fail loudly; finish with `gh release upload vX.Y.Z <remaining files>`
(the release is public but partial until then, so act quickly).

LEGACY fallback (`-f tag=` dispatch, the workflow creates the release itself):
still supported by `prepare vX.Y.Z` without the commit arg; do not use it for
releases the bot can race.

## Step 6. Verify binary: URLs resolve

The recipe `binary:` uses `%v` which F-Droid resolves to the versionName. Resolve
it manually and HEAD-check each URL:

```bash
for abi in armeabi-v7a arm64-v8a x86_64; do
  curl -sIL "https://github.com/RisorseArtificiali/anti-vocale/releases/download/vX.Y.Z/app-fdroid-${abi}-release.apk" \
    | grep -E '^HTTP|^location' | tail -1
done
```

Proof: all three return HTTP 200 (after redirect).

One command covers this plus two more gates:
`scripts/verify-github-workflow-before-recipe-push.sh vX.Y.Z` also requires
the reproducible job to have SUCCEEDED (not just finished) and the fork and
mirror recipes to be identical. It exists because on 2026-08-31 the recipe was
pushed while the reference build was still running, and the fdroiddata
pipeline failed on 404 binary URLs; run it before every recipe push, after
Step 5b completes (the release must exist by then; in build-first order it
does, created by the publish act).

**Only after the gate passes, push the fork, UNLESS the bot already did the
work** (v1.12.1 lesson, now built into `finalize`): with build-first ordering
the tag and its signed assets appear atomically, so fdroiddata's checkupdates
bot can land the release's recipe on master directly (for 1.12.1 it committed
`bot: Update Anti-Vocale to 434` within hours of the tag, content identical to
ours). `finalize` diffs the fork branch's recipe against upstream master and,
when they match, skips the push and the MR entirely; a real difference
(typically a stale srclib pin the bot copied forward after a sherpa bump)
falls through to the normal push+MR path as the correction. When the push does
happen it is what triggers the fdroiddata pipeline (until now the signed APKs
were not there yet). The push
is NON-FF by design (the branch was reset onto fdroid/master at Step 4), so
use the lease, and never discard origin-side Builds content (a maintainer's
edits; the machine-managed CurrentVersion fields are exempt because the
generator regenerates them):

```bash
cd ~/data/repo/personal/fdroid-data
git push --force-with-lease origin anti-vocale-1.10.0   # the current recipe branch (see Prerequisites)
# A pre-push hook in this checkout (scripts/fdroid-recipe-pre-push.sh in the
# app repo) blocks any push of the recipe branch until the signed APK URLs
# resolve, so the premature-push class cannot recur even by hand.
```

One command chains the whole post-build half: this gate, the fork push (only
if local recipe commits are pending), and the Step 7 pipeline status:

```
scripts/release-fdroid-references.sh finalize vX.Y.Z
```

## Step 7. Verify F-Droid reproducibility pipeline

The fork push (Step 6) triggered the fdroiddata pipeline in the fork project.
Poll it by recipe branch AND the fork SHA you pushed (a branch-only poll on
the long-lived recipe branch would return the PREVIOUS release's pipeline;
the `!43599` endpoint this step used until 2026-08-31 kept answering with a
merged 1.8.2-era green). `finalize` does this exact poll:

```bash
scripts/release-fdroid-references.sh finalize vX.Y.Z
# manual equivalent: GitLab API pipelines?ref=<recipe branch>&sha=<fork SHA>
```

Proof: GitLab pipeline `success`; the build is marked "verified reproducible".

## Step 7b. The update MR is the checkupdates bot's job (do NOT open one manually)

Since mid-September 2026 the F-Droid side is autonomous: the recipe carries
`AutoUpdateMode: Version` + the new `CurrentVersionCode`, so F-Droid's
**checkupdates bot** detects the GitHub release and opens the update MR on
fdroiddata by itself (evidence: 414, 434 and 444 all landed as "bot: Update
Anti-Vocale to <code>" commits; 454 became MR !49871 the morning after the
v1.13.1 release). Our acts end at Step 6/7: fork branch pushed (reference
build) and pipeline green. Then VERIFY the bot did its part:

```bash
scripts/check-fdroid-bot-mr.sh <CurrentVersionCode>
# e.g. scripts/check-fdroid-bot-mr.sh 454
```

A manual MR from the fork is the FALLBACK only (the bot has not opened one
within a few days, or the change is not a plain version bump the bot can
generate: new app, new srclib, category changes). The 2026-09-23 correction:
the maintainer had to point out the bot flow after a stale manual-MR habit
nearly opened a duplicate; the check script exists so no session repeats it.

## Step 8. Play Store (independent of F-Droid timing)

**Do NOT dispatch anything after the release is published.** The
`release: published` event already runs the Publish job (the workflow
condition covers it): publishing the GitHub release produces ONE run that
builds, builds the F-Droid reference APKs, and parks its Publish job at the
`production` environment gate. Approve THAT run in the Actions UI
(Environment "production" -> pending deployment, or the run page's
"Review pending deployments"); the AAB is built and waiting by then.

Gate precondition (2026-09-26 lesson): the `production` environment's
deployment-branch policy must admit the ref the run was dispatched from
(policy today: `main`, `v*`, and `release/*`; the last was added 2026-09-26
after run 36262228446 was rejected at the gate). A non-admitted ref fails
ONLY at the gate, after build and tests already burned ~15 min of runner
time. Before dispatching from any new ref shape, check the policy (Settings
-> Environments -> production -> Deployment branches, or
`gh api repos/RisorseArtificiali/anti-vocale/environments/production/deployment-branch-policies`)
and add the pattern first. The pre-dispatch predicate that automates this is
TASK-683.4.

The 2026-09-21 near-miss this rule comes from: the old v1.12.1-era habit of
ALSO dispatching `-f play-store-track=...` after publishing produced a second
run with the SAME gated Publish job (and WITHOUT the reference-APK job), so
two approvals were pending for the same versionCode; both approved, the
second upload fails on the duplicate versionCode and the Actions history
shows twin "Android CI/CD" runs every release.

The dispatch form remains valid BEFORE the GitHub release exists (internal
track testing pre-announcement; build-first mode, Step 5) and as RECOVERY if
the release run was cancelled by mistake: pin the release ref,
`gh workflow run android-release.yml --ref vX.Y.Z -f play-store-track=internal`
(a bare SHA is rejected with 422, and a main-tip dispatch after the
post-release snapshot bump fails the notes extractor on the version mismatch).

Branch-ref recovery form (2026-09-26, v1.13.2): when the release-event build
itself failed on a defect fixed only AFTER the tag (that day: the
hi-IN/ru-RU/tr-TR notes headings), the tag-ref form above just rebuilds the
same broken notes. The working form is a branch-ref dispatch:
`gh workflow run android-release.yml --ref release/vX.Y.Z -f play-store-track=production`.
GUARD: this is allowed only when `git diff --name-only vX.Y.Z..release/vX.Y.Z`
shows release-notes/metadata files only (docs/play-store/** and similar); any
code delta breaks the same-source-commit invariant and needs a re-cut
instead. v1.13.2 was recovered this way (Play AAB built at bece9376 while
tag, recipe and F-Droid binaries are d1769f0a; the delta is notes-only):
whether that divergence becomes a sanctioned class or forces a re-cut is the
maintainer decision tracked in TASK-683.7. When only the STORE listing notes
were wrong and the GitHub release is fine, the console paste (checklist item
1 below) remains the preferred, divergence-free alternative.

Proof: Play Console shows the new release in review/published.

## Post-release

- **If the release was cut from a side branch (scoped micro-release): merge the
  tag back into main the same day** (`git merge vX.Y.Z`, content conflicts
  resolve toward main; expect the net diff to be version files only). Otherwise
  main keeps the old version line and the next release's preflight/guards read
  stale versions (main sat at 1.11.1 while v1.11.2/v1.11.3 shipped; found
  2026-09-06). Then set main's `versionName` to the next planned version with
  `-SNAPSHOT` so unreleased builds self-identify in the About row, and replace
  the versioned catalog index (`mv index-X.json index-(X+1).json`; exactly one
  index file, never the released version's).
- **Close the day deterministically: `scripts/check-postrelease.sh vX.Y.Z`
  must print POST-RELEASE STATE OK** (exit 0). It asserts the merge-back, the
  next-SNAPSHOT versionName, the single renamed catalog index, and upstream
  fdroiddata carrying the version with a green cross-check, and it refuses to
  run when a local release tag points at a different commit than origin's
  (a hard stop: resolve the tag by hand, the script will not overwrite it).
  The upstream leg
  WARNs while the checkupdates bot has not landed yet (~a day after the tag):
  re-run later until it turns OK. This replaces the manual eye-proof that
  preceded it (`git log vX.Y.Z --not main` empty).
- Update `project_play_store_release.md` memory with any new gotchas.
- Keep the F-Droid MR polling cron active until merge.
- If reproducibility fails: do NOT stack workarounds. Diff the built vs reference
  APK (`apksigcopier`, `unzip -l` diff) to find the nondeterministic element.

## Preflight and verify gates (TASK-335, added after v1.10.0)

Toolchain expectation for the F-Droid build servers (TASK-710, AGP 9 bump):
the recipe (metadata/com.antivocale.app.yml) is UNCHANGED and pins NO JDK
line at all - the buildserver image's own JDK is what runs the build.
fdroidserver resolves the build to the repo wrapper (gradlew-fdroid ->
our gradlew), which downloads Gradle 9.8.0; that Gradle needs a JDK 17+
on the image to start (AGP 9.4.1 floor). If a buildserver run ever fails
at Gradle startup, check the image JDK, not the recipe. The wrapper, not
the recipe, is the Gradle version carrier.

One command before the pre-tag dispatch and again before publishing:

```bash
scripts/release-preflight.sh --tag vX.Y.Z --commit $SHA   # --commit: build-first (no tag yet); add --offline to skip network checks
# The preflight checks that .sherpa-version, fetch-sherpa-aar.sh, and the
# build.gradle.kts SRCLIB PIN comment are in sync, and that the fork recipe's
# srclib pin matches the commit in .sherpa-version. --commit makes the
# recipe-commit check run against the bump SHA instead of a tag that does not
# exist yet (without it, preflight fails spuriously in build-first order).
scripts/release-verify.sh vX.Y.Z            # after the publish act completes
```

MANDATORY, not advisory (2026-09-26 lesson): both of that day's release
failures were preflight-detectable, and preflight had not been run (the
fallback-literal check was failing on the tree through two shipped releases).
A FAIL blocks the dispatch or the publish, no exceptions; the script's exit
code is the verdict. The entrypoints chain it (TASK-683.1, commit f6c232ed):
release-create.sh runs it as guard 0 and release-fdroid-references.sh prepare
as phase 0, both refusing on a nonzero exit; a manual run in the same sitting
remains the hard step only for dispatches issued outside those two scripts.
Note the notes-extraction check legitimately fails on
post-release main (the tree is at the next-version SNAPSHOT with no notes
section yet); at bump time it must be green.

Device model matrix (TASK-413, GH #68), BEFORE the Step 5 dispatch (a matrix
failure must not waste the ~3h reproducible run): every bundled backend loads
and transcribes once on the connected phone, and the script exits 0 only with
a SUCCESS row for each; skipped models fail the gate explicitly. It exercises
the debug build installed on the phone (one variant per entry, the one the
app's own resolver picks), so install the release tree first
(`./scripts/install.sh`):

```bash
scripts/device-model-matrix.sh --audio <short real speech clip>
```

The preflight encodes every failure mode of the v1.10.0 release day:
version-code derivation; Play release notes
within the 500-char limit (the extractor fails the build on over-length since
74aa4f2); fastlane changelogs present and within 500 chars (F-Droid limit);
the sherpa AAR on disk matching the fetch-script version and upstream size;
the fork recipe's newest Builds entry pointing at the tag commit with the
right vercodes and CurrentVersionCode; and, critically, the recipe's sherpa
srclib pin matching the sherpa tag of the AAR version (a stale pin builds the
F-Droid APK with a different native stack than every other artifact). Since
2026-08-31 it also verifies every recipe `ndk:` pin has an exact-version entry
in the reference workflow's NDK preinstall map (that day the 1.11.0 blocks
moved to r28c while the workflow preinstalled only r27c: fdroidserver cannot
download NDKs in that container, and the reference build died ~40 min in).
Since 2026-09-28 it also fails on a reintroduced per-ABI `?: N` fallback
literal and on a missing requireNotNull guard on the base code (TASK-683.2).
The NDK pin's authoritative form is the recipe's `ndk:` fields
(https://f-droid.org/docs/Build_Metadata_Reference/#build_ndk); the
r-string to sdkmanager-revision lookup is the android/ndk wiki
(https://github.com/android/ndk/wiki: r27c = 27.2.12479018, the exact
pair the !46215 job logs printed). TASK-609.

## Dispatch semantics and hard rules (v1.10.0 + 1.10.0-final lessons)

- **The mirror is the #1 drift source** (2026-08-21: three reference failures traced to it).
  Before ANY `workflow_dispatch` of the reproducible job: `diff` the mirror's recipe
  (github.com/paoloantinori/fdroid-data-mirror, branch `av1100-slim`) against the live
  fdroiddata MR HEAD for the app. The workflow guard will fail loudly on drift, but
  checking first saves a ~3h build cycle.
- **Never `[ci skip]` on fdroiddata MRs**: their runners allow 4h; skipping blocks the
  maintainers' verification (learned 2026-08-21).
- **The reproducible job's guard is the last line of defense**: it fails the build
  unless every versionCode of the newest recipe block exists, its embedded
  versionCode matches, AND its embedded git revision equals the recipe's commit.
  A red guard is never "retry it": read the error, it names the exact drift.
- **fdroiddata uses ONE build block per versionCode sharing the versionName**:
  "the newest version" = all blocks whose versionName equals the last one.
- **Fastlane screenshot deletions do not propagate** to the F-Droid repo; same-name
  overwrites do. To retire a bad screenshot, replace it (commit a clean file under
  the same name), never just delete it upstream.

- `workflow_dispatch` with `-f tag=` checks out THE TAG COMMIT: anything fixed
  on main after tagging (notes, scripts, recipe couplings) does not reach that
  artifact. Fix-forward on main and dispatch WITHOUT the tag when the artifact
  content itself must include post-tag changes (same versionCode is fine for
  builds; see the next rule for uploads).
- Play rejects re-uploading an already-uploaded versionCode. Fix release notes
  by pasting them in the console; do not re-dispatch with `play-store-track`
  for the same code. internal is the deliberate default so promotion to
  production stays a human console decision.
- NEVER `gh release upload --clobber` on the canonical `app-fdroid-<abi>-release.apk`
  names: they are the F-Droid reproducibility references. Interim builds must
  be copied to a distinct filename before upload.
- Release-sanity's scope, stated exactly (2026-09-26 correction): the
  `needs`-wait on the reproducible job (TASK-641, commit 21870752) applies
  only to workflows that CONTAIN that commit. A release cut from a side
  branch runs the workflow frozen at the branch point, so v1.13.2's
  release-event run executed sanity with needs [test, build] and went green
  at 17:14 while the ~3h signing job was still running; until the cut
  procedure cherry-picks workflow-gate commits onto the release branch
  (TASK-683.5), assume a side-branch cut runs the OLD gates. The Build and
  Publish result assertions shipped on main (TASK-683.3, commit f6c232ed):
  a workflow containing that commit fails loudly beside a failed Build or
  Publish, and workflows frozen before it (the side-branch caveat above)
  still lack them. Green sanity always means "the checks sanity runs
  passed", never "every job passed": read the run's job list before
  promoting.

## Play Console manual checklist (per release)

1. What's new: verify the <=500-char texts (or paste them if the upload
   predates a notes fix).
2. Advertising ID declaration (Policy, App content): answer NO. The app ships
   no AD_ID permission by design; the console warning about zeroed IDs is
   expected and correct for a no-tracking app.
3. Native debug symbols warning: advisory; a symbols zip from stripped
   prebuilt sherpa libs has limited value, skip unless native crashes need
   analysis.
4. Promote internal -> production; Google's review approval is the last gate.
