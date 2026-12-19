package dev.chatgpt.chineset9dialer;

import android.content.Context;
import android.util.Log;
import android.text.SpannableString;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Google Dialer hooks kept independent from the AOSP Dialer branch. */
public final class GoogleDialerHook {
    private static final String TAG = "ChineseT9-Google";
    private static final String INDEX_CLASS = "aqdu";
    private static final String MATCHER_CLASS = "ubs";
    private static final AtomicLong INDEX_CALL_COUNT = new AtomicLong();
    private static final AtomicLong MATCH_CALL_COUNT = new AtomicLong();
    // Names accepted by the custom T9 scorer, keyed to the query that produced them.
    private static final Map<String, String> HIGHLIGHT_QUERIES = new ConcurrentHashMap<>();
    // Per-method diagnostic IDs deliberately do not imply cross-thread request correlation.
    private static final AtomicLong PIPE_CALL_COUNT = new AtomicLong();
    private static final AtomicLong TRANSFORM_CALL_COUNT = new AtomicLong();
    private static final AtomicLong CONSUMER_CALL_COUNT = new AtomicLong();
    private static final AtomicLong CALLER_CALL_COUNT = new AtomicLong();
    private static final Set<Method> HOOKED_METHODS = new LinkedHashSet<>();
    // Keep exact result-list identities so we can see whether the UI-side code reads them.
    private static final Set<Object> TRACED_RESULTS = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));

    private GoogleDialerHook() { }

    public static void install(ClassLoader classLoader) {
        logI("Google Dialer branch loaded");
        if (classLoader == null) {
            logError("Cannot install Google Dialer hooks: app ClassLoader is null",
                    new IllegalStateException("Google Dialer ClassLoader is required"));
            return;
        }
        installNameIndexHook(classLoader);
        installEnhancedNameHighlightHook(classLoader);
        installTextViewHighlightHook();
        installNameMatcherHook(classLoader);
        installV250DatabaseResultTraceHook(classLoader);
        installResultScoringTraceHooks(classLoader);
    }

    /**
     * Google Dialer 250.0.1037633866: uch.c(String, String, Context) returns
     * the enhanced-search name CharSequence. Hook this verified v250 formatter.
     */
    private static void installEnhancedNameHighlightHook(ClassLoader classLoader) {
        final String className =
                "uch";
        final String methodName = "c";
        try {
            Class<?> utility = Class.forName(className, false, classLoader);
            int installed = 0;
            for (Method method : utility.getDeclaredMethods()) {
                if (!methodName.equals(method.getName()) ||
                        !CharSequence.class.isAssignableFrom(method.getReturnType())) continue;
                Class<?>[] types = method.getParameterTypes();
                int stringCount = 0;
                boolean hasContext = false;
                for (Class<?> type : types) {
                    if (type == String.class) stringCount++;
                    if (Context.class.isAssignableFrom(type)) hasContext = true;
                }
                if (stringCount < 2 || !hasContext) {
                    logI("[HIGHLIGHT] discovered unsupported overload: " +
                            method.toGenericString());
                    continue;
                }
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.hasThrowable() || param.args == null) return;
                            Context context = null;
                            String query = null;
                            String name = null;
                            for (Object arg : param.args) {
                                if (arg instanceof Context) context = (Context) arg;
                            }
                            for (Object arg : param.args) {
                                if (!(arg instanceof String)) continue;
                                String value = (String) arg;
                                if (isT9Query(value)) query = value;
                                else if (containsHan(value)) name = value;
                            }
                            Object result = param.getResult();
                            if (context == null || query == null || name == null ||
                                    !(result instanceof CharSequence)) return;
                            CharSequence highlighted = ChineseT9Hook.createGoogleHighlightedName(
                                    query, name, context, (CharSequence) result);
                            if (highlighted != result && highlighted instanceof SpannableString) {
                                param.setResult(highlighted);
                                logI("[HIGHLIGHT] applied Chinese T9 bold spans; query=[" +
                                        query + "], name=[" + name + "], method=" +
                                        method.toGenericString());
                            }
                        } catch (Throwable t) {
                            logError("[HIGHLIGHT] formatting failed; native result preserved", t);
                        }
                    }
                })) installed++;
                logI("[HIGHLIGHT] hooked Google enhanced formatter: " +
                        method.toGenericString());
            }
            logI("[HIGHLIGHT] enhanced formatter hooks installed=" + installed);
        } catch (ClassNotFoundException missing) {
            logI("[HIGHLIGHT] Google enhanced formatter class not found: " + className);
        } catch (Throwable t) {
            logError("[HIGHLIGHT] unable to install Google enhanced formatter hook", t);
        }
    }

    /**
     * The target APK does not expose the AOSP EnhancedQueryBoldingUtil class under
     * its expected runtime name. Apply spans at the final TextView binding boundary,
     * but only for exact contact names that passed our custom T9 scorer.
     */
    private static void installTextViewHighlightHook() {
        try {
            int installed = 0;
            for (Method setter : TextView.class.getDeclaredMethods()) {
                if (!"setText".equals(setter.getName())) continue;
                Class<?>[] parameterTypes = setter.getParameterTypes();
                if (parameterTypes.length == 0 ||
                        !CharSequence.class.isAssignableFrom(parameterTypes[0])) continue;
                setter.setAccessible(true);
                if (hookOnce(setter, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof TextView) || param.args == null ||
                                    param.args.length < 1 || !(param.args[0] instanceof CharSequence)) {
                                return;
                            }
                            CharSequence original = (CharSequence) param.args[0];
                            String displayText = original.toString();
                            if (!containsHan(displayText)) return;
                            String query = HIGHLIGHT_QUERIES.get(displayText);
                            if (query == null) {
                                String hanOnly = extractHan(displayText);
                                query = HIGHLIGHT_QUERIES.get(hanOnly);
                            }
                            if (query == null) {
                                if (displayText.contains("王圳")) {
                                    logI("[HIGHLIGHT] TextView text seen but no query mapping; text=[" +
                                            displayText + "], viewId=" +
                                            ((TextView) param.thisObject).getId());
                                }
                                return;
                            }
                            TextView view = (TextView) param.thisObject;
                            CharSequence highlighted = ChineseT9Hook.createGoogleHighlightedName(
                                    query, displayText, view.getContext(), original);
                            if (highlighted != original) {
                                param.args[0] = highlighted;
                                logI("[HIGHLIGHT] applied at TextView." + setter.toGenericString() +
                                        "; query=[" + query + "], name=[" + displayText + "]");
                            } else if (displayText.contains("王圳")) {
                                logI("[HIGHLIGHT] mapping found but no spans produced; query=[" +
                                        query + "], name=[" + displayText + "]");
                            }
                        } catch (Throwable t) {
                            logError("[HIGHLIGHT] TextView binding failed; native text preserved", t);
                        }
                    }
                })) installed++;
            }
            logI("[HIGHLIGHT] TextView.setText CharSequence hooks installed=" + installed);
        } catch (Throwable t) {
            logError("[HIGHLIGHT] unable to install TextView.setText hooks", t);
        }
    }

    private static String extractHan(String value) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < value.length();) {
            int codePoint = value.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                result.appendCodePoint(codePoint);
            }
        }
        return result.toString();
    }

    private static void rememberHighlightQuery(String query, String displayName) {
        if (!isT9Query(query) || displayName == null || !containsHan(displayName)) return;
        // Google runs overlapping searches for intermediate dialpad prefixes (for
        // example "9" and "99") on worker threads. Clearing this map whenever a
        // different prefix is scored races those workers and can erase the mapping
        // before the corresponding TextView is bound. Keep per-name mappings instead.
        HIGHLIGHT_QUERIES.put(displayName, query);
        StringBuilder hanOnly = new StringBuilder();
        for (int i = 0; i < displayName.length();) {
            int codePoint = displayName.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                hanOnly.appendCodePoint(codePoint);
            }
        }
        if (hanOnly.length() > 0) HIGHLIGHT_QUERIES.put(hanOnly.toString(), query);
    }

    /**
     * v250: mre.b(String) is DialerDatabaseHelper.getLooseMatches(String).
     * This records the actual database candidates before contact matching/filtering.
     */
    private static void installV250DatabaseResultTraceHook(ClassLoader classLoader) {
        try {
            Class<?> databaseClass = Class.forName("mre", false, classLoader);
            Method method = databaseClass.getDeclaredMethod("b", String.class);
            method.setAccessible(true);
            boolean installed = hookOnce(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.hasThrowable()) return;
                        String query = param.args != null && param.args.length > 0 &&
                                param.args[0] instanceof String ? (String) param.args[0] : "";
                        Object result = param.getResult();
                        int size = result instanceof Collection ? ((Collection<?>) result).size() : -1;
                        StringBuilder sample = new StringBuilder();
                        if (result instanceof Collection) {
                            int shown = 0;
                            for (Object row : (Collection<?>) result) {
                                if (shown++ >= 5) break;
                                if (sample.length() > 0) sample.append(" || ");
                                sample.append(String.valueOf(row));
                            }
                        }
                        logI("[V250-DB] getLooseMatches query=[" + query +
                                "], resultType=" + typeName(result) +
                                ", size=" + size + ", sample=" + sample);
                    } catch (Throwable t) {
                        logError("[V250-DB] result trace failed", t);
                    }
                }
            });
            logI("[V250-DB] " + (installed ? "hook installed: " : "hook already installed: ") +
                    method.toGenericString());
        } catch (Throwable t) {
            logError("[V250-DB] unable to hook mre.b(String) getLooseMatches", t);
        }
    }

    private static void installNameIndexHook(ClassLoader classLoader) {
        try {
            Class<?> targetClass = Class.forName(INDEX_CLASS, false, classLoader);
            logI("[INDEX] target class found: " + targetClass.getName());
            Method targetMethod = targetClass.getDeclaredMethod(
                    "l", Context.class, String.class);
            if (targetMethod.getReturnType() != String.class) {
                throw new NoSuchMethodException("Unexpected return type: " +
                        targetMethod.toGenericString());
            }
            targetMethod.setAccessible(true);
            boolean installed = hookOnce(targetMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    long callNumber = INDEX_CALL_COUNT.incrementAndGet();
                    try {
                        Throwable failure = param.getThrowable();
                        if (failure != null) {
                            logError("[INDEX] original method threw; result preserved, call=" +
                                    callNumber, failure);
                            return;
                        }
                        if (param.args == null || param.args.length < 2 ||
                                !(param.args[1] instanceof String)) {
                            logI("[INDEX] skipped malformed arguments, call=" + callNumber);
                            return;
                        }

                        String name = (String) param.args[1];
                        Object originalObject = param.getResult();
                        if (!(originalObject instanceof String)) {
                            logI("[INDEX] skipped non-String original result, call=" +
                                    callNumber + ", nameLength=" + name.length() +
                                    ", resultType=" + typeName(originalObject));
                            return;
                        }
                        if (!containsHan(name)) {
                            logI("[INDEX] skipped non-Han name, call=" + callNumber +
                                    ", nameLength=" + name.length());
                            return;
                        }

                        String originalIndex = (String) originalObject;
                        Set<String> digitsVariants = makeT9Variants(name, (Context) param.args[0]);
                        if (digitsVariants.isEmpty()) {
                            logI("[INDEX] skipped: no valid pinyin T9 variants, call=" +
                                    callNumber + ", nameLength=" + name.length());
                            return;
                        }

                        // Google Dialer's name index is token-oriented: the matcher is
                        // never called if the query token is absent from this index.
                        // A complete T9 variant alone is insufficient for progressive
                        // input on builds where the index lookup does not do prefix scans.
                        // Add each progressive prefix as its own dollar-encoded token.
                        LinkedHashSet<String> indexTerms = new LinkedHashSet<>();
                        int prefixTerms = 0;
                        final int MAX_INDEX_PREFIX_TERMS = 1024;
                        for (String digits : digitsVariants) {
                            if (digits == null || digits.isEmpty()) continue;
                            indexTerms.add(encodeDollarSeparated(digits));
                            int maxPrefix = Math.min(digits.length(), 24);
                            for (int length = 1; length <= maxPrefix; length++) {
                                String prefixTerm = encodeDollarSeparated(
                                        digits.substring(0, length));
                                if (indexTerms.add(prefixTerm)) {
                                    prefixTerms++;
                                    if (prefixTerms >= MAX_INDEX_PREFIX_TERMS) break;
                                }
                            }
                            if (prefixTerms >= MAX_INDEX_PREFIX_TERMS) break;
                        }

                        List<String> additions = new ArrayList<>();
                        for (String term : indexTerms) {
                            if (!originalIndex.contains(term)) additions.add(term);
                        }
                        if (additions.isEmpty()) {
                            logI("[INDEX] skipped duplicate extension, call=" + callNumber +
                                    ", nameLength=" + name.length() +
                                    ", prefixTerms=" + prefixTerms);
                            return;
                        }

                        String extension = join(additions, "|");
                        String result = originalIndex.isEmpty()
                                ? extension : originalIndex + "|" + extension;
                        boolean has74369Prefix = indexTerms.contains(
                                encodeDollarSeparated("74369"));
                        boolean has3848264Prefix = indexTerms.contains(
                                encodeDollarSeparated("3848264"));
                        if (name.contains("深圳") || name.contains("父皇") ||
                                name.contains("王圳")) {
                            logI("[INDEX-PREFIX] name=[" + name +
                                    "], has74369=" + has74369Prefix +
                                    ", has3848264=" + has3848264Prefix +
                                    ", terms=" + indexTerms.size());
                        }
                        logI("[INDEX] call=" + callNumber + ", nameLength=" + name.length() +
                                ", variantCount=" + digitsVariants.size() +
                                ", prefixTerms=" + prefixTerms +
                                ", indexTermCount=" + additions.size() +
                                ", resultLength=" + result.length());
                        param.setResult(result);
                    } catch (Throwable t) {
                        logError("[INDEX] extension failed; original result preserved, call=" +
                                callNumber, t);
                    }
                }
            });
            logI("[INDEX] " + (installed ? "hook installed: " : "hook already installed: ") +
                    targetMethod.toGenericString());
        } catch (Throwable t) {
            logError("[INDEX] hook installation failed for " + INDEX_CLASS +
                    ".l(Context, String): String", t);
        }
    }

    private static void installNameMatcherHook(ClassLoader classLoader) {
        try {
            Class<?> targetClass = Class.forName(MATCHER_CLASS, false, classLoader);
            logI("[MATCHER] target class found: " + targetClass.getName());
            Method targetMethod = targetClass.getDeclaredMethod(
                    "e", String.class, String.class, Context.class);
            if (targetMethod.getReturnType() != boolean.class ||
                    !Modifier.isStatic(targetMethod.getModifiers())) {
                throw new NoSuchMethodException("Expected public static boolean e(" +
                        "String, String, Context): " + targetMethod.toGenericString());
            }
            targetMethod.setAccessible(true);
            boolean installed = hookOnce(targetMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    long callNumber = MATCH_CALL_COUNT.incrementAndGet();
                    try {
                        Throwable failure = param.getThrowable();
                        if (failure != null) {
                            logError("[MATCHER] original method threw; native result preserved, call=" +
                                    callNumber, failure);
                            return;
                        }
                        // Temporary diagnostic trace for the exact prefixes reported by the user.
                        // Log before the native-true early return so we can tell whether the
                        // target contact reaches this matcher at all.
                        if (param.args != null && param.args.length == 3 &&
                                param.args[0] instanceof String &&
                                param.args[1] instanceof String) {
                            String traceQuery = (String) param.args[0];
                            if ("9264".equals(traceQuery) || "9436".equals(traceQuery) ||
                                    "942".equals(traceQuery) || "99".equals(traceQuery) ||
                                    "7436".equals(traceQuery) || "74369".equals(traceQuery) ||
                                    "3848".equals(traceQuery) || "38482".equals(traceQuery) ||
                                    "384826".equals(traceQuery) || "3848264".equals(traceQuery)) {
                                String traceName = (String) param.args[1];
                                logI("[TRACE] query=[" + traceQuery + "], name=[" +
                                        traceName + "], thread=" +
                                        Thread.currentThread().getName());
                                if (isTraceContact(traceName)) {
                                }
                            }
                        }

                        Object nativeObject = param.getResult();
                        if (!(nativeObject instanceof Boolean)) {
                            logI("[MATCHER] skipped non-boolean result, call=" + callNumber +
                                    ", resultType=" + typeName(nativeObject));
                            return;
                        }
                        boolean nativeResult = (Boolean) nativeObject;
                        if (nativeResult) {
                            logI("[MATCHER] call=" + callNumber +
                                    ", native=true, custom=skipped-native-true");
                            return;
                        }
                        if (param.args == null || param.args.length != 3 ||
                                !(param.args[0] instanceof String) ||
                                !(param.args[1] instanceof String) ||
                                !(param.args[2] instanceof Context)) {
                            logI("[MATCHER] call=" + callNumber +
                                    ", native=false, custom=skipped-invalid-arguments");
                            return;
                        }

                        String query = (String) param.args[0];
                        String name = (String) param.args[1];
                        if (!containsHan(name)) {
                            logI("[MATCHER] call=" + callNumber +
                                    ", native=false, custom=skipped-non-Han-name, nameLength=" +
                                    name.length());
                            return;
                        }
                        if (!isT9Query(query)) {
                            logI("[MATCHER] call=" + callNumber +
                                    ", native=false, custom=skipped-invalid-query, query=[" +
                                    query + "], nameLength=" + name.length());
                            return;
                        }

                        // Use the same canonical matcher as the result scorer. Previously
                        // this hook used makeT9Variants() while the scorer independently
                        // used findT9ScoreMatch(); the two candidate builders could disagree,
                        // allowing a contact into Google's candidate list that the scorer
                        // immediately rejected (or excluding a valid mixed/initial match).
                        T9ScoreMatch match = findT9ScoreMatch(
                                name, query, (Context) param.args[2]);
                        if (match != null) {
                            rememberHighlightQuery(query, name);
                            logI("[MATCHER] call=" + callNumber + ", query=[" + query +
                                    "], name=[" + name + "], native=false, custom=matched" +
                                                                        ", matchType=" + match.type + ", t9Prefix=[" + match.digits + "]");
                            param.setResult(true);
                        } else {
                            logI("[MATCHER] call=" + callNumber + ", query=[" + query +
                                    "], name=[" + name + "], native=false, custom=no-match");
                        }

                    } catch (Throwable t) {
                        logError("[MATCHER] custom matching failed; native result preserved, call=" +
                                callNumber, t);
                    }
                }
            });
            logI("[MATCHER] " + (installed ? "hook installed: " : "hook already installed: ") +
                    targetMethod.toGenericString());
        } catch (Throwable t) {
            logError("[MATCHER] hook installation failed for " + MATCHER_CLASS +
                    ".e(String, String, Context): boolean", t);
        }
    }

    /**
     * Trace the methods seen immediately above tkx.f() in the captured Google Dialer
     * call stack. This does not alter arguments or return values; it only records the
     * results as the call unwinds, and only after the target contact has reached tkx.f().
     */
    private static void installPipelineTraceHooks(ClassLoader classLoader) {
        // These methods run on different executors and are not a single synchronous
        // call chain. Log each invocation independently; never inherit a contact marker.
        String[][] targets = {
                {"ldn", "apply"}, {"ahwv", "apply"}, {"ajge", "d"},
                {"ajgf", "run"}, {"abwm", "run"}, {"aizr", "run"},
                {"abbg", "run"}, {"gtt", "run"}, {"abxq", "run"}
        };
        for (String[] target : targets) {
            try {
                Class<?> clazz = Class.forName(target[0], false, classLoader);
                int installed = 0;
                for (Method method : clazz.getDeclaredMethods()) {
                    if (!method.getName().equals(target[1])) continue;
                    method.setAccessible(true);
                    if (hookOnce(method, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            Object[] args = param.args;
                            if (!containsRelevantContact(args)) return;
                            long id = PIPE_CALL_COUNT.incrementAndGet();
                            param.setObjectExtra("ct9_pipe_id", Long.valueOf(id));
                            logI("[PIPE-CALL] id=" + id + ", thread=" + threadLabel() +
                                    ", method=" + method.toGenericString() +
                                    ", this=" + objectIdentity(param.thisObject) +
                                    ", args=[" + describeArgs(args, 2200) + "]");
                        }
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Object marker = param.getObjectExtra("ct9_pipe_id");
                            if (!(marker instanceof Long)) return;
                            Object result = null;
                            try { result = param.getResult(); } catch (Throwable ignored) { }
                            String resultText = safeDescribe(result, 2600);
                            if (result != null && "aipz".equals(typeName(result)) &&
                                    isTraceContact(resultText)) {
                                trackResultList(result);
                            }
                            logI("[PIPE-RETURN] id=" + marker + ", thread=" + threadLabel() +
                                    ", method=" + method.toGenericString() +
                                    ", result=" + objectIdentity(result) +
                                    ", result=[" + resultText + "]" +
                                    (param.hasThrowable() ? ", throwable=" + safeDescribe(param.getThrowable(), 500) : ""));
                        }
                    })) installed++;
                }
                logI("[PIPE] " + target[0] + "." + target[1] + " hooks installed=" + installed);
            } catch (Throwable t) {
                logError("[PIPE] caller hook unavailable: " + target[0] + "." + target[1], t);
            }
        }
    }

    private static String threadLabel() {
        Thread thread = Thread.currentThread();
        return thread.getName() + "#" + thread.getId();
    }

    private static String objectIdentity(Object value) {
        return typeName(value) + "#" + (value == null ? 0 : System.identityHashCode(value));
    }

    private static boolean containsRelevantContact(Object[] values) {
        if (values == null) return false;
        for (Object value : values) {
            if (value == null) continue;
            String text = safeDescribe(value, 1800);
            if (isTraceContact(text) || "aipz".equals(typeName(value))) return true;
        }
        return false;
    }

    private static void trackResultList(Object result) {
        if (result == null) return;
        synchronized (TRACED_RESULTS) {
            if (TRACED_RESULTS.size() >= 128) TRACED_RESULTS.clear();
            TRACED_RESULTS.add(result);
        }
        logI("[RESULT-LIST] tracked=" + objectIdentity(result));
    }


    /**
     * aipz is the immutable list returned by the Google Dialer search pipeline.
     * Observe reads from the exact instance containing any named test contact
     * (Wang Zhen, Shenzhen contacts, Father Huang, or Jiaye Property) so that
     * the adapter/consumer path is traced for all reported examples.
     */
    private static boolean isTraceContact(String value) {
        if (value == null) return false;
        return value.contains("王圳") || value.contains("深圳") ||
                value.contains("父皇") || value.contains("嘉业物业");
    }

    private static void installResultListAccessHooks(ClassLoader classLoader) {
        try {
            Class<?> listClass = Class.forName("aipz", false, classLoader);
            int installed = 0;
            for (Method method : listClass.getDeclaredMethods()) {
                final String methodName = method.getName();
                final boolean isGet = "get".equals(methodName) &&
                        method.getParameterTypes().length == 1 &&
                        method.getParameterTypes()[0] == int.class;
                final boolean isSize = "size".equals(methodName) &&
                        method.getParameterTypes().length == 0;
                if (!isGet && !isSize) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!TRACED_RESULTS.contains(param.thisObject)) return;
                        StringBuilder stack = new StringBuilder();
                        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
                        int written = 0;
                        for (StackTraceElement frame : frames) {
                            String cls = frame.getClassName();
                            if (cls.contains("xposed") || cls.contains("Xposed")) continue;
                            if (written++ >= 10) break;
                            if (stack.length() > 0) stack.append(" <- ");
                            stack.append(cls).append(".").append(frame.getMethodName());
                        }
                        if (isGet) {
                            Object item = null;
                            try { item = param.getResult(); } catch (Throwable ignored) { }
                            String itemText = String.valueOf(item);
                            logI("[RESULT-READ] get index=" +
                                    (param.args != null && param.args.length > 0 ? param.args[0] : "?") +
                                    ", listIdentity=" + System.identityHashCode(param.thisObject) +
                                    ", item=[" + itemText + "], caller=[" + stack + "]");
                        } else {
                            logI("[RESULT-READ] size=" + param.getResult() +
                                    ", listIdentity=" + System.identityHashCode(param.thisObject) +
                                    ", caller=[" + stack + "]");
                        }
                    }
                })) installed++;
            }
            logI("[RESULT-READ] aipz access hooks installed=" + installed);
        } catch (Throwable t) {
            logError("[RESULT-READ] unable to hook aipz list access", t);
        }
    }


    /**
     * The result list is enumerated from tgd.apply (seen in RESULT-READ stacks).
     * Trace that transformation to learn whether Google Dialer turns the list
     * into an empty/filtered value before the UI adapter receives it.
     */
    private static void installResultTransformHook(ClassLoader classLoader) {
        try {
            Class<?> transformClass = Class.forName("tgd", false, classLoader);
            int installed = 0;
            for (Method method : transformClass.getDeclaredMethods()) {
                if (!"apply".equals(method.getName()) || method.getParameterTypes().length != 1) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        Object input = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        String inputText = safeDescribe(input, 2200);
                        long id = TRANSFORM_CALL_COUNT.incrementAndGet();
                        param.setObjectExtra("ct9_transform_id", Long.valueOf(id));
                        logI("[RESULT-TRANSFORM-BEFORE] id=" + id + ", thread=" + threadLabel() +
                                ", method=" + method.toGenericString() +
                                ", input=" + objectIdentity(input) + ", input=[" + inputText + "]");
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Object marker = param.getObjectExtra("ct9_transform_id");
                        if (!(marker instanceof Long)) return;
                        Object input = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        Object output = null;
                        try { output = param.getResult(); } catch (Throwable ignored) { }
                        String outputText = safeDescribe(output, 3000);
                        if (output != null && "aipz".equals(typeName(output)) && isTraceContact(outputText)) {
                            trackResultList(output);
                        }
                        logI("[RESULT-TRANSFORM-AFTER] id=" + marker + ", thread=" + threadLabel() +
                                ", method=" + method.toGenericString() +
                                ", input=" + objectIdentity(input) +
                                ", output=" + objectIdentity(output) +
                                ", output=[" + outputText + "]" +
                                (param.hasThrowable() ? ", throwable=" + safeDescribe(param.getThrowable(), 500) : ""));
                    }
                })) installed++;
            }
            logI("[RESULT-TRANSFORM] tgd.apply hooks installed=" + installed);
        } catch (Throwable t) {
            logError("[RESULT-TRANSFORM] unable to hook tgd.apply", t);
        }
    }


    /**
     * xkx.aE(List, List, lvw) is the concrete consumer seen in the stack while
     * it iterates the transformed aipz result list. Log its inputs and return
     * value after the call, without changing either.
     */
    private static void installResultConsumerHook(ClassLoader classLoader) {
        try {
            Class<?> consumerClass = Class.forName("xkx", false, classLoader);
            int installed = 0;
            for (Method method : consumerClass.getDeclaredMethods()) {
                if (!"aE".equals(method.getName()) || method.getParameterTypes().length != 3) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        long id = CONSUMER_CALL_COUNT.incrementAndGet();
                        param.setObjectExtra("ct9_consumer_id", Long.valueOf(id));
                        logI("[RESULT-CONSUMER-BEFORE] id=" + id + ", thread=" + threadLabel() +
                                ", method=" + method.toGenericString() +
                                ", this=" + objectIdentity(param.thisObject) +
                                ", args=[" + describeArgs(param.args, 3600) + "]");
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Object marker = param.getObjectExtra("ct9_consumer_id");
                        if (!(marker instanceof Long)) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        String resultText = safeDescribe(result, 3600);
                        if (result != null && "aipz".equals(typeName(result)) && isTraceContact(resultText)) {
                            trackResultList(result);
                        }
                        logI("[RESULT-CONSUMER-AFTER] id=" + marker + ", thread=" + threadLabel() +
                                ", method=" + method.toGenericString() +
                                ", result=" + objectIdentity(result) +
                                ", result=[" + resultText + "]" +
                                (param.hasThrowable() ? ", throwable=" + safeDescribe(param.getThrowable(), 500) : ""));
                    }
                })) installed++;
            }
            logI("[RESULT-CONSUMER] xkx.aE hooks installed=" + installed);
        } catch (Throwable t) {
            logError("[RESULT-CONSUMER] unable to hook xkx.aE", t);
        }
    }


    /**
     * xkx.aE is declared with interface return type ailt, but runtime logs show
     * its concrete result is aipz. Hook the concrete implementation. Skip
     * abstract inherited methods: Xposed rejects those and one rejection used
     * to abort installation before any usable method was hooked.
     */
    private static void installResultCallerTraceHooks(ClassLoader classLoader) {
        String[][] targets = {{"tlc", "call"}, {"ajgn", "call"}, {"ajhb", "a"},
                {"ajig", "run"}, {"abwm", "run"}};
        for (String[] target : targets) {
            try {
                Class<?> clazz = Class.forName(target[0], false, classLoader);
                int installed = 0;
                for (Method method : clazz.getDeclaredMethods()) {
                    if (!target[1].equals(method.getName()) || Modifier.isAbstract(method.getModifiers())) continue;
                    method.setAccessible(true);
                    if (hookOnce(method, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (!containsRelevantContact(param.args)) return;
                            long id = CALLER_CALL_COUNT.incrementAndGet();
                            param.setObjectExtra("ct9_caller_id", Long.valueOf(id));
                            logI("[RESULT-CALLER-BEFORE] id=" + id + ", thread=" + threadLabel() +
                                    ", method=" + method.toGenericString() +
                                    ", this=" + objectIdentity(param.thisObject) +
                                    ", args=[" + describeArgs(param.args, 2400) + "]");
                        }
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Object marker = param.getObjectExtra("ct9_caller_id");
                            if (!(marker instanceof Long)) return;
                            Object result = null;
                            try { result = param.getResult(); } catch (Throwable ignored) { }
                            logI("[RESULT-CALLER-AFTER] id=" + marker + ", thread=" + threadLabel() +
                                    ", method=" + method.toGenericString() +
                                    ", result=" + objectIdentity(result) +
                                    ", result=[" + safeDescribe(result, 2600) + "]" +
                                    ", fields=[" + describeObjectFields(result, 1600) + "]" +
                                    (param.hasThrowable() ? ", throwable=" + safeDescribe(param.getThrowable(), 500) : ""));
                        }
                    })) installed++;
                }
                logI("[RESULT-CALLER] " + target[0] + "." + target[1] + " hooks installed=" + installed);
            } catch (Throwable t) {
                logError("[RESULT-CALLER] unable to hook " + target[0] + "." + target[1], t);
            }
        }
    }


    /**
     * Google Dialer 250.0.1037633866 scoring path. DEX call-site analysis shows
     * Lubx.call() invokes aqdu.i(Context, String, String, ArrayList).
     * The custom score override is applied to the exact verified signature.
     */
    private static void installResultScoringTraceHooks(ClassLoader classLoader) {
        try {
            Class<?> scoringClass = Class.forName("aqdu", false, classLoader);
            int installed = 0;
            for (Method method : scoringClass.getDeclaredMethods()) {
                String name = method.getName();
                if (!"i".equals(name)) continue;
                // v250 score helper:
                // static int aqdu.i(Context, String displayName, String query, ArrayList)
                // Do not alter unrelated overloads or other score helpers.
                {
                    Class<?>[] p = method.getParameterTypes();
                    if (method.getReturnType() != int.class || p.length != 4 ||
                            p[0] != Context.class || p[1] != String.class ||
                            p[2] != String.class || p[3] != ArrayList.class) continue;
                }
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }

                        // Google Dialer's native scorer does not know about the custom
                        // Chinese T9 variants. Apply our stable Chinese-name tiers whenever
                        // the custom matcher recognizes the query, not only when Google's
                        // score is negative. Otherwise a native nonnegative score can leave
                        // initials/mixed matches inconsistently ranked against full pinyin.
                        // Tiers: full pinyin=0, initials=1, mixed full/initials=2.
                        // Non-Han names and Chinese names with no custom T9 hit retain
                        // Google's native score unchanged.
                        if ("i".equals(method.getName()) && result instanceof Integer &&
                                param.args != null && param.args.length == 4 &&
                                param.args[0] instanceof Context &&
                                param.args[1] instanceof String &&
                                param.args[2] instanceof String) {
                            Context context = (Context) param.args[0];
                            String displayName = (String) param.args[1];
                            String query = (String) param.args[2];
                            int nativeScore = ((Integer) result).intValue();
                            if (containsHan(displayName) && isT9Query(query)) {
                                try {
                                    T9ScoreMatch match = findT9ScoreMatch(displayName, query, context);
                                    if (match != null) {
                                        int customRank = match.rank;
                                        param.setResult(customRank);
                                        result = customRank;
                                        rememberHighlightQuery(query, displayName);
                                        logI("[RESULT-SCORE] OVERRIDE customT9=true, query=[" +
                                                query + "], name=[" + displayName +
                                                "], matchedPrefix=[" + match.digits +
                                                "], matchType=" + match.type +
                                                ", native=" + nativeScore + ", override=" + customRank);
                                    } else if (displayName.length() <= 48) {
                                        logI("[RESULT-SCORE] NO-CUSTOM-HIT query=[" + query +
                                                "], name=[" + displayName +
                                                "], native=" + nativeScore);
                                    }
                                } catch (Throwable t) {
                                    logError("[RESULT-SCORE] custom score override failed; native score preserved", t);
                                }
                            }
                        }
                    }
                })) installed++;
            }
            logI("[RESULT-SCORE] aqdu.h/i hooks installed=" + installed);
        } catch (Throwable t) {
            logError("[RESULT-SCORE] unable to hook aqdu.h/i", t);
        }
    }

    private static final class T9ScoreMatch {
        final int rank;
        final String type;
        final String digits;
        T9ScoreMatch(int rank, String type, String digits) {
            this.rank = rank;
            this.type = type;
            this.digits = digits;
        }
    }

    /**
     * Match Google Dialer names using the same token-prefix rules as AOSP
     * SmartDialPrefix.generateNamePrefixes().
     *
     * AOSP indexes every suffix-token combination (last token, previous+last,
     * ... full name), then adds initial+suffix combinations. The previous
     * Google-only implementation instead tried a small set of whole-name
     * masks; it could not match a later token by itself (e.g. 9436 for
     * "wang zhen") and did not reproduce AOSP's first/last-token initial rules.
     */
    private static T9ScoreMatch findT9ScoreMatch(String name, String query, Context context) {
        Set<String> variants = ChineseT9Hook.makePinyinVariants(name, context);
        T9ScoreMatch bestFullMatch = null;
        T9ScoreMatch bestInitialsMatch = null;
        T9ScoreMatch bestMixedMatch = null;
        Set<String> compactInitialForms = new LinkedHashSet<>();
        for (String variant : variants) {
            if (variant == null) continue;
            String normalized = variant.toLowerCase(Locale.ROOT).trim();
            if (!normalized.matches(".*\\s+.*")) continue;
            String[] words = normalized.split("[^a-z0-9]+");
            StringBuilder initials = new StringBuilder();
            for (String word : words) {
                if (word.isEmpty()) continue;
                String digits = toT9Digits(word);
                if (digits != null && !digits.isEmpty()) initials.append(digits.charAt(0));
            }
            if (initials.length() > 0) compactInitialForms.add(initials.toString());
        }

        for (String variant : variants) {
            if (variant == null || variant.isEmpty()) continue;
            String normalized = variant.toLowerCase(Locale.ROOT).trim();
            if (normalized.isEmpty()) continue;

            if (!normalized.matches(".*\\s+.*")) {
                String digits = toT9Digits(normalized);
                if (digits != null && !digits.isEmpty() && digits.startsWith(query)) {
                    if (compactInitialForms.contains(digits)) {
                        if (bestInitialsMatch == null) {
                            bestInitialsMatch = new T9ScoreMatch(1, "initials", digits);
                        }
                    } else if (bestFullMatch == null) {
                        bestFullMatch = new T9ScoreMatch(0, "full", digits);
                    }
                }
                continue;
            }

            String[] words = normalized.split("[^a-z0-9]+");
            List<String> wordDigits = new ArrayList<>();
            for (String word : words) {
                if (word.isEmpty()) continue;
                String digits = toT9Digits(word);
                if (digits != null && !digits.isEmpty()) wordDigits.add(digits);
            }
            if (wordDigits.isEmpty()) continue;

            // Port of AOSP SmartDialPrefix.generateNamePrefixes():
            // 1) all continuous full-token suffix combinations;
            // 2) initials from the first two and last two tokens combined
            //    with those suffix combinations.
            List<String> aospPrefixes = generateAospNamePrefixes(wordDigits);
            int fullPrefixCount = wordDigits.size();
            for (int i = 0; i < aospPrefixes.size(); i++) {
                String prefix = aospPrefixes.get(i);
                if (prefix == null || !prefix.startsWith(query)) continue;
                if (i < fullPrefixCount) {
                    if (bestFullMatch == null) {
                        bestFullMatch = new T9ScoreMatch(0, "full", prefix);
                    }
                } else if (bestMixedMatch == null) {
                    bestMixedMatch = new T9ScoreMatch(2, "mixed", prefix);
                }
            }
        }

        if (bestFullMatch != null) return bestFullMatch;
        if (bestInitialsMatch != null) return bestInitialsMatch;
        return bestMixedMatch;
    }

    /** Exact token-combination logic from AOSP SmartDialPrefix (2 first/last initials). */
    private static List<String> generateAospNamePrefixes(List<String> indexTokens) {
        List<String> result = new ArrayList<>();
        if (indexTokens == null || indexTokens.isEmpty()) return result;

        StringBuilder fullNameToken = new StringBuilder();
        for (int i = indexTokens.size() - 1; i >= 0; i--) {
            fullNameToken.insert(0, indexTokens.get(i));
            result.add(fullNameToken.toString());
        }

        List<String> fullNames = new ArrayList<>();
        fullNames.add(indexTokens.get(indexTokens.size() - 1));
        final int recursiveNameStart = result.size();
        int recursiveNameEnd = result.size();
        for (int i = indexTokens.size() - 2; i >= 0; i--) {
            if ((i >= indexTokens.size() - 2) || (i < 2)) {
                String initial = indexTokens.get(i).substring(0, 1);
                for (int j = 0; j < fullNames.size(); j++) {
                    result.add(initial + fullNames.get(j));
                }
                for (int j = recursiveNameStart; j < recursiveNameEnd; j++) {
                    result.add(initial + result.get(j));
                }
                recursiveNameEnd = result.size();
                String currentFullName = fullNames.get(fullNames.size() - 1);
                fullNames.add(indexTokens.get(i) + currentFullName);
            }
        }
        return result;
    }

    private static String describeObjectFields(Object object, int maxChars) {
        if (object == null) return "null";
        StringBuilder out = new StringBuilder();
        Class<?> current = object.getClass();
        int count = 0;
        while (current != null && current != Object.class && count < 24) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(object);
                    if (out.length() > 0) out.append(", ");
                    out.append(current.getSimpleName()).append(".").append(field.getName())
                            .append(":").append(field.getType().getSimpleName()).append("=")
                            .append(safeDescribe(value, 320));
                    if (out.length() >= maxChars) return out.substring(0, maxChars) + "...";
                } catch (Throwable t) {
                    if (out.length() > 0) out.append(", ");
                    out.append(field.getName()).append("=<").append(t.getClass().getSimpleName()).append(">");
                }
            }
            current = current.getSuperclass();
            count++;
        }
        return out.toString();
    }

    private static void installGroupedResultAccessHooks(ClassLoader classLoader) {
        try {
            Class<?> groupedClass = Class.forName("aipz", false, classLoader);
            Set<Method> candidates = new LinkedHashSet<>();
            Class<?> current = groupedClass;
            while (current != null && current != Object.class) {
                for (Method method : current.getDeclaredMethods()) {
                    if (Modifier.isAbstract(method.getModifiers())) continue;
                    String name = method.getName();
                    Class<?>[] params = method.getParameterTypes();
                    boolean relevant =
                            ("get".equals(name) && params.length == 1 && params[0] == int.class) ||
                            ("size".equals(name) && params.length == 0) ||
                            ("iterator".equals(name) && params.length == 0) ||
                            ("toArray".equals(name) && params.length == 0);
                    if (relevant) candidates.add(method);
                }
                current = current.getSuperclass();
            }

            int installed = 0;
            for (Method method : candidates) {
                if (Modifier.isAbstract(method.getModifiers())) continue;
                method.setAccessible(true);
                final String methodName = method.getName();
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!TRACED_RESULTS.contains(param.thisObject)) return;
                        Object value = null;
                        try { value = param.getResult(); } catch (Throwable ignored) { }
                        StringBuilder caller = new StringBuilder();
                        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
                        int count = 0;
                        for (StackTraceElement frame : frames) {
                            String cls = frame.getClassName();
                            if (cls.contains("xposed") || cls.contains("Xposed")) continue;
                            if (count++ >= 14) break;
                            if (caller.length() > 0) caller.append(" <- ");
                            caller.append(cls).append(".").append(frame.getMethodName());
                        }
                        logI("[RESULT-GROUP-READ] method=" + methodName +
                                ", index=" + (param.args != null && param.args.length > 0
                                        ? String.valueOf(param.args[0]) : "-") +
                                ", objectIdentity=" + System.identityHashCode(param.thisObject) +
                                ", valueType=" + typeName(value) +
                                ", value=[" + safeDescribe(value, 2600) + "]" +
                                ", caller=[" + caller + "]");
                    }
                })) installed++;
            }
            logI("[RESULT-GROUP-READ] aipz hooks installed=" + installed +
                    ", candidates=" + candidates.size() +
                    ", concreteClass=" + groupedClass.getName());
        } catch (Throwable t) {
            logError("[RESULT-GROUP-READ] unable to hook aipz concrete result", t);
        }
    }
    private static String describeArgs(Object[] args, int maxLength) {
        if (args == null) return "null";
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) out.append(", ");
            out.append(i).append(":").append(safeDescribe(args[i], 900));
            if (out.length() >= maxLength) break;
        }
        if (out.length() > maxLength) out.setLength(maxLength);
        return out.append("]").toString();
    }

    private static String safeDescribe(Object value, int maxLength) {
        if (value == null) return "null";
        String text;
        try {
            text = String.valueOf(value);
        } catch (Throwable t) {
            return "<toString threw " + t.getClass().getSimpleName() + ">";
        }
        if (text.length() > maxLength) {
            return text.substring(0, maxLength) + "...<truncated>";
        }
        return text;
    }

    private static boolean hookOnce(Method method, XC_MethodHook callback) {
        synchronized (HOOKED_METHODS) {
            if (HOOKED_METHODS.contains(method)) {
                logI("Hook already installed: " + method.toGenericString());
                return false;
            }
            XposedBridge.hookMethod(method, callback);
            HOOKED_METHODS.add(method);
            return true;
        }
    }

    /**
     * Builds Google Dialer's searchable name-index terms using AOSP's exact
     * SmartDialPrefix token-combination rules for every ICU/polyphonic reading.
     * The compact initials form is kept as a separate term because Chinese T9
     * transliteration produces a single compact string for names without spaces.
     */
    private static Set<String> makeT9Variants(String name, Context context) {
        Set<String> output = new LinkedHashSet<>();
        Set<String> pinyinVariants = ChineseT9Hook.makePinyinVariants(name, context);

        for (String variant : pinyinVariants) {
            if (variant == null || variant.trim().isEmpty()) continue;
            String normalizedVariant = variant.toLowerCase(Locale.ROOT).trim();
            String[] words = normalizedVariant.split("[^a-z0-9]+");
            List<String> wordDigits = new ArrayList<>();
            for (String word : words) {
                if (word.isEmpty()) continue;
                String digits = toT9Digits(word);
                if (digits != null && !digits.isEmpty()) wordDigits.add(digits);
            }
            if (wordDigits.isEmpty()) continue;

            StringBuilder full = new StringBuilder();
            StringBuilder initials = new StringBuilder();
            for (String word : wordDigits) {
                full.append(word);
                initials.append(word.charAt(0));
            }
            addValidVariant(output, full.toString());
            if (wordDigits.size() > 1) addValidVariant(output, initials.toString());

            if (normalizedVariant.matches(".*\\s+.*")) {
                for (String prefix : generateAospNamePrefixes(wordDigits)) {
                    addValidVariant(output, prefix);
                }
            }
        }
        return output;
    }

    private static void addValidVariant(Set<String> output, String digits) {
        if (digits != null && !digits.isEmpty() && digits.matches("[2-9]+")) {
            output.add(digits);
        }
    }

    private static String toT9Digits(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') {
                result.append(t9Digit(c));
            } else if (c >= '2' && c <= '9') {
                result.append(c);
            } else {
                return null;
            }
        }
        return result.toString();
    }

    private static char t9Digit(char c) {
        if (c >= 'a' && c <= 'c') return '2';
        if (c >= 'd' && c <= 'f') return '3';
        if (c >= 'g' && c <= 'i') return '4';
        if (c >= 'j' && c <= 'l') return '5';
        if (c >= 'm' && c <= 'o') return '6';
        if (c >= 'p' && c <= 's') return '7';
        if (c >= 't' && c <= 'v') return '8';
        return '9';
    }

    private static String encodeDollarSeparated(String digits) {
        StringBuilder encoded = new StringBuilder(digits.length() * 2);
        for (int i = 0; i < digits.length(); i++) {
            encoded.append('$').append(digits.charAt(i));
        }
        return encoded.toString();
    }

    private static boolean isT9Query(String query) {
        if (query == null || query.isEmpty()) return false;
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c < '2' || c > '9') return false;
        }
        return true;
    }

    private static String join(List<String> values, String separator) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append(separator);
            result.append(value);
        }
        return result.toString();
    }

    private static boolean containsHan(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length();) {
            int codePoint = value.codePointAt(i);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }

    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }

    private static void logI(String message) {
        XposedBridge.log("[" + TAG + "] " + message);
        Log.i(TAG, message);
    }

    private static void logError(String message, Throwable t) {
        String stack = Log.getStackTraceString(t);
        XposedBridge.log("[" + TAG + "] ERROR: " + message + "\n" + stack);
        Log.e(TAG, message, t);
    }
}
