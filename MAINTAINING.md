# Maintaining beeper/ffmpeg-kit

Upstream ffmpeg-kit (arthenica) is retired. This fork builds FFmpeg for Android and iOS from one branch, `main`.

## Why updating FFmpeg is hard here

ffmpeg-kit doesn't just link FFmpeg's libraries. It also compiles its own modified copies of FFmpeg's command-line tools (`fftools/`), so that `ffmpeg` and `ffprobe` commands run in-process with ffmpeg-kit's sessions, cancel support, log redirection and statistics callbacks. Those copies live at:

- `android/ffmpeg-kit-android-lib/src/main/cpp/fftools_*`
- `apple/src/fftools_*`

FFmpeg's libraries and fftools change together, so bumping `scripts/source.sh` to a new FFmpeg version also means updating these copies. Upstream ffmpeg-kit did that by hand, re-diffing thousands of lines per release, and stalled at 6.x.

## The vendor branch

`vendor/fftools` holds **unmodified** FFmpeg `fftools/` sources, one commit per FFmpeg tag, at the same `fftools_*` paths we use. `main` records each of those commits as merged. So for git:

- the merge base of `main` and `vendor/fftools` is the FFmpeg version our copies are currently based on, and
- `git diff vendor/fftools main -- android/ffmpeg-kit-android-lib/src/main/cpp/fftools_* apple/src/fftools_*` is exactly our change set on top of FFmpeg.

Merging a new vendor commit is then a normal three-way merge. Git applies upstream's changes wherever they don't touch our changes, and conflicts only where they do.

Rules for `vendor/fftools`:

- Only pristine upstream files: no ffmpeg-kit changes, no fixes, no renamed includes.
- Paths are flattened: `fftools/<name>` becomes `fftools_<name>`, and files in subdirectories become `fftools_<dir>_<name>`, e.g. `fftools/graph/graphprint.c` becomes `fftools_graph_graphprint.c` and `fftools/resources/graph.css` becomes `fftools_resources_graph.css`.
- One commit per FFmpeg tag. The subject is `Import fftools from FFmpeg <tag>`, and the body names the upstream commit hash.
- Add new upstream files that `ffmpeg` or `ffprobe` need, and delete files upstream removed, in the same commit.
- Never rebase or force-push it. `main` depends on its history.

## How this setup was created

This is recorded so the setup can be checked or reproduced. You don't need it for regular bumps.

1. **The base version.** ffmpeg-kit's fftools copies were last re-based on FFmpeg n6.0 (arthenica/ffmpeg-kit 50b13ca "upgrade ffmpeg to v6.0"). The Android and Apple copies are identical apart from one comment line in `fftools_cmdutils.c`.
2. **The vendor branch.** `vendor/fftools` was created as an orphan branch with one commit: FFmpeg n6.0's `fftools/` files, copied unmodified to `fftools_<name>` under both `android/ffmpeg-kit-android-lib/src/main/cpp/` and `apple/src/`. Only the 21 files ffmpeg-kit has copies of were included.

   ```sh
   git switch --orphan vendor/fftools
   for dir in android/ffmpeg-kit-android-lib/src/main/cpp apple/src; do
     for f in <the 21 fftools_* names>; do cp /tmp/ffmpeg-n6.0/fftools/${f#fftools_} "$dir/$f"; done
   done
   git commit -m "Import fftools from FFmpeg n6.0"
   ```

3. **Recording it as the base.** On `main`, the branch was merged without taking any content:

   ```sh
   git merge -s ours --allow-unrelated-histories vendor/fftools
   ```

   This merge commit changes no files. It only tells git that our copies descend from the n6.0 vendor commit, so later vendor merges have the right merge base.

## Bumping FFmpeg

