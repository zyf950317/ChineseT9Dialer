# ChineseT9Dialer v18 — Google matcher/scorer consistency fix

Target packages: `com.android.dialer`, `com.google.android.dialer`
Google Dialer baseline: `247.0.1016877637`

## What changed in v18

This revision makes a Google-specific Java change in `GoogleDialerHook.java`.

The v17 Google matcher (`tkx.f`) and the Google result scorer (`aeqm.i`) used two separate candidate-generation paths:

- matcher: `makeT9Variants(...)`
- result scorer: `findT9ScoreMatch(...)`

The latest LSPosed log demonstrates that these paths can disagree for the same query/name. For query `9264`, the matcher accepted `父皇`, but the later scorer rejected it (`NO-CUSTOM-HIT`); the matcher also accepted `王圳`, and the scorer assigned it score `0`. This mismatch can pollute candidate groups and makes matching behavior inconsistent across the search pipeline.

v18 changes the matcher to call the same `findT9ScoreMatch(...)` function used by the result scorer. This makes the matcher decision and ranking decision share one canonical definition for full-pinyin, initials, and mixed matching. The matcher also records the actual name and match type, and stores the query/name mapping for later highlighting.

The Google index extension still uses `makeT9Variants(...)` to add searchable index tokens. The AOSP hook and shared pinyin/polyphonic data logic are otherwise unchanged.

## Evidence from the supplied log

For the Google Dialer `9264` test:

- `tkx.f` was called for both `父皇` and `王圳`.
- The old matcher reported both as custom matches.
- `aeqm.i` later rejected `父皇` and accepted `王圳` with score `0`.
- A `DefaultDirectoryResult` was produced containing `王圳`.

This proves that, in that logged query, `王圳` reached Google's directory-result object. It does **not** prove that every query or every UI list is correct, nor does it prove the visible UI rendered the result as expected.

## Not claimed

- This is not a confirmed fix for every Google Dialer search issue.
- No claim is made that all initial, mixed, polyphonic, backspace, or highlight cases now work.
- This source has not been built or installed in this environment. The environment does not have a verified Android SDK/Gradle build setup.

## Build

Build with the project's existing GitHub Actions workflow or Android Studio. Verify the APK build succeeds before installing it.
