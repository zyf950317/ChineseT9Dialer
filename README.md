# ChineseT9Dialer v21 — Google Dialer 250.0.1037633866 hook remap

Target packages: `com.android.dialer`, `com.google.android.dialer`  
Google Dialer target: `250.0.1037633866` (versionCode `20310948`)

## Why v21 exists

The previous v20 hooks targeted obfuscated method names from Google Dialer 247.x. The supplied 250.x APK no longer exposes those method signatures. Static DEX inspection of the exact uploaded APK identified the following replacements:

| Purpose | v250 class and method | DEX evidence |
|---|---|---|
| Name-to-T9 index generation | `aqdu.l(Context, String): String` | Called by `mrb.call()` while inserting `name_by_number` into `smartdial_table` |
| Name matching | `ubs.e(String, String, Context): boolean` | Called from the contact retrieval/filtering path; implementation performs name/pinyin matching |
| Score override | `aqdu.i(Context, String, String, ArrayList): int` | Called by `ubx.call()` in the contact retrieval path |
| Enhanced name formatting | `uch.c(String, String, Context): CharSequence` | Returns the formatted contact-name text |
| Database candidate query | `mre.b(String)` | DEX debug strings identify `DialerDatabaseHelper.getLooseMatches`; SQL reads `smartdial_table` |

The binary names above are the short names in the supplied APK's DEX descriptors (for example `Laqdu;` is loaded as `aqdu`).

## What changed

- Remapped the index hook from the obsolete `aeqm.j(Context, String)` to the verified `aqdu.l(Context, String)`.
- Remapped the matcher hook from the obsolete `tkx.f(String, String, Context)` to `ubs.e(String, String, Context)`.
- Remapped the custom scorer from the obsolete `aeqm.i(...)` to `aqdu.i(...)`.
- Remapped enhanced name formatting to `uch.c(...)`.
- Added a read-only trace on `mre.b(String)` to record the real database candidate list for each dialpad query. This distinguishes an index/query miss from a later matcher or UI filtering issue.
- Removed installation attempts for the obsolete v247/v20 diagnostic classes so their `ClassNotFoundException`/`NoSuchMethodException` messages do not obscure the v250 trace.

The shared AOSP prefix generation and polyphonic pinyin logic remain the same as v20. No contact-specific exceptions were added. `ChineseT9Hook.java` and `pinyin-data.txt` are unchanged from v20.

## Important validation notes

- The method owners, signatures, static flags, return types, and key call sites listed above were checked against the supplied v250 APK's DEX files.
- This does **not** establish that the module has been successfully built or that all search behaviors are fixed on-device.
- In particular, `aqdu.l` is called while the smart-dial database is populated. Existing database rows may need to be regenerated or updated before newly appended T9 index terms are present. The new `[V250-DB]` trace on `mre.b(String)` is intended to show whether a query reaches the database candidate list.
- This source has not been built in this environment. No successful APK build is claimed.

## Build and test

Build with the project's GitHub Actions workflow or Android Studio. After installing, confirm the logs show successful hooks for `aqdu.l`, `ubs.e`, `aqdu.i`, `uch.c`, and `mre.b`. Test full pinyin, initials, later-token matching, and backspace restoration separately.
