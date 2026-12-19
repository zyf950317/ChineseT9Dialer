# ChineseT9Dialer v20 — AOSP SmartDialPrefix rules for Google Dialer

Target packages: `com.android.dialer`, `com.google.android.dialer`  
Google Dialer baseline: `247.0.1016877637`

## What changed in v20

This revision changes only the Google-specific `GoogleDialerHook.java` matching/index logic. It ports the token-prefix generation rules used by AOSP `SmartDialPrefix.generateNamePrefixes()` into the Google branch.

AOSP's name-prefix rules are not simply "full pinyin, initials, and every arbitrary mixed combination":

1. Split the indexed name into dialpad tokens.
2. Add continuous full-token suffixes, starting with the last token and extending toward the beginning.
3. Add initial-plus-suffix combinations, with initials limited to the first two and last two tokens.
4. Store these prefixes so a query can match the beginning of any generated token.

The Google branch now uses this same prefix-generation helper in both places that previously had separate logic:

- `makeT9Variants(...)`, which extends Google's name index (`aeqm.j`);
- `findT9ScoreMatch(...)`, which is used by the matcher (`tkx.f`) and scorer (`aeqm.i`).

The compact initials variant from the shared pinyin generator is retained as a separate searchable term. Polyphonic readings continue to be supplied by the shared pinyin/polyphonic generator; the AOSP prefix rules are applied to each spaced reading.

This specifically adds AOSP-style later-token matching (for example, the standalone `zhen` T9 token `9436` for `王圳`) and the AOSP initial-plus-suffix form (`99436`), rather than relying only on whole-name bit-mask combinations.

## Reference behavior from AOSP

The supplied AOSP logs show:

- `王圳`: pinyin variants `[wangzhen, wz, wang zhen]`; generated prefixes for `wang zhen` include `[9436, 92649436, 99436]`; final combined prefixes include `[92649436, 99, 9436, 99436]`.
- `沈总`: generated prefixes for `shen zong` include `[9664, 74369664, 79664]`.

These values are reproduced by the new Google-side helper.

## What the latest v19 log establishes

- Google Dialer recalculated matcher queries through `7439`, then back to `743`, then forward to `7436`. The logs show query changes reaching the matcher; they do not by themselves prove that every visible result list restored correctly after backspace.
- For `7436`, the Google result transform/consumer path returned `沈总`, `深圳大姨`, and `深圳大姨夫`.
- For `99`, the matcher and scorer accepted `王圳` as an initials match. The captured log does not conclusively establish that the final visible UI list displayed it.

## Not claimed

- This is not a verified fix for all Google Dialer search, backspace, initials, polyphonic, or highlighting issues.
- No contact-specific hardcoded rules were added.
- The AOSP `ChineseT9Hook.java` and shared pinyin/polyphonic data are unchanged.
- This source has not been built in this environment. No successful APK build is claimed.

## Build

Build with the project's existing GitHub Actions workflow or Android Studio. Verify the APK build succeeds before installing it.