1. Import the new fftools on the vendor branch. `<tag>` is the FFmpeg tag, e.g. `n8.1.3`:

   ```sh
   git clone --branch <tag> --depth 1 https://git.ffmpeg.org/ffmpeg.git /tmp/ffmpeg
   git switch vendor/fftools
   for dir in android/ffmpeg-kit-android-lib/src/main/cpp apple/src; do
     for f in "$dir"/fftools_*; do
       name=$(basename "$f" | sed 's/^fftools_//')
       src=/tmp/ffmpeg/fftools/$name
       [ -f "$src" ] || src=/tmp/ffmpeg/fftools/$(echo "$name" | sed 's|_|/|')  # graph_x.c -> graph/x.c
       if [ -f "$src" ]; then cp "$src" "$f"; else git rm -q "$f"; fi
     done
     # then copy in any new upstream files the build needs, flattened as described above
   done
   git commit -m "Import fftools from FFmpeg <tag>" -m "Upstream: https://git.ffmpeg.org/ffmpeg.git <tag> (<commit>)"
   ```

2. Merge it into a branch off `main` and resolve the conflicts:

   ```sh
   git switch -c <your-branch> main
   git merge -X no-renames vendor/fftools
   ```

   `-X no-renames` stops git from pairing a removed file with a similar new one. Conflicts are places where upstream changed code that ffmpeg-kit also changed. Keep upstream's new logic and re-apply our change to it. New upstream files may also need our changes, such as the `fftools_` include names (`#include "graph/graphprint.h"` and `#include "fftools/ffmpeg.h"` become `#include "fftools_graph_graphprint.h"` and `#include "fftools_ffmpeg.h"`) and the hooks into ffmpeg-kit's session state. Each modified file lists our changes in its header comment. Resolve the Android copies, then copy them to `apple/src/`, keeping the `FFmpegKitConfig.m` comment line in `fftools_cmdutils.c`.

3. Bump `SOURCE_ID` for `ffmpeg` in `scripts/source.sh` to the same tag.

4. Check the component allowlists in `scripts/android/ffmpeg.sh` and `scripts/apple/ffmpeg.sh` against the new version. Components get renamed or removed, and configure only warns about names it doesn't recognize. Make sure `build.log` doesn't contain `did not match anything` or `not all dependencies are satisfied`.

   `scripts/android/ffmpeg.sh` also changes FFmpeg's sources and install tree, so check those parts against the new version too:

   - `tools/protocols/libavformat_file.patch` must still apply to `libavformat/file.c` (`git apply --check` in a clean checkout of the tag). Refresh its context when it doesn't.
   - The headers copied under `MANUALLY ADD REQUIRED HEADERS` (in both `ffmpeg.sh` scripts) must still exist, and new internal headers that the fftools or `ffmpegkit.c` include need to be added. A missing source file is skipped without an error, and a missing header only shows up when `ndk-build` compiles the fftools.

5. Add any new `fftools_*.c` files to `android/jni/Android.mk` and the Apple build.

6. Build both platforms and compare them against the previous release with the same command set before publishing.

For a point release (e.g. 8.1.3 to 8.1.4), steps 2, 4 and 5 are usually empty or trivial.

## Automated bumps

The `upstream bump` workflow (`.github/workflows/upstream-bump.yml`, logic in `.github/upstream-bump/`) follows the FFmpeg line that `scripts/source.sh` ships on `main`. In the first week of a month it opens a bump PR for a newer point release of that line. A new major or minor line only prints a notice.

- The fftools import goes on the bump branch, not on `vendor/fftools`. The PR is titled `[merge only, never squash/rebase]` because the import commit has to stay in `main`'s history: after the merge, the next run fast-forwards `vendor/fftools` to that commit. A squash or rebase gives it a new hash, the sync refuses it, and the next bump merges against the wrong base.
- The import is refused if its tag isn't strictly newer than `main`'s version and than the newest `Import fftools from FFmpeg <tag>` commit on `vendor/fftools`.
- The build job diffs the defined `b`/`B`/`d`/`D` symbols of `libffmpegkit.so` against the previous release's AAR and fails, leaving the PR a draft, when a new one appears. Add each new global to the matching cleanup function, or note why it needs none, then mark the PR ready by hand.
- After the PR is merged, the next scheduled run tags the merge commit, publishes the AAR and opens the bump PR in beeper/beeper. A bump that needs manual conflict resolution fails the run and follows the procedure above.

## Threading

