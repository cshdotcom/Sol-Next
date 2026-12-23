---
name: android-cli
description: Develop, build and test Android projects in the current Codex Go workspace. Use for Android CLI and SDK setup checks, Kotlin or Compose changes, Gradle failures, APK packaging and app acceptance tests. Route everyday operation of an installed app directly to sol-android-phone.
license: Apache-2.0
---

# Android development on Codex Go

## Choose the available toolchain

Use `sol_termux_status` to check the handset runtime. With `sol_termux_exec` in the requested project directory, inspect the build files and wrapper. Use `command -v` for each needed command such as `java`, `gradle` and `android`. Check the SDK location from the project or Android environment and whether the required platform and build tools run on this host. Keep credentials and local configuration out of the output.

The handset may have no Android SDK, adb, emulator, Android Studio or desktop bridge. An ARM64 label alone does not establish compatibility with Android. If `android` runs, use its local help to select supported project, SDK, documentation and diagnostic operations. For a new project choose an empty workspace directory. Avoid desktop bootstrap scripts on a phone.

## Build and diagnose

Use the project's documented build path. Prefer its Gradle wrapper and actual module and variant. For a conventional debug app, run targeted tests such as `./gradlew :app:testDebugUnitTest` and build with `./gradlew :app:assembleDebug`. On a constrained phone keep builds sequential and use `--max-workers=1` when memory is tight. Resolve the first failing task and rerun that check before a broader build.

When tools are missing, continue with the source, tests and checks that work locally. For an existing Flash Mini-App the studio's Install APK action can export an Android Gradle project ZIP offline. With an online desktop bridge the same action can transfer source and request installation. Use that path only for an authorized destination and requested deployment. Preserve the project, signing identity and installed user data.

## Verify on the phone

For a UI journey in an installed app, inspect available screens with `sol_task_bridge`. Give `sol_vscreen_exec` one complete goal with the target app, normal entry point, expected visible outcomes and stopping point. Use a unique `request_id` and omit `screen` for automatic allocation. Keep dependent steps together. For multi-step checks, optional `checkpoints` are 2–8 short, ordered clauses copied verbatim from the goal.

Inspect or wait using the same request ID after a timeout. Never replay uncertain actions or substitute shell input for the user's workflow. Respect protected screens, user stops and permission prompts. Count a journey as passed only when the receipt has `verified=true` and covers the expected outcomes.

Report the exact checks completed. Distinguish an exported project, an accepted build request, a verified APK, an installation and a successful on-device journey. For an APK include its path and checksum, and verify package, version and signing when the tools are available.
