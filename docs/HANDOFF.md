# PAudio — Handoff note

> Written by the orchestrating Claude session at the end of session 4 (M9a review round 3 finished, independently
> reviewed and fixed). Read this first, then `SPEC.md` (source of truth), `docs/DECISIONS.md` (decisions that
> override the spec where upstream code or measurement disagrees) and `docs/PROGRESS.md` (per-milestone details).
> Branch: `ccr-06cc333a-z08xa0` (session 3 worked on `ccr-3fc57dcb-jfyrv1`; this branch continues from its tip).
> Everything listed as merged is pushed.

## 1. Where things stand

Every milestone M0–M13 has code merged, and every review finding from sessions 2–4 is fixed or explicitly deferred
(§1.3). What remains is the on-device checklist (`docs/HARDWARE_TEST.md`) and optional polish (§3).

| Milestone | State | Reviews |
|---|---|---|
| M0–M8b, M9b–M11, M13 | ✅ merged (sessions 1–2) | see `docs/PROGRESS.md` |
| M9a Hearing-test flow | ✅ merged; session-2 findings (DECISIONS §27), round 2 (§27.1) and round 3 (§27.2) fixed | round 1 approved; round 2 requested changes (no MUST-FIX); round 3: **approve, no MUST-FIX**, its 2 SHOULD-FIXes and NITs fixed (§1.2) |
| M12 Hardening | ✅ merged; reviewed in session 3: approve, no MUST-FIX. Both SHOULD-FIXes fixed (logging guard §29, trap 5 pinned §27) | ✅ |
| Session-3 polish | ✅ merged (§28): deferred volume restore, Results redo profileId, `:data` transactions, `:app` tests, Samsung mono, `gen_all.py --check` | reviewed by the orchestrator (one hearing-safety fix sent back and fixed) |
| Preference re-entry bug (user-reported) | ✅ merged (§24.1): re-entry opens on fine-tune, "Redo the A/B test", settings-only save | reviewed by the orchestrator |

### 1.1 State at handoff
- **APK:** the last APK the user received was built in session 3 from `1810781` (before round 3). To rebuild, run
  `./gradlew :app:assembleDebug`; the output is `app/build/outputs/apk/debug/app-debug.apk`.