The fftools copies use FFmpeg's plain globals, as upstream does. ffmpeg and ffprobe share some of them (cmdutils options, the `-report` file, the log callback), so `ffmpegkit.c` (`FFmpegKitConfig.m` on Apple platforms) runs one FFmpeg or FFprobe execution at a time behind a single process-wide lock. Other sessions wait for the lock; a session cancelled while waiting returns 255 without running. Before each run, `ffmpeg_var_cleanup()`, `ffmpeg_opt_var_cleanup()` and `ffprobe_var_cleanup()` reset every mutable global to its initial value. When a bump adds a global, add it there too. To list candidates, compile the fftools objects and check `nm` for `b`/`d` symbols.

Because sessions wait for the lock, many can be pending at once. Log and statistics callbacks find their session through the session history, so `deleteExpiredSessions()` never evicts a running session or one with messages still in transit, and `startRunning()` re-adds a session that was evicted while it waited. The history can exceed `sessionHistorySize` by the number of sessions running at the same time.

FFmpeg 8 runs each demuxer, decoder, filter graph, encoder and muxer on its own scheduler thread. `fftools_ffmpeg_sched.c` copies the starting thread's `globalSessionId` into those threads, so their logs and statistics reach the right session. Threads created inside the FFmpeg libraries (for example codec frame threads) still log with session id 0, as they did on 6.0.

On Apple platforms, executions therefore still run one at a time. A waiting execution blocks its calling thread, so Apple callers must not wait on threads that the running execution needs. Swift's cooperative pool has one thread per core: when all of them wait for the lock, the running execution's VideoToolbox session stalls and no execution finishes. Run executions on threads of their own. Async executions wait in one serial dispatch queue, so queued ones hold no thread. `FFmpegKit.cancel(id)` and `FFmpegKit.cancel()` also end executions that are still queued or waiting for the lock with 255 without running them, as the Android pool does. `cancel(id)` remembers the cancelled id per session map slot, and `cancel()` bumps a generation that async executions capture when they are queued. On Android, each execution runs in a worker process instead, so executions run in parallel, and libav\* process globals and native crashes stay inside one worker:

- `FFmpegKitWorker` is a bound service that loads the native libraries and runs executions. The library manifest declares one subclass per worker process, `:ffmpeg0` to `:ffmpeg7`.
- `FFmpegKitWorkers` is the pool in each calling process, which never loads the native libraries. Every process of the app that uses FFmpegKit calls `FFmpegKitConfig.init(Context)` once. Sync and async executions wait in one FIFO queue in the pool and are marked RUNNING from the moment they are queued, so the session history keeps them and `FFmpegKit.cancel(id)` always finds them. One dispatcher thread per worker takes the next execution and makes the blocking binder call, so a calling process runs at most one of its executions per worker, and queued async executions hold no thread. `FFmpegKit.cancel(id)` and `FFmpegKit.cancel()` remove queued executions from the queue and end them with 255 right away. `cancel(id)` also marks the session, so a session cancelled before its execution reaches a worker returns 255 without running. A worker asks the calling process for that mark after it registered the native session, and cancels it natively from then on.
- The pool size is the number of workers a calling process uses: `init(Context, maxWorkers)` takes 1 to 8, and `init(Context)` uses half the available processors within that range. Workers beyond it never start. To raise the maximum of 8, add manifest entries together with the matching `FFmpegKitWorker.ProcessN` classes and `FFmpegKitWorkers.SERVICES` entries.
- The fixed set of indexed services mirrors Chromium's `SandboxedProcessServiceN`/`PrivilegedProcessServiceN` pattern, since Android can only start processes that the manifest declares.
- Workers are shared by all processes of the app, so a worker also queues executions of different calling processes. The native lock never waits inside a worker.
- The calling process keeps the process-wide settings (redirection, log level, environment variables, ignored signals) and sends them with each execution. Environment variables and ignored signals stay set in a worker once an execution has applied them.
- Logs, statistics and SAF opens go back to the calling process through the `IFFmpegKitExecution` binder of the execution. A worker returns only after the native callback thread has passed on all messages of the execution, so a session has all of its logs and statistics when it completes. The worker waits for that at most 5 s. Each message carries the native epoch of the execution that was running when it was added, and the worker forwards it only to the execution with that epoch. Messages left over after the timeout are dropped instead of reaching the next execution, which may belong to another calling process with the same session id. Since a worker runs one execution at a time, logs of FFmpeg library threads (session id 0) belong to the running session.
- Log and statistics callbacks run on binder threads of the calling process. Callbacks of executions in different workers can run at the same time. Each complete callback of an async execution runs on its own thread from a cached pool, so a slow callback delays neither the next execution nor other complete callbacks, and callbacks may run sync executions or wait for each other.
- If a worker dies during an execution, the session fails with `ReturnCode.WORKER_DIED` and a fail stack trace that names the worker process. The pool unbinds the dead worker, and the next execution starts a new one.
- Workers start on first use. The pool unbinds a worker after 60 s without use, and the worker process then exits.
- Before API level 29, service connections are reported on the main thread, so blocking calls (sync executions and the version getters) throw on the main thread.

