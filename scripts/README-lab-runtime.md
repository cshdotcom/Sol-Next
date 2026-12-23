# Android ARM64 Lab components

This build uses the Lab package ID `ai.sol.next.coretest` and a configuration split named `config.solruntime`. Both APKs must carry the same version code and signing certificate. Keep the same Lab keystore when upgrading. Never commit signing material.

## Build order

1. Run `scripts/fetch_android_components.sh` and `scripts/fetch_termux_toolchain.sh "$HOME/.cache/sol-termux" arm64-v8a` at the repository root, or use an existing verified cache. Set `ANDROID_HOME` and install SDK 36 and build tools 36.0.0.
2. Build the runtime once. Keep that exact signed file. Repacking it may change its digest.
3. Set `RUNTIME_URL` to the HTTPS asset URL for this tag. The GitHub route uses the account linked inside the app and requires read access to the release. No credentials belong in the URL.

```sh
mkdir -p build/lab
runtime="$PWD/build/lab/SolRuntime-1047-arm64.apk"
scripts/build-lab-runtime.sh "$runtime" 1047
digest=$(shasum -a 256 "$runtime" | cut -d' ' -f1)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :sol-core:test \
  -PsolLab=true -PsolLite=true -PsolRouterApiUrl= \
  -PsolOcrDir=.gradle/sol-components/ocr \
  -PsolRuntimeSha="$digest" -PsolRuntimeUrl="$RUNTIME_URL"
```

`-PsolCompressDex=false` keeps DEX files uncompressed for startup comparisons. Publish only the base matching the intended configuration. A release must include the exact runtime file pinned above.

## Device checks

Install the base first. Link an authorized GitHub account on unmetered Wi-Fi. Check that automatic transfer pauses while the app is stopped, then resumes and verifies the download. Test the alternative file picker separately using the original signed component. Let Android confirm the install. The split cannot be installed by itself.

On a dedicated signed-out Lab emulator, run the instrumentation probes individually. The `nativeBridge` probe exercises the real CLI and phone context tool. The `nativeScreen` probe also needs the test display helper and checks for Settings on a background display. Both use a synthetic loopback model. The offline `center` UI probe needs exclusive access to Android UI automation, so run it before connecting the helper. Keep real account testing, OEM performance and commercial app completion rates separate from these checks.

The optional `timedFeed` probe starts an active six-card session, then submits a separate three-card request through the session steering interface. It requires two local, resizable, single-task fixture apps named 行程样例 (`dev.solqa.tripfixture`) and 晴朗样例 (`dev.solqa.cardfixture`). Each should show a distinct lower caption, an author and a right-hand rail with 评论, 分享 and 收藏. Advance only on an upward touch sequence and log each card number and display ID with monotonic timestamps. Expect one card from the first fixture, followed by cards 1, 2 and 3 from the second on the same virtual display, with at least three seconds per new card. Do not send gestures from ADB.

The separate `nativeTimedFeed` probe needs the second fixture and the version-matched runtime. The loopback model asks only to open the app. Verify that the CLI executes the complete timed request once and returns a verified tool result. The original `nativeScreen` check still targets Settings.

The `serial` probe uses the English Android Settings and Clock apps plus the two fixtures above. It submits commands through the regular session, prepares the Alarm tab and requests Settings followed by Timer. The reply must confirm a click and show a zeroed timer. A separate three-leg request checks both fixture authors and returns to the first app. An intentionally absent label must leave the first app in front with the task unverified.

The `nativeSerial` probe uses the embedded CLI with a loopback provider. The provider proposes only the first launch, opts out of waiting and then requests the launch again. Check both authors in the first tool result, a duplicate rejection on the next call, one kernel invocation and the second app still in front. These probes do not require a cloud account or user credentials.
