package dev.chatgpt.chineset9dialer;

import android.content.Context;
import android.graphics.Typeface;
import android.icu.text.Transliterator;
import android.text.SpannableString;
import android.text.style.StyleSpan;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.FilterInputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class ChineseT9Hook implements IXposedHookLoadPackage {
    private static final String TAG = "ChineseT9";
    private static final String TARGET = "com.android.dialer";
    private static final String GOOGLE_TARGET = "com.google.android.dialer";
    private static final String DATABASE_HELPER_CLASS =
            "com.android.dialer.database.DialerDatabaseHelper";
    private static final String PREFIX_CLASS =
            "com.android.dialer.smartdial.util.SmartDialPrefix";
    private static final String NAME_HIGHLIGHT_CLASS =
            "com.android.dialer.searchfragment.common.QueryBoldingUtil";
    private static final String HIGHLIGHT_TAG = "ChineseT9-Highlight";
    private static final Set<Method> HOOKED_METHODS = new HashSet<>();
    private static final Set<String> HIGHLIGHT_LOG_KEYS = new HashSet<>();
    private static volatile Method ORIGINAL_GENERATE_NAME_PREFIXES;
    private static final ThreadLocal<Deque<SearchContext>> SEARCH_CONTEXTS = new ThreadLocal<>();
    private static final Object HIGHLIGHT_TRANSLITERATOR_LOCK = new Object();
    private static volatile Transliterator HIGHLIGHT_TRANSLITERATOR;
    private static final String MODULE_PACKAGE = "dev.chatgpt.chineset9dialer";
    private static volatile Map<Integer, String[]> PINYIN_DATA;
    private static final Object PINYIN_DATA_LOCK = new Object();

    private static final class SearchContext {
        final String query;
        final long threadId;
        SearchContext(String query, long threadId) {
            this.query = query;
            this.threadId = threadId;
        }
    }

    private static final class PinyinT9Match {
        // The exact input variant passed to the original generateNamePrefixes().
        final String variant;
        // The first generated list item whose text starts with the query.
        final String prefix;
        PinyinT9Match(String variant, String prefix) {
            this.variant = variant;
            this.prefix = prefix;
        }
    }

    private static final class HighlightSyllable {
        final int start;
        final int end;
        final String pinyin;
        final String digits;

        HighlightSyllable(int start, int end, String pinyin, String digits) {
            this.start = start;
            this.end = end;
            this.pinyin = pinyin;
            this.digits = digits;
        }
    }

    private static void diag(String message) {
        XposedBridge.log("[ChineseT9] " + message);
        Log.i(TAG, message);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (TARGET.equals(lpparam.packageName)) {
            installAospHooks(lpparam);
            return;
        }
        if (GOOGLE_TARGET.equals(lpparam.packageName)) {
            GoogleDialerHook.install(lpparam.classLoader);
        }
    }

    private static void installAospHooks(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> prefixClass = XposedHelpers.findClass(PREFIX_CLASS, lpparam.classLoader);
            Method original = prefixClass.getDeclaredMethod(
                    "generateNamePrefixes", Context.class, String.class);
            original.setAccessible(true);
            ORIGINAL_GENERATE_NAME_PREFIXES = original;

            XposedBridge.hookMethod(original, new XC_MethodHook() {
                @Override
                @SuppressWarnings({"rawtypes", "unchecked"})
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 2 ||
                                !(param.args[1] instanceof String)) {
                            return;
                        }

                        String name = (String) param.args[1];
                        if (!containsHan(name)) return;

                        Object result = param.getResult();
                        String resultType = result == null
                                ? "null" : result.getClass().getName();
                        diag("METHOD CALLED: name=[" + name + "], resultType=" +
                                resultType + ", originalResult=" + String.valueOf(result));
                        XposedBridge.log(Log.getStackTraceString(new Throwable(
                                "ChineseT9 generateNamePrefixes caller")));

                        if (!(param.args[0] instanceof Context)) {
                            diag("SKIP: first argument is not Context; actual=" +
                                    (param.args[0] == null ? "null" :
                                            param.args[0].getClass().getName()));
                            return;
                        }
                        if (!(result instanceof ArrayList)) {
                            diag("SKIP: original result is not ArrayList");
                            return;
                        }

                        ArrayList output = (ArrayList) result;
                        Set<String> variants = makePinyinVariants(name, (Context) param.args[0]);
                        diag("PINYIN VARIANTS: " + variants);

                        for (String variant : variants) {
                            if (variant.isEmpty()) continue;
                            Object generated = XposedBridge.invokeOriginalMethod(
                                    original, null, new Object[]{param.args[0], variant});
                            diag("GENERATED for [" + variant + "]: " +
                                    String.valueOf(generated));

                            if (generated instanceof ArrayList) {
                                for (Object token : (ArrayList) generated) {
                                    if (token instanceof String && !output.contains(token)) {
                                        output.add(token);
                                    }
                                }
                            } else {
                                diag("WARNING: generated result is not ArrayList for [" +
                                        variant + "]");
                            }
                        }
                        diag("FINAL PREFIXES for [" + name + "]: " + output);
                    } catch (Throwable t) {
                        XposedBridge.log("[ChineseT9] ERROR while processing name: " +
                                Log.getStackTraceString(t));
                        Log.e(TAG, "Failed to add pinyin T9 tokens", t);
                    }
                }
            });
            diag("Hook installed for " + PREFIX_CLASS + ".generateNamePrefixes");
        } catch (Throwable t) {
            XposedBridge.log("[ChineseT9] ERROR installing hook: " +
                    Log.getStackTraceString(t));
            Log.e(TAG, "Unable to install hook; dialer build may be incompatible", t);
        }

        installNameHighlightHook(lpparam.classLoader);
        installDatabaseSearchHooks(lpparam.classLoader);
    }

    private static void installNameHighlightHook(ClassLoader classLoader) {
        try {
            Class<?> utilityClass = XposedHelpers.findClass(
                    NAME_HIGHLIGHT_CLASS, classLoader);
            Method method = utilityClass.getDeclaredMethod(
                    "getNameWithQueryBolded", String.class, String.class, Context.class);
            if (!Modifier.isStatic(method.getModifiers()) ||
                    method.getReturnType() != CharSequence.class) {
                throw new NoSuchMethodException("Unexpected method shape: " +
                        method.toGenericString());
            }
            if (!hookOnce(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 3 ||
                                !(param.args[0] instanceof String) ||
                                !(param.args[1] instanceof String) ||
                                !(param.args[2] instanceof Context)) {
                            return;
                        }

                        String query = (String) param.args[0];
                        String name = (String) param.args[1];
                        Context context = (Context) param.args[2];
                        if (!containsHan(name) || !isValidHighlightQuery(query)) return;

                        highlightDiagOnce(highlightLogKey(query, name, "invoked"),
                                "hook invoked; query=[" + query + "], name=[" + name + "]");

                        Object nativeResult = param.getResult();
                        if (!(nativeResult instanceof CharSequence)) {
                            highlightDiagOnce(highlightLogKey(query, name, "native-result-type"),
                                    "skip: native result is not CharSequence; query=[" +
                                            query + "], name=[" + name + "], resultType=" +
                                            (nativeResult == null ? "null" :
                                                    nativeResult.getClass().getName()));
                            return;
                        }
                        CharSequence original = (CharSequence) nativeResult;
                        if (!name.contentEquals(original)) {
                            highlightDiagOnce(highlightLogKey(query, name, "native-result"),
                                    "skip: native result text differs; query=[" +
                                            query + "], name=[" + name + "]");
                            return;
                        }

                        PinyinT9Match match = matchesPinyinT9(context, name, query);
                        if (match == null) {
                            highlightDiagOnce(highlightLogKey(query, name, "no-match"),
                                    "pinyinT9=false; query=[" + query +
                                            "], name=[" + name + "]");
                            return;
                        }

                        ArrayList<int[]> ranges = findPinyinHighlightRanges(
                                name, query, match, context);
                        if (ranges.isEmpty()) {
                            highlightDiagOnce(highlightLogKey(query, name, "unmapped"),
                                    "pinyinT9=true but candidate has no unique character mapping; query=[" +
                                            query + "], name=[" + name + "], variant=[" +
                                            match.variant + "], prefix=[" + match.prefix + "]");
                            return;
                        }

                        SpannableString copy = new SpannableString(original);
                        boolean changed = false;
                        for (int[] range : ranges) {
                            if (hasExactBoldSpan(copy, range[0], range[1])) continue;
                            copy.setSpan(new StyleSpan(Typeface.BOLD), range[0], range[1], 17);
                            changed = true;
                        }
                        if (changed) param.setResult(copy);
                        highlightDiagOnce(highlightLogKey(query, name, "matched"),
                                "pinyinT9=true; query=[" + query + "], name=[" + name +
                                        "], variant=[" + match.variant + "], prefix=[" +
                                        match.prefix + "], ranges=" + formatHighlightRanges(ranges) +
                                        ", updated=" + changed);
                    } catch (Throwable t) {
                        Log.w(HIGHLIGHT_TAG,
                                "Highlight computation failed; native result preserved", t);
                    }
                }
            })) {
                highlightDiag("Hook already installed for " + method.toGenericString());
                return;
            }
            highlightDiag("Hook installed for " + method.toGenericString());
        } catch (Throwable t) {
            Log.e(HIGHLIGHT_TAG, "Unable to install QueryBoldingUtil hook", t);
        }
    }

    /** Apply the same pinyin-to-Han-character bolding used by the AOSP branch. */
    static CharSequence createGoogleHighlightedName(
            String query, String name, Context context, CharSequence original) {
        if (query == null || name == null || context == null || original == null ||
                !containsHan(name) || !isValidHighlightQuery(query) ||
                !name.contentEquals(original)) return original;
        PinyinT9Match match;
        try {
            match = matchesPinyinT9(context, name, query);
        } catch (Throwable t) {
            Log.w(HIGHLIGHT_TAG,
                    "Google highlight matching failed; native result preserved", t);
            return original;
        }
        if (match == null) return original;
        ArrayList<int[]> ranges = findPinyinHighlightRanges(name, query, match, context);
        if (ranges.isEmpty()) return original;
        SpannableString copy = new SpannableString(original);
        for (int[] range : ranges) {
            if (!hasExactBoldSpan(copy, range[0], range[1])) {
                copy.setSpan(new StyleSpan(Typeface.BOLD), range[0], range[1], 17);
            }
        }
        return copy;
    }

    private static boolean isValidHighlightQuery(String query) {
        if (query == null || query.isEmpty()) return false;
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c < '2' || c > '9') return false;
        }
        return true;
    }

    private static ArrayList<int[]> findPinyinHighlightRanges(
            String name, String query, PinyinT9Match match, Context context) {
        ArrayList<HighlightSyllable> syllables =
                buildHighlightSyllables(name, match.variant, context);
        if (syllables == null || syllables.isEmpty() ||
                match.variant == null || match.prefix == null ||
                !match.prefix.startsWith(query) || !isT9Digits(match.prefix)) {
            return new ArrayList<>();
        }

        StringBuilder full = new StringBuilder();
        StringBuilder initials = new StringBuilder();
        StringBuilder spaced = new StringBuilder();
        for (HighlightSyllable syllable : syllables) {
            full.append(syllable.pinyin);
            initials.append(syllable.pinyin.charAt(0));
            if (spaced.length() > 0) spaced.append(' ');
            spaced.append(syllable.pinyin);
        }

        String matchedVariant = match.variant.toLowerCase(Locale.ROOT);
        boolean initialsOnly;
        if (matchedVariant.startsWith(full.toString())) {
            initialsOnly = false;
        } else if (matchedVariant.startsWith(initials.toString())) {
            initialsOnly = true;
        } else if (matchedVariant.startsWith(spaced.toString())) {
            initialsOnly = false;
        } else {
            return new ArrayList<>();
        }

        // The query must map unambiguously inside the Han portion. Digits belonging
        // to a Latin suffix are deliberately never mapped onto a Han character.
        StringBuilder candidate = new StringBuilder();
        ArrayList<Integer> digitOwners = new ArrayList<>();
        for (int i = 0; i < syllables.size(); i++) {
            HighlightSyllable syllable = syllables.get(i);
            String digits = initialsOnly
                    ? syllable.digits.substring(0, 1) : syllable.digits;
            candidate.append(digits);
            for (int j = 0; j < digits.length(); j++) digitOwners.add(i);
        }

        int queryStart = uniqueIndexOf(candidate.toString(), query);
        if (queryStart < 0 || queryStart + query.length() > digitOwners.size()) {
            return new ArrayList<>();
        }
        boolean[] selected = new boolean[syllables.size()];
        for (int i = queryStart; i < queryStart + query.length(); i++) {
            selected[digitOwners.get(i)] = true;
        }

        ArrayList<int[]> ranges = new ArrayList<>();
        int rangeStart = -1;
        int rangeEnd = -1;
        for (int i = 0; i < syllables.size(); i++) {
            if (!selected[i]) continue;
            HighlightSyllable syllable = syllables.get(i);
            if (rangeStart >= 0 && rangeEnd == syllable.start) {
                rangeEnd = syllable.end;
            } else {
                if (rangeStart >= 0) ranges.add(new int[]{rangeStart, rangeEnd});
                rangeStart = syllable.start;
                rangeEnd = syllable.end;
            }
        }
        if (rangeStart >= 0) ranges.add(new int[]{rangeStart, rangeEnd});
        return ranges;
    }

    private static int uniqueIndexOf(String text, String candidate) {
        if (candidate.isEmpty() || candidate.length() > text.length()) return -1;
        int found = -1;
        for (int start = 0; start + candidate.length() <= text.length(); start++) {
            if (!text.startsWith(candidate, start)) continue;
            if (found >= 0) return -1;
            found = start;
        }
        return found;
    }

    private static ArrayList<HighlightSyllable> buildHighlightSyllables(
            String name, String matchedVariant, Context context) {
        if (matchedVariant == null) return null;
        ArrayList<int[]> sourceRanges = new ArrayList<>();
        ArrayList<String[]> options = new ArrayList<>();
        for (int offset = 0; offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            int end = offset + Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                String[] readings = getPinyinOptions(codePoint, context);
                if (readings == null || readings.length == 0) return null;
                sourceRanges.add(new int[]{offset, end});
                options.add(readings);
            }
            offset = end;
        }
        if (sourceRanges.isEmpty()) return null;
        int[] attempts = new int[]{0};
        return findHighlightSyllableMapping(
                sourceRanges, options, matchedVariant.toLowerCase(Locale.ROOT),
                0, new ArrayList<HighlightSyllable>(), attempts);
    }

    private static ArrayList<HighlightSyllable> findHighlightSyllableMapping(
            ArrayList<int[]> sourceRanges, ArrayList<String[]> options,
            String matchedVariant, int index,
            ArrayList<HighlightSyllable> chosen, int[] attempts) {
        if (attempts[0]++ > 256) return null;
        if (index == options.size()) {
            StringBuilder full = new StringBuilder();
            StringBuilder initials = new StringBuilder();
            StringBuilder spaced = new StringBuilder();
            for (HighlightSyllable syllable : chosen) {
                full.append(syllable.pinyin);
                initials.append(syllable.pinyin.charAt(0));
                if (spaced.length() > 0) spaced.append(' ');
                spaced.append(syllable.pinyin);
            }
            if (matchedVariant.startsWith(full.toString()) ||
                    matchedVariant.startsWith(initials.toString()) ||
                    matchedVariant.startsWith(spaced.toString())) {
                return new ArrayList<>(chosen);
            }
            return null;
        }

        int[] range = sourceRanges.get(index);
        for (String pinyin : options.get(index)) {
            String digits = pinyinToT9Digits(pinyin);
            if (digits == null || digits.isEmpty()) continue;
            chosen.add(new HighlightSyllable(range[0], range[1], pinyin, digits));
            ArrayList<HighlightSyllable> result = findHighlightSyllableMapping(
                    sourceRanges, options, matchedVariant, index + 1, chosen, attempts);
            chosen.remove(chosen.size() - 1);
            if (result != null) return result;
            if (attempts[0] > 256) return null;
        }
        return null;
    }

    private static String[] getPinyinOptions(int codePoint, Context context) {
        LinkedHashSet<String> readings = new LinkedHashSet<>();
        String original = transliterateHighlightName(
                new String(Character.toChars(codePoint))).toLowerCase(Locale.ROOT);
        String[] originalParts = original.split("[^a-z]+");
        if (originalParts.length == 1 && !originalParts[0].isEmpty()) {
            readings.add(originalParts[0]);
        } else {
            for (String part : originalParts) {
                if (!part.isEmpty()) readings.add(part);
            }
        }
        String[] alternatives = getBundledReadings(codePoint, context);
        if (alternatives != null) {
            for (String alternative : alternatives) readings.add(alternative);
        }
        return readings.isEmpty() ? null : readings.toArray(new String[0]);
    }

    private static String[] getBundledReadings(int codePoint, Context targetContext) {
        Map<Integer, String[]> data = PINYIN_DATA;
        boolean wasCached = data != null;
        if (data == null) {
            synchronized (PINYIN_DATA_LOCK) {
                data = PINYIN_DATA;
                if (data == null) {
                    diag("POLY DATA INIT: cache empty; loading from targetPackage=" +
                            targetContext.getPackageName() + ", contextClass=" +
                            targetContext.getClass().getName());
                    data = loadPinyinData(targetContext);
                    PINYIN_DATA = data;
                    diag("POLY DATA INIT DONE: entries=" + data.size() +
                            ", U+5355=" + java.util.Arrays.toString(data.get(0x5355)));
                }
            }
        }
        String[] readings = data.get(codePoint);
        // Keep this focused diagnostic for the known polyphonic test character.
        if (codePoint == 0x5355) {
            diag("POLY DATA LOOKUP: U+5355 cacheBefore=" + wasCached +
                    ", entries=" + data.size() + ", found=" + (readings != null) +
                    ", readings=" + java.util.Arrays.toString(readings) +
                    ", targetPackage=" + targetContext.getPackageName());
        }
        return readings;
    }

    private static Map<Integer, String[]> loadPinyinData(Context targetContext) {
        Map<Integer, String[]> result = new HashMap<>();
        int lineCount = 0;
        int candidateCount = 0;
        diag("POLY DATA LOAD BEGIN: modulePackage=" + MODULE_PACKAGE +
                ", targetPackage=" + targetContext.getPackageName());
        try {
            // Android APK assets are not Java classpath resources. LSPosed's module
            // classloader exposes the installed module APK path in its description;
            // read the asset entry from that APK instead of getResourceAsStream().
            ClassLoader moduleClassLoader = ChineseT9Hook.class.getClassLoader();
            diag("POLY DATA CLASSLOADER: " + String.valueOf(moduleClassLoader));
            InputStream assetStream = openModuleAsset(targetContext, moduleClassLoader,
                    "assets/pinyin-data.txt");
            if (assetStream == null) {
                throw new java.io.FileNotFoundException(
                        "Unable to open assets/pinyin-data.txt from installed module APK");
            }
            diag("POLY DATA ASSET OPEN OK: assets/pinyin-data.txt from module APK");
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    assetStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lineCount++;
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#") || !line.startsWith("U+")) {
                        continue;
                    }
                    candidateCount++;
                    int colon = line.indexOf(':');
                    if (colon < 3) continue;
                    try {
                        int codePoint = Integer.parseInt(line.substring(2, colon).trim(), 16);
                        int comment = line.indexOf('#', colon + 1);
                        String readingText = (comment >= 0
                                ? line.substring(colon + 1, comment)
                                : line.substring(colon + 1)).trim();
                        LinkedHashSet<String> readings = new LinkedHashSet<>();
                        for (String raw : readingText.split(",")) {
                            String normalized = normalizePinyin(raw);
                            if (!normalized.isEmpty()) readings.add(normalized);
                        }
                        if (!readings.isEmpty()) {
                            result.put(codePoint, readings.toArray(new String[0]));
                        }
                    } catch (NumberFormatException ignored) {
                        // Ignore malformed or future data rows.
                    }
                }
            }
            diag("POLY DATA LOAD COMPLETE: lines=" + lineCount +
                    ", candidateRows=" + candidateCount + ", entries=" + result.size() +
                    ", U+5355=" + java.util.Arrays.toString(result.get(0x5355)));
        } catch (Throwable t) {
            diag("POLY DATA LOAD ERROR: lines=" + lineCount +
                    ", candidateRows=" + candidateCount + ", error=" +
                    Log.getStackTraceString(t));
        }
        return result;
    }

    private static InputStream openModuleAsset(Context targetContext,
            ClassLoader moduleClassLoader, String assetName) throws Exception {
        String apkPath = null;
        if (moduleClassLoader != null) {
            String loaderDescription = String.valueOf(moduleClassLoader);
            String marker = "module=";
            int markerIndex = loaderDescription.indexOf(marker);
            if (markerIndex >= 0) {
                int pathStart = markerIndex + marker.length();
                int pathEnd = loaderDescription.indexOf(',', pathStart);
                if (pathEnd < 0) pathEnd = loaderDescription.indexOf(']', pathStart);
                if (pathEnd > pathStart) {
                    apkPath = loaderDescription.substring(pathStart, pathEnd).trim();
                }
            }
        }

        // Fallback for LSPosed versions whose classloader description differs.
        if (apkPath == null || apkPath.isEmpty()) {
            try {
                android.content.pm.ApplicationInfo moduleInfo =
                        targetContext.getPackageManager().getApplicationInfo(MODULE_PACKAGE, 0);
                apkPath = moduleInfo.sourceDir;
                diag("POLY DATA APK PATH: resolved through PackageManager");
            } catch (Throwable t) {
                diag("POLY DATA APK PATH: PackageManager fallback unavailable: " + t);
            }
        }
        if (apkPath == null || apkPath.isEmpty()) return null;

        ZipFile apk = new ZipFile(apkPath);
        ZipEntry entry = apk.getEntry(assetName);
        if (entry == null) {
            apk.close();
            throw new java.io.FileNotFoundException(
                    "Asset entry " + assetName + " not found in " + apkPath);
        }
        diag("POLY DATA APK PATH: " + apkPath + ", assetBytes=" + entry.getSize());
        final ZipFile ownedApk = apk;
        return new FilterInputStream(ownedApk.getInputStream(entry)) {
            @Override
            public void close() throws java.io.IOException {
                try {
                    super.close();
                } finally {
                    ownedApk.close();
                }
            }
        };
    }

    private static String normalizePinyin(String value) {
        String decomposed = Normalizer.normalize(value.trim().toLowerCase(Locale.ROOT),
                Normalizer.Form.NFD);
        StringBuilder result = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            int type = Character.getType(c);
            if (type == Character.NON_SPACING_MARK ||
                    type == Character.COMBINING_SPACING_MARK ||
                    type == Character.ENCLOSING_MARK) continue;
            if (c >= 'a' && c <= 'z') result.append(c);
        }
        return result.toString();
    }

    private static boolean isHighlightSeparator(int codePoint) {
        if (Character.isWhitespace(codePoint)) return true;
        int type = Character.getType(codePoint);
        return type == Character.CONNECTOR_PUNCTUATION ||
                type == Character.DASH_PUNCTUATION ||
                type == Character.START_PUNCTUATION ||
                type == Character.END_PUNCTUATION ||
                type == Character.INITIAL_QUOTE_PUNCTUATION ||
                type == Character.FINAL_QUOTE_PUNCTUATION ||
                type == Character.OTHER_PUNCTUATION ||
                type == Character.SPACE_SEPARATOR ||
                type == Character.LINE_SEPARATOR ||
                type == Character.PARAGRAPH_SEPARATOR;
    }

    private static String transliterateHighlightName(String name) {
        synchronized (HIGHLIGHT_TRANSLITERATOR_LOCK) {
            if (HIGHLIGHT_TRANSLITERATOR == null) {
                HIGHLIGHT_TRANSLITERATOR = Transliterator.getInstance(
                        "Han-Latin; Latin-ASCII");
            }
            return HIGHLIGHT_TRANSLITERATOR.transliterate(name);
        }
    }

    private static String pinyinToT9Digits(String pinyin) {
        StringBuilder digits = new StringBuilder(pinyin.length());
        for (int i = 0; i < pinyin.length(); i++) {
            char c = pinyin.charAt(i);
            if (c >= 'a' && c <= 'c') digits.append('2');
            else if (c >= 'd' && c <= 'f') digits.append('3');
            else if (c >= 'g' && c <= 'i') digits.append('4');
            else if (c >= 'j' && c <= 'l') digits.append('5');
            else if (c >= 'm' && c <= 'o') digits.append('6');
            else if (c >= 'p' && c <= 's') digits.append('7');
            else if (c >= 't' && c <= 'v') digits.append('8');
            else if (c >= 'w' && c <= 'z') digits.append('9');
            else return null;
        }
        return digits.toString();
    }

    private static boolean isT9Digits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '2' || value.charAt(i) > '9') return false;
        }
        return true;
    }

    private static boolean hasExactBoldSpan(
            SpannableString text, int start, int end) {
        StyleSpan[] spans = text.getSpans(start, end, StyleSpan.class);
        for (StyleSpan span : spans) {
            if (text.getSpanStart(span) == start && text.getSpanEnd(span) == end &&
                    (span.getStyle() & Typeface.BOLD) != 0) {
                return true;
            }
        }
        return false;
    }

    private static String formatHighlightRanges(ArrayList<int[]> ranges) {
        StringBuilder result = new StringBuilder("[");
        for (int i = 0; i < ranges.size(); i++) {
            if (i > 0) result.append(", ");
            result.append(ranges.get(i)[0]).append('-').append(ranges.get(i)[1]);
        }
        return result.append(']').toString();
    }

    private static void highlightDiag(String message) {
        Log.i(HIGHLIGHT_TAG, message);
    }

    private static void highlightDiagOnce(String key, String message) {
        synchronized (HIGHLIGHT_LOG_KEYS) {
            if (HIGHLIGHT_LOG_KEYS.contains(key)) return;
            if (HIGHLIGHT_LOG_KEYS.size() >= 256) HIGHLIGHT_LOG_KEYS.clear();
            HIGHLIGHT_LOG_KEYS.add(key);
        }
        highlightDiag(message);
    }

    private static String highlightLogKey(String query, String name, String status) {
        return query.length() + ":" + query.hashCode() + ":" + name.length() + ":" +
                name.hashCode() + ":" + status;
    }

    private static void installDatabaseSearchHooks(ClassLoader classLoader) {
        try {
            Class<?> helperClass = Class.forName(
                    DATABASE_HELPER_CLASS, false, classLoader);
            int found = 0;
            for (Method method : helperClass.getDeclaredMethods()) {
                if (!"getLooseMatches".equals(method.getName())) continue;
                found++;
                try {
                    boolean hooked = hookOnce(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            SearchContext context = pushSearchContext(param.args);
                            try {
                                Object[] args = param.args;
                                String query = args != null && args.length > 0
                                        ? String.valueOf(args[0]) : "<missing>";
                                Object matcher = args != null && args.length > 1
                                        ? args[1] : null;
                                String matcherType = matcher == null
                                        ? "<null>" : matcher.getClass().getName();
                                searchDiag("GET_LOOSE_MATCHES",
                                        "BEFORE signature=" + method.toGenericString() +
                                                ", parameterCount=" + method.getParameterTypes().length +
                                                ", query=[" + query + "], threadId=" + context.threadId +
                                                ", matcherType=" + matcherType);
                                if (matcher != null) installMatcherHook(matcher.getClass());
                            } catch (Throwable t) {
                                searchError("GET_LOOSE_MATCHES",
                                        "Error in beforeHookedMethod", t);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Throwable failure = param.getThrowable();
                                Object result = failure == null ? param.getResult() : null;
                                String returnType = result == null
                                        ? "null" : result.getClass().getName();
                                String count = result instanceof Collection
                                        ? String.valueOf(((Collection<?>) result).size())
                                        : "unavailable";
                                searchDiag("RESULTS", "signature=" + method.toGenericString() +
                                        ", returnType=" + returnType + ", collectionCount=" + count);

                                if (failure != null) {
                                    searchError("RESULTS", "getLooseMatches threw", failure);
                                    return;
                                }
                                if (result instanceof Collection) {
                                    for (Object contact : (Collection<?>) result) {
                                        String displayName = diagnosticProperty(contact, "displayName");
                                        String id = diagnosticProperty(contact, "id");
                                        searchDiag("RESULTS", "contact displayName=[" +
                                                displayName + "], id=[" + id + "]");
                                    }
                                }
                            } catch (Throwable t) {
                                searchError("RESULTS", "Error reading getLooseMatches result", t);
                            } finally {
                                popSearchContext();
                            }
                        }
                    });
                    if (hooked) {
                        searchDiag("GET_LOOSE_MATCHES", "Hooked " + method.toGenericString());
                    }
                } catch (Throwable t) {
                    searchError("GET_LOOSE_MATCHES",
                            "Unable to hook " + method.toGenericString(), t);
                }
            }
            if (found == 0) {
                searchDiag("GET_LOOSE_MATCHES", "No declared getLooseMatches methods in " +
                        DATABASE_HELPER_CLASS);
            }
        } catch (Throwable t) {
            searchError("GET_LOOSE_MATCHES", "Unable to load " +
                    DATABASE_HELPER_CLASS + " with Dialer ClassLoader", t);
        }
    }

    private static SearchContext pushSearchContext(Object[] args) {
        String query = args != null && args.length > 0 && args[0] instanceof String
                ? (String) args[0] : null;
        long threadId = Thread.currentThread().getId();
        Deque<SearchContext> stack = SEARCH_CONTEXTS.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            SEARCH_CONTEXTS.set(stack);
        }
        SearchContext context = new SearchContext(query, threadId);
        stack.push(context);
        return context;
    }

    private static SearchContext currentSearchContext() {
        Deque<SearchContext> stack = SEARCH_CONTEXTS.get();
        return stack == null ? null : stack.peek();
    }

    private static void popSearchContext() {
        Deque<SearchContext> stack = SEARCH_CONTEXTS.get();
        if (stack == null) return;
        if (!stack.isEmpty()) stack.pop();
        if (stack.isEmpty()) SEARCH_CONTEXTS.remove();
    }

    @SuppressWarnings("rawtypes")
    private static PinyinT9Match matchesPinyinT9(
            Context context, String name, String query) throws Throwable {
        Method original = ORIGINAL_GENERATE_NAME_PREFIXES;
        Set<String> variants = makePinyinVariants(name, context);
        if (original != null) {
            for (String variant : variants) {
                if (variant.isEmpty()) continue;
                Object generated = XposedBridge.invokeOriginalMethod(
                        original, null, new Object[]{context, variant});
                if (!(generated instanceof ArrayList)) continue;
                for (Object item : (ArrayList) generated) {
                    if (item instanceof String && ((String) item).startsWith(query)) {
                        return new PinyinT9Match(variant, (String) item);
                    }
                }
            }
            return null;
        }

        // Google Dialer does not load the AOSP SmartDialPrefix generator. Build the
        // digit candidate directly from our ICU + polyphonic pinyin variants instead.
        for (String variant : variants) {
            String compact = variant.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (compact.isEmpty()) continue;
            StringBuilder digits = new StringBuilder(compact.length());
            boolean valid = true;
            for (int i = 0; i < compact.length(); i++) {
                char c = compact.charAt(i);
                if (c >= '2' && c <= '9') digits.append(c);
                else if (c >= 'a' && c <= 'z') {
                    String mapped = pinyinToT9Digits(String.valueOf(c));
                    if (mapped == null) { valid = false; break; }
                    digits.append(mapped);
                } else { valid = false; break; }
            }
            if (valid && digits.length() > 0 && digits.toString().startsWith(query)) {
                return new PinyinT9Match(variant, digits.toString());
            }
        }
        return null;
    }

    private static void installMatcherHook(Class<?> matcherClass) {
        boolean found = false;
        try {
            for (Class<?> current = matcherClass; current != null; current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    Class<?>[] parameterTypes = method.getParameterTypes();
                    if (!"matches".equals(method.getName()) ||
                            parameterTypes.length < 1 || parameterTypes.length > 2 ||
                            parameterTypes[parameterTypes.length - 1] != String.class ||
                            (parameterTypes.length == 2 &&
                                    !Context.class.isAssignableFrom(parameterTypes[0]))) {
                        continue;
                    }
                    found = true;
                    final int nameArgumentIndex = parameterTypes.length - 1;
                    try {
                        boolean hooked = hookOnce(method, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    String name = param.args != null &&
                                            param.args.length > nameArgumentIndex
                                            ? String.valueOf(param.args[nameArgumentIndex]) : "<missing>";
                                    String actualType = param.thisObject == null
                                            ? matcherClass.getName()
                                            : param.thisObject.getClass().getName();
                                    searchDiag("MATCHER", "BEFORE name=[" + name +
                                            "], signature=" + method.toGenericString() +
                                            ", matcherType=" + actualType);
                                } catch (Throwable t) {
                                    searchError("MATCHER", "Error in matches before hook", t);
                                }
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    String name = param.args != null &&
                                            param.args.length > nameArgumentIndex
                                            ? String.valueOf(param.args[nameArgumentIndex]) : "<missing>";
                                    String actualType = param.thisObject == null
                                            ? matcherClass.getName()
                                            : param.thisObject.getClass().getName();
                                    Throwable failure = param.getThrowable();
                                    if (failure != null) {
                                        searchDiag("MATCHER", "AFTER name=[" + name +
                                                "], returned=<threw " + failure.getClass().getName() +
                                                ">, signature=" + method.toGenericString() +
                                                ", matcherType=" + actualType);
                                        searchError("MATCHER", "matches threw for name=[" + name +
                                                "], signature=" + method.toGenericString() +
                                                ", matcherType=" + actualType, failure);
                                        return;
                                    }
                                    Object result = param.getResult();
                                    searchDiag("MATCHER", "AFTER name=[" + name +
                                            "], returned=" + String.valueOf(result) +
                                            ", signature=" + method.toGenericString() +
                                            ", matcherType=" + actualType);
                                    SearchContext observedContext = currentSearchContext();
                                    String customStatus = Boolean.TRUE.equals(result)
                                            ? "skipped-native-true" : "not-applicable";
                                    String customHit = "";
                                    if (parameterTypes.length == 2 &&
                                            Context.class.isAssignableFrom(parameterTypes[0]) &&
                                            param.getThrowable() == null &&
                                            Boolean.FALSE.equals(result) &&
                                            param.args != null && param.args.length > 1 &&
                                            param.args[0] instanceof Context && containsHan(name)) {
                                        SearchContext context = currentSearchContext();
                                        long threadId = Thread.currentThread().getId();
                                        boolean validContext = context != null &&
                                                context.threadId == threadId;
                                        boolean validQuery = validContext && context.query != null &&
                                                context.query.matches("[2-9]+");
                                        if (validQuery) {
                                            try {
                                                PinyinT9Match match = matchesPinyinT9(
                                                        (Context) param.args[0], name, context.query);
                                                if (match != null) {
                                                    customStatus = "matched";
                                                    customHit = ", variant=[" + match.variant +
                                                            "], prefix=[" + match.prefix + "]";
                                                } else {
                                                    customStatus = "no-match";
                                                }
                                            } catch (Throwable t) {
                                                customStatus = "error-native-preserved";
                                                searchError("MATCHER",
                                                        "Custom pinyin T9 match failed; native result preserved", t);
                                            }
                                            if ("matched".equals(customStatus)) param.setResult(true);
                                        } else {
                                            customStatus = "skipped-invalid-context-or-query";
                                        }
                                    }
                                    searchDiag("MATCHER", "name=[" + name +
                                            "], threadId=" + Thread.currentThread().getId() +
                                            ", query=" + (observedContext == null ? "<no-context>" :
                                            "[" + observedContext.query + "]") +
                                            ", native=" + String.valueOf(result) +
                                            ", custom=" + customStatus + customHit);
                                } catch (Throwable t) {
                                    searchError("MATCHER", "Error in matches after hook", t);
                                }
                            }
                        });
                        if (hooked) {
                            searchDiag("MATCHER", "Hooked " + method.toGenericString() +
                                    " on runtime type " + matcherClass.getName());
                        }
                    } catch (Throwable t) {
                        searchError("MATCHER", "Unable to hook " + method.toGenericString(), t);
                    }
                }
            }
            if (!found) {
                searchDiag("MATCHER", "No compatible matches(String) or " +
                        "matches(Context, String) method found in runtime type " +
                        matcherClass.getName());
            }
        } catch (Throwable t) {
            searchError("MATCHER", "Unable to inspect runtime type " +
                    matcherClass.getName(), t);
        }
    }

    private static boolean hookOnce(Method method, XC_MethodHook callback) {
        synchronized (HOOKED_METHODS) {
            if (HOOKED_METHODS.contains(method)) return false;
            method.setAccessible(true);
            XposedBridge.hookMethod(method, callback);
            HOOKED_METHODS.add(method);
            return true;
        }
    }

    private static String diagnosticProperty(Object target, String property) {
        if (target == null) return "<null>";
        String suffix = Character.toUpperCase(property.charAt(0)) + property.substring(1);
        String[] getterNames = {"get" + suffix, property};
        for (Class<?> current = target.getClass(); current != null; current = current.getSuperclass()) {
            for (String getterName : getterNames) {
                try {
                    Method getter = current.getDeclaredMethod(getterName);
                    getter.setAccessible(true);
                    Object value = getter.invoke(target);
                    return value == null ? "null" : String.valueOf(value);
                } catch (NoSuchMethodException ignored) {
                    // Try another accessor or the backing field.
                } catch (Throwable t) {
                    searchError("RESULTS", "Unable to read " + property +
                            " through " + getterName, t);
                }
            }
            try {
                Field field = current.getDeclaredField(property);
                field.setAccessible(true);
                Object value = field.get(target);
                return value == null ? "null" : String.valueOf(value);
            } catch (NoSuchFieldException ignored) {
                // Continue through the class hierarchy.
            } catch (Throwable t) {
                searchError("RESULTS", "Unable to read field " + property, t);
            }
        }
        return "<unavailable>";
    }

    private static void searchDiag(String section, String message) {
        diag("[SEARCH] " + section + " " + message);
    }

    private static void searchError(String section, String message, Throwable t) {
        searchDiag(section, message + "\n" + Log.getStackTraceString(t));
    }

    private static boolean containsHan(String s) {
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    private static void addPolyphonicPinyinVariants(
            String name, Set<String> output, Context context) {
        boolean tracePolyphonic = name.contains("单");
        if (tracePolyphonic) {
            diag("POLY TRACE BEGIN: name=[" + name + "], context=" +
                    context.getClass().getName() + ", package=" + context.getPackageName());
        }
        ArrayList<String[]> options = new ArrayList<>();
        for (int offset = 0; offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HAN) {
                continue;
            }
            String[] readings = getPinyinOptions(codePoint, context);
            if (tracePolyphonic) {
                diag("POLY TRACE CHAR: U+" + Integer.toHexString(codePoint).toUpperCase(Locale.ROOT) +
                        " char=[" + new String(Character.toChars(codePoint)) +
                        "] options=" + java.util.Arrays.toString(readings));
            }
            if (readings == null || readings.length == 0) continue;
            options.add(readings);
        }
        if (options.isEmpty()) {
            if (tracePolyphonic) diag("POLY TRACE END: no character options; output=" + output);
            return;
        }
        int[] attempts = new int[]{0};
        addPolyphonicVariantsRecursive(options, 0, new ArrayList<String>(), output, attempts);
        if (tracePolyphonic) {
            diag("POLY TRACE END: attempts=" + attempts[0] + ", output=" + output);
        }
    }

    private static void addPolyphonicVariantsRecursive(
            ArrayList<String[]> options, int index, ArrayList<String> chosen,
            Set<String> output, int[] attempts) {
        if (attempts[0]++ > 256 || output.size() >= 128) return;
        if (index == options.size()) {
            StringBuilder full = new StringBuilder();
            StringBuilder initials = new StringBuilder();
            StringBuilder spaced = new StringBuilder();
            for (String syllable : chosen) {
                full.append(syllable);
                initials.append(syllable.charAt(0));
                if (spaced.length() > 0) spaced.append(' ');
                spaced.append(syllable);
            }
            if (full.length() > 0) output.add(full.toString());
            if (initials.length() > 0) output.add(initials.toString());
            if (spaced.length() > 0) output.add(spaced.toString());
            return;
        }
        for (String reading : options.get(index)) {
            chosen.add(reading);
            addPolyphonicVariantsRecursive(options, index + 1, chosen, output, attempts);
            chosen.remove(chosen.size() - 1);
            if (attempts[0] > 256 || output.size() >= 128) return;
        }
    }

    static Set<String> makePinyinVariants(String name, Context context) {
        Set<String> result = new LinkedHashSet<>();
        try {
            // ICU is part of Android; no third-party transliteration library is required.
            Transliterator tr = Transliterator.getInstance("Han-Latin; Latin-ASCII");
            String latin = tr.transliterate(name).toLowerCase(Locale.ROOT);
            String[] words = latin.split("[^a-z0-9]+");

            StringBuilder full = new StringBuilder();
            StringBuilder initials = new StringBuilder();
            for (String word : words) {
                if (word.isEmpty()) continue;
                full.append(word);
                initials.append(word.charAt(0));
            }
            if (full.length() > 0) result.add(full.toString());
            if (initials.length() > 0) result.add(initials.toString());

            String spaced = latin.replaceAll("[^a-z0-9]+", " ").trim();
            if (!spaced.isEmpty()) result.add(spaced);

            // Add data-backed readings for every Han character while preserving ICU's
            // original pronunciation as the first/default path.
            addPolyphonicPinyinVariants(name, result, context);
        } catch (Throwable t) {
            XposedBridge.log("[ChineseT9] ICU transliteration error: " +
                    Log.getStackTraceString(t));
            Log.e(TAG, "ICU pinyin transliteration failed", t);
        }
        return result;
    }
}