## Attribution

Git authorship names whoever actually made the commit. When code from ffmpeg-kit or FFmpeg is carried over or reworked, keep the existing copyright headers and say where it came from in the commit body, e.g. "Ports ffmpeg-kit's cancel hook from arthenica/ffmpeg-kit `fftools_ffmpeg.c` @ <commit>". Don't add `Co-authored-by` for people who didn't write the commit.

## Not covered by the vendor branch

- Library pins other than FFmpeg (dav1d, libvpx, ...) live only in `scripts/source.sh`. Bump them there.

## Releases

- Android, from CI: run `./release-android.sh <version>`, e.g. `./release-android.sh 8.1-2`, on a clean checkout of the commit to release, then run the push command it prints, which pushes the branch and the tag together or neither. The script sets `version` in `tools/android/build.gradle` (which `android.sh` copies over `android/ffmpeg-kit-android-lib/build.gradle` before every build) and in that tracked copy, sets `FFMPEG_KIT_VERSION` to the part before the `-`, commits them and creates the `android-<version>` tag. The `android release` workflow builds the AAR with the pinned NDK, checks the 16 KB alignment, publishes `com.beeper:ffmpeg-kit:<version>` and creates a GitHub release with the AAR attached. It refuses a tag that doesn't match `version`. Pull requests that touch the Android build run the same workflow without publishing, and the AAR is attached to the run.
- Android, locally: `./build-android.sh --release` publishes `com.beeper:ffmpeg-kit` to this repository's GitHub Packages registry. Build with NDK `28.1.13356709` (r28b, `sdkmanager "ndk;28.1.13356709"`) and a classic PAT with `write:packages`. `build-android.sh` refuses to release with any other NDK. An app ships only one `libc++_shared.so` from all its dependencies, so keep this NDK in line with the NDK of the app that uses the AAR. The version is pinned in `NDK_VERSION` in `build-android.sh`, `ndkVersion` in `tools/android/build.gradle`, `tools/android/build.lts.gradle` and `android/ffmpeg-kit-android-lib/build.gradle`. Before publishing, check with `llvm-readelf -lW` that every `.so` in the AAR, `libc++_shared.so` included, has 16 KB (`0x4000`) LOAD alignment on arm64-v8a and x86_64.
- Android, for testing in an app: `./build-android.sh --local` publishes the build to the local Maven repository (`~/.m2`). Unlike a raw AAR file dependency, this keeps the POM, so any transitive dependencies come along. Any NDK works. The app has to resolve `com.beeper:ffmpeg-kit` from `mavenLocal()`.
- iOS, from CI: run `./release-ios.sh <version>`, e.g. `./release-ios.sh 9.1.1`, on a clean checkout of the commit to release, then run the push command it prints. The version is `<ffmpeg-kit version>.<n>`, the same numbers as the Android `<ffmpeg-kit version>-<n>`, because the app's `Package.swift` and the release workflow's tag filter take plain `x.y.z` tags. The script sets `FFmpegKitVersion` in `apple/src/FFmpegKitConfig.m` to the first two parts, commits it and creates the tag. The `ios release` workflow builds the xcframeworks with `./build.sh` and attaches the eight zips and `checksums.txt` to a GitHub release. Bump `ffmpegRelease` and the checksums in the app's `ios/Packages/AppRoot/Package.swift` only after the release is published.
