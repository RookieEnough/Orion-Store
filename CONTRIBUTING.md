# Contributing to Orion Store

Thanks for helping! Orion is a native Kotlin / Jetpack Compose Android app, with the catalog living in [Orion-Data](https://github.com/RookieEnough/Orion-Data). Pick the right repo:

- **Client bugs and features** (UI, downloads, installs, settings) → this repo
- **Catalog listings, apps.json, data-plane scripts** → [Orion-Data](https://github.com/RookieEnough/Orion-Data)

## Build

```bash
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:testDebugUnitTest      # LogicTest and friends
./gradlew :app:testDebugUnitTest --tests "com.orion.store.LogicTest"
```

Optional screenshot tests (dev only, needs network):

```bash
./gradlew :app:testDebugUnitTest --tests "*ShotsTest*" -Pshots=all
```

## Pull requests

1. Fork, then branch from `main`.
2. Keep the change small. One bug or one feature per PR.
3. Follow the existing PR shape:

   ```
   ## <Area>: <what it does>

   Fixes #<issue>

   ### Problem
   <what is wrong, with a repro if you have one>

   ### Change
   <files and what moved>

   ### Testing
   <tests run, or "not built on a device — please review">
   ```

4. Don't include screenshots of other people's private data. Blur tokens and emails.
5. New user-facing strings go in `app/src/main/res/values/strings.xml` only. Other languages arrive through Crowdin.
6. No AI co-author trailers in commit messages. Lines like `Co-Authored-By: Claude <noreply@anthropic.com>` (and the Copilot, Cursor, Codex equivalents) make GitHub list the AI tool as a repository contributor, so PRs carrying them fail the PR check. Using AI tools to write the code is fine, just drop the trailer: in Claude Code set `attribution.commit` to an empty string in `settings.json`, or amend the commit message before pushing.

7. No vendor provider presets. Do not open a PR that adds your own company's AI gateway, API service, or similar commercial service as a preset provider in Orion AI, or anywhere else in the app. Preset placement is not advertising space, and these PRs are closed without review. Anyone can already use an OpenAI-compatible service through the Custom provider option. If you think a provider genuinely belongs in Orion, open an issue first and let the maintainer decide.

## Issues

Use the issue templates. For crashes, include Android version, device, and Orion version (About → version). For catalog requests (missing apps, wrong versions), open them on Orion-Data.

## License

By contributing you agree that your work is licensed under the repository's [GPL-3.0](LICENSE).