- Verified in session 4 on the round-3 tree: `:feature:hearingtest:check` (with lint) and `:audio:tone:check`
  (164 tests), `verifyNoSensitiveLogging`, `:app:verifyPermissions`, `:app:assembleDebug`, and
  `verifyFeatureBoundaries` alone. The trap table (DECISIONS §26.3) still reads **19 pinned, 1 device-only (#13),
  0 gaps**.
- **What changed for users in session 4** (hearing test):
  - A test can no longer get stuck "still closing" for good after an Exit at the wrong moment.
  - In Quick, nothing on screen changes when a tone starts, also right after Continue or Redo.
  - TalkBack says "Heard" again when you give the same answer twice, without speaking later than before.
  - A haptic that arrives too late (busy phone) is dropped instead of landing on the next tone.
  - Back while a failed save is being retried asks "Leave without saving?".
  - Rotate then screen-off, or Home right after Start: the test pauses / does not start in the background.

### 1.2 M9a review round 3 (session 4)
Session 3 stopped part-way through round 3 and left a partial patch; session 4 applied it, finished every item with a
test, and revert-probed each test (DECISIONS §27.2). Two first-attempt tests were vacuous (passed with the fix
reverted): the gate-lock test (the real leak is a cross-thread cancel; now reproduced with an injectable gate
`Mutex`) and the RetrySaving test (could hang instead of fail); both were rewritten and re-probed.

Independent Opus review of `57c1d5f`: **approve, no MUST-FIX**; 119 module tests passed; its own probes confirmed the
gate-lock, Quick-onset and stale-signal tests fail when their fix is reverted. Its findings, all fixed in the
follow-up commit:
- SHOULD-FIX: the first TalkBack fix (a 150 ms blank) pushed speech into the next tone on short gaps (~3 % → ~19 % of
  trials). Replaced by two live-region slots that take turns (no added delay).
- SHOULD-FIX (pre-existing): Home during Start's page checks let the session start in the background. The ViewModel
  now remembers the stop and does not start.
- NITs: Redo shows 1 kHz, not the discarded run's frequency; one assertion that proved nothing made meaningful; the
  remaining stale-check race documented in code; the Continue flash accepted (not onset-locked).

Verify commands: `:feature:hearingtest:check :audio:tone:check`, `verifyNoSensitiveLogging`, the permissions guard,
`:app:assembleDebug`, then `verifyFeatureBoundaries` alone.

### 1.3 Known gaps and deferred items (lower priority)
- **Hearing test:**
  - **Process death mid-test:** if the process dies, the calibrated volume is left as is (the original index is not
    persisted).
  - **Channel check:** checks both ears, where the spec asks for one random ear (§23).
  - **Quick duration:** simulates at 7.3–8.2 min against the spec's ≤ 6 (unreachable, §18).
  - **Thorough pulse period:** about 425 ms plus the writer lead, not sample-accurate (optional; §27.1).
  - **Live headset check:** it reads the device StateFlow, so a late `AudioDeviceCallback` can still race it.
  - **First-test calibration cache:** the first test's calibration is cached with listener = null, so a retest
    within 30 min recalibrates (harmless).
- **Volume restore (§28.1):** the deferred restore is in memory only. It identifies a device by its type, so two
  USB headsets look the same.
- **Preference:**
  - The Home and Profile entry labels still read "Preference test" after one exists ("Fine-tune your sound" would
    need per-profile state plumbed into `:feature:home` and `:feature:profiles`).
  - The M11 Compose test does not run the real ViewModel.
- **Guards:**
  - `verifyNoSensitiveLogging` scans `src/main` only (not `src/debug`, `src/release` or tests).
  - `verifyFeatureBoundaries` matches text only: a wildcard import plus a module-wide `-opt-in` would get past it
    (trap 19).
- **R8:** `proguard-rules.pro` keeps more than needed. It disables enum unboxing for all app enums and has broad
  Hilt keeps. This is not a correctness issue; only trim it with a device test of a minified build.
- **M7a:** `acquire()` waits up to 250 ms (`ACQUIRE_WAIT_MS`) for an in-flight create.
- **Verified this session, no action needed:** `LICENSE` is byte-identical to gnu.org's GPL-3.0 text; `<queries>`
  holds only MAIN/LAUNCHER (for app labels in the notification) and there is no `QUERY_ALL_PACKAGES`.

## 2. Key decisions a successor must know (details in DECISIONS.md)

- **DynamicsProcessing EQ is a brick-wall FFT staircase**:
  - `VARIANT_FAVOR_FREQUENCY_RESOLUTION`, 16 ms frame, **87 bin-aligned bands** (`DpBandLayout.of`).
  - Fallback ladder MAIN → FB51 → SPEC40.
  - Always plan through `core:dsp` `DpEqPlanner`; never hand-build cutoffs. Channel 0 = left. Priority 100.
- **A new DP controller inherits the previous controller's enabled flag.** AOSP passes it on at creation, at control
  regain and when the controlling handle is released. So the engine:
  - creates disabled, and enables only under `portLock` at install;
  - never creates while a bypass token is held;
  - calls `disableAndRelease` before every release (§19).
- **P0 bypass contract**: `BypassController`/`BypassToken` (ref-counted).
  - **Hearing test:** one `HEARING_TEST` token from before `ToneOutput.open` until after cleanup.
    - Cleanup order: tone close → volume restore → focus abandon → token close (§23).
    - A process-wide `SessionGate` (5 s timeout) means a new session waits for the old one's cleanup (§27).
    - Late resumes are refused once `resumeClosed` is set (§27.1).
  - **Results/Preference:** the A/B audio exists only while the screen is STARTED (`LifecycleStartEffect`). The VM
    takes its token before creating the player and releases it on every exit, including a load failure (§21, §24).
- **Stimulus timing (trap 20):**
  - **Pulse/gap buffers:** the Thorough loop plays each pulse and its gap as separate buffers, and
    `StreamEngine.playing` excludes explicit silence.
  - **Signals:** the session exposes `pulseAudible`/`isStimulusAudibleNow()`, and haptics and announcements fire
    only in silence.
  - **Answer arming:** answers are armed 200 ms after the stimulus reaches the playback head (§27, §27.1).
- **Quick test shows no timing cue** (the hear button and wave are steady); calibration and Thorough pulse (§27.1).
- **Quick-test targets in SPEC §7.2/§9 are unreachable**; targets relaxed in §18. UI copy "Quick ≈ 6–8 min".
- **WHO grade almost always reads "Normal"** under the model (§17).
  - Copy: use "estimated/approximate/may/consider".
  - Never say "diagnose", "detected hearing loss" or "your hearing is damaged".
  - Censored points read "beyond test range".
- **Loudness matching** (`AbGainPlanner`):
  - shared preamp `P_common = max(-15, -max(0,maxG) - 0.5)`;
  - per option `inputGain = P_common − ΔL(G)`;
  - the real mixer rate (`outputSampleRate()`).
- **Transactions**: `:data` exposes `DataTransactions.withTransaction { }` (§28.3). The hearing-test save and the
  preference save each use one transaction inside `NonCancellable`.
- **Volume lock** (§28.1): if the output device at release differs from the start device, nothing is written. The
  restore is deferred until the start device returns, and is skipped if the index was lowered externally.
- **Preference re-entry** (§24.1): a profile with a saved preference test opens on FINE_TUNE. A fine-tune-only save
  writes settings only (`saveSettings`), never a `PreferenceTest` row.
- **Routes**:
  - `HearingTestRoute(profileId: Long? = null)` (null = profile created at save time);
  - `ResultsRoute(testId)`, whose "Test again" passes the test's profileId;
  - `PreferenceRoute(profileId: Long? = null)` (null = active profile);
  - `HealthRoute(profileId?, testId?)`, `ProfilesRoute(createForCurrent)`, `ProfileDetailRoute(id)`.
- **Gradle guards**, all wired into root `check`:
  - `verifyPermissions`: a deny and allow list on the merged release manifest.
  - `verifyFeatureBoundaries`: Expressive/MaterialShapes APIs only in `:designsystem`. **Run it alone.**
  - `verifyPureKotlin`: for `:core:*`.
  - `verifyNoSensitiveLogging` (§29): an **allow list**. Log/print arguments after the tag may only be:
    - string literals whose templates are limited to `javaClass.simpleName`, `::class.simpleName` or
      `<chain>.UPPER_CASE.name`;
    - numeric, char or boolean literals.

    Anything else, including any throwable and `printStackTrace`, fails. There is no suppression. The scanner lives
    in `build-logic/convention/src/main/kotlin/LoggingScanner.kt` with 82 unit tests, run in CI by
    `./gradlew -p build-logic test`. It runs only in the root `check`, so run it after module checks.
- **Release build** (M12):
  - `:app:assembleRelease` runs R8 with resource shrinking; the keep rules are in `app/proguard-rules.pro`.
  - The session-3 review checked the minified dex: all routes, serializers, `PAudioDatabase_Impl` and the Hilt VM
    keys survive.
  - The APK is unsigned unless `-Ppaudio.signReleaseWithDebugKey=true` or `PAUDIO_SIGN_RELEASE_WITH_DEBUG_KEY=1` is
    set.
- **Golden vectors**: `python3 tools/golden/gen_all.py --check` regenerates into a temp dir and diffs the committed
  vectors with float tolerance; it exits 1 on any mismatch (`docs/VECTORS.md`).
- **License**: GPL-3.0-or-later (SPEC §10). The NIN demo clips are CC BY-NC-SA 3.0 US, so never monetize while they
  ship.

## 3. Remaining work (in order)

1. Run the whole `docs/HARDWARE_TEST.md` checklist on a phone and fill in `docs/PLAYER_COMPAT.md`. Session-3 items
   cover Bluetooth haptic latency, the Quick no-cue screen, re-tap, abort while unplugged, Samsung mono and preference
   re-entry; session 4 added TalkBack's repeated acknowledgement, rotation then screen-off, and Back during a save
   retry.
2. Optional polish from §1.3:
   - the "Fine-tune your sound" entry label;
   - a sample-accurate Thorough period.

## 4. Orchestration recipe (how this was built)

- **Roles.** One orchestrator session works like this:
  1. Pins shared contracts.
  2. Spawns implementers in isolated git worktrees: Sonnet for contained work; Opus for P0/concurrency-critical
     work such as the hearing-test session.
  3. Spawns independent read-only reviewers: **Opus** for correctness-critical work (dsp, audiometry, effect/P0,
     service, hearing-test flow, hardening); otherwise the orchestrator reviews the diff itself.
  4. Relays findings to the *same* implementer via `SendMessage`, so its context survives.
  5. Merges with `git merge --no-ff worktree-agent-<id>`, runs the checks on the merged tree, and pushes.
- **Prompts** are self-contained:
  - spec sections, exact directory scope, the verify command;
  - a reserved DECISIONS section number;
  - the commit trailers;
  - "report spec contradictions, don't silently fix them".

  Ask reviewers explicitly for real-thread interleavings, inherited platform state, token leaks on error paths, and
  "would this test fail if the fix were reverted?" (have them probe it). Every P0 bug and every vacuous test so far
  was found that way.
- **Session-3 lessons:**
  - **Worktree base:** an agent worktree can start at a very old commit. Tell every agent to
    `git reset --hard <branch>` first and to verify its base.
  - **SDK:** AGP may auto-install `build-tools;36.0.0` into the shared SDK. A half-extracted copy breaks every
    build; check its file count before you blame code.
  - **Memory:** the container OOM-killed a Gradle process with three builds running. Keep `--max-workers=1` per
    agent, at most about 3 concurrent agents, and never two builds in one worktree.
  - **Worker restart:** a worker restart kills running agents. Their transcripts survive, so resume each with
    `SendMessage` and tell it to inspect its uncommitted diff first.
  - **Cached checks:** a merged tree whose `check` comes back in under a minute is Gradle's build cache reusing
    worktree results with identical inputs. That is valid, but force `--rerun` when you need real test counts.
- **Session-4 lessons:**
  - **Never `./gradlew --stop` while an agent builds:** daemons are shared per user, so it kills the agent's build too.
  - **Script the revert probes** (revert one fix, run only its tests, expect FAIL, restore): two of ten first-attempt
    tests were vacuous, and a reverted fix can also make a test *hang* (a `NonCancellable` wait behind a failed
    assertion); open such gates before asserting.
  - **Reviewer in a worktree at a local commit:** commit locally first, then spawn the reviewer with worktree isolation;
    both can build in parallel (`--max-workers=1` for the reviewer).
- **Parallelism.** Parallel agents get disjoint directories. `docs/PROGRESS.md` and `DECISIONS.md` are append-only,
  so merge conflicts there are "keep both sides"; check the section numbering afterwards.

## 5. Environment setup for a fresh container

```bash
mkdir -p /opt/android-sdk/cmdline-tools && cd /tmp
curl -sSfo clt.zip https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip
unzip -q clt.zip -d /opt/android-sdk/cmdline-tools && mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest
yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses   # sdkmanager now delegates to the new Android CLI; still works
/opt/android-sdk/cmdline-tools/latest/bin/sdkmanager "platforms;android-37.1" "build-tools;37.0.0" "platform-tools"
echo "sdk.dir=/opt/android-sdk" > local.properties   # also in every worktree
pip install numpy scipy                               # golden oracles
./gradlew --max-workers=2 check assembleDebug
./gradlew --max-workers=2 verifyFeatureBoundaries     # alone
./gradlew -p build-logic test                         # logging-scanner tests
python3 tools/golden/gen_all.py --check               # golden vectors match
```
Maven Central intermittently returns 429 behind the proxy: retry. In session 4 it refused one large Robolectric jar
(`nativeruntime-dist-compat`) on every retry; a container-local init script (not in the repo) fixed it by resolving
through Google's mirror of Maven Central first:
```bash
mkdir -p ~/.gradle/init.d && cat > ~/.gradle/init.d/central-mirror.init.gradle.kts <<'EOF'
beforeSettings {
    dependencyResolutionManagement.repositories.maven("https://maven-central.storage-download.googleapis.com/maven2/")
}
EOF
```
Do not add a `pluginManagement` repository the same way: declaring one drops the implicit Gradle Plugin Portal that
`build-logic` relies on (`kotlin-dsl` then fails to resolve).
