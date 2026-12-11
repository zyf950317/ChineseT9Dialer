package dev.chatgpt.chineset9dialer;

import android.content.Context;
import android.database.Cursor;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Google Dialer hooks kept independent from the AOSP Dialer branch. */
public final class GoogleDialerHook {
    private static final String TAG = "ChineseT9-Google";
    private static final String INDEX_CLASS = "aeqm";
    private static final String MATCHER_CLASS = "tkx";
    private static final int MAX_T9_VARIANTS = 64;
    private static final AtomicLong INDEX_CALL_COUNT = new AtomicLong();
    private static final AtomicLong MATCH_CALL_COUNT = new AtomicLong();
    // Search work may cross executor threads. A ThreadLocal loses the trace at that
    // boundary, so diagnostics use a short-lived process-wide marker instead.
    private static volatile String PIPELINE_TRACE;
    private static volatile long PIPELINE_TRACE_AT;
    private static final long PIPELINE_TRACE_TTL_MS = 15_000L;
    private static final ThreadLocal<String> RESULT_TRANSFORM_TRACE = new ThreadLocal<>();
    private static final ThreadLocal<String> RESULT_CONSUMER_TRACE = new ThreadLocal<>();
    private static final Set<Method> HOOKED_METHODS = new LinkedHashSet<>();
    private static final Set<Constructor<?>> HOOKED_CONSTRUCTORS =
            Collections.synchronizedSet(new LinkedHashSet<Constructor<?>>());
    // Track the exact merged-lambda instance created by the dialpad search UI.
    // The obfuscated ldn class contains several unrelated lambda implementations;
    // hooking every apply() invocation caused cross-task diagnostic noise.
    private static final Set<Object> DIALPAD_SEARCH_FUNCTIONS = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
    // tlc.call() is the CP2 result aggregator that invokes xkx.aE() synchronously.
    private static final Set<Object> DIALPAD_RESULT_AGGREGATORS = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
    private static final Map<Object, String> DIALPAD_RESULT_AGGREGATOR_QUERIES =
            Collections.synchronizedMap(new IdentityHashMap<Object, String>());
    private static final ThreadLocal<String> DIALPAD_AGGREGATION_TRACE = new ThreadLocal<>();
    // Associate the exact tlf dependency with its dialpad query. Its work may run on executor threads.
    private static final Map<Object, String> TLF_INSTANCE_QUERIES =
            Collections.synchronizedMap(new IdentityHashMap<Object, String>());
    // Keep exact result-list identities so we can see whether the UI-side code reads them.
    private static final Set<Object> TRACED_RESULTS = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
    // Dump callback/receiver argument classes once; afnz itself only owns a cancellation signal.
    private static final Set<Class<?>> CONTACT_QUERY_ARGUMENT_SHAPES =
            Collections.synchronizedSet(new LinkedHashSet<Class<?>>());

    private GoogleDialerHook() { }

    public static void install(ClassLoader classLoader) {
        logI("Google Dialer branch loaded");
        if (classLoader == null) {
            logError("Cannot install Google Dialer hooks: app ClassLoader is null",
                    new IllegalStateException("Google Dialer ClassLoader is required"));
            return;
        }
        installNameIndexHook(classLoader);
        installNameMatcherHook(classLoader);
        // Follow only the exact search lambda created by the dialpad UI, then
        // follow the CP2 aggregation call that produces the UI-facing list.
        installDialpadSearchFunctionHooks(classLoader);
        installDialpadResultAggregatorHooks(classLoader);
    }


    /**
     * ldn is an R8-merged lambda class. Its apply() method contains several
     * unrelated branches, but the dialpad search UI constructs the specific
     * overload (Context, String, String, acch, int) in Llcl.b(). Track that
     * exact object identity so unrelated ldn.apply() calls cannot contaminate
     * the trace across executor threads.
     */
    private static void installDialpadSearchFunctionHooks(ClassLoader classLoader) {
        try {
            Class<?> searchClass = Class.forName("ldn", false, classLoader);
            int constructorsInstalled = 0;
            for (Constructor<?> constructor : searchClass.getDeclaredConstructors()) {
                Class<?>[] p = constructor.getParameterTypes();
                if (p.length != 5 || p[0] != Context.class || p[1] != String.class ||
                        p[2] != String.class || p[4] != int.class) continue;
                constructor.setAccessible(true);
                if (hookConstructorOnce(constructor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length != 5) return;
                        String q1 = param.args[1] instanceof String ? (String) param.args[1] : null;
                        String q2 = param.args[2] instanceof String ? (String) param.args[2] : null;
                        if (!isT9Query(q1) && !isT9Query(q2)) return;
                        DIALPAD_SEARCH_FUNCTIONS.add(param.thisObject);
                        logI("[SEARCH-FUNCTION-CREATE] identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", query1=[" + q1 + "], query2=[" + q2 +
                                "], branchId=" + param.args[4]);
                    }
                })) constructorsInstalled++;
            }

            int applyInstalled = 0;
            for (Method method : searchClass.getDeclaredMethods()) {
                if (!"apply".equals(method.getName()) ||
                        method.getParameterTypes().length != 1) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!DIALPAD_SEARCH_FUNCTIONS.contains(param.thisObject)) return;
                        logI("[SEARCH-APPLY] BEFORE identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", inputType=" + typeName(param.args != null && param.args.length > 0
                                        ? param.args[0] : null) +
                                ", input=[" + describeArgs(param.args, 2400) + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!DIALPAD_SEARCH_FUNCTIONS.contains(param.thisObject)) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        logI("[SEARCH-APPLY] AFTER identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", resultType=" + typeName(result) +
                                ", result=[" + safeDescribe(result, 4200) + "]");
                    }
                })) applyInstalled++;
            }
            logI("[SEARCH-FUNCTION] constructorHooks=" + constructorsInstalled +
                    ", applyHooks=" + applyInstalled + ", class=" + searchClass.getName());

            // Verify that the exact search function is handed to the async
            // future pipeline. This method is shared by other app features, so
            // it is logged only when its second argument is our tracked object.
            Class<?> asyncClass = Class.forName("aiwi", false, classLoader);
            int asyncInstalled = 0;
            for (Method method : asyncClass.getDeclaredMethods()) {
                if (!"aU".equals(method.getName()) ||
                        method.getParameterTypes().length != 3) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length < 2 ||
                                !DIALPAD_SEARCH_FUNCTIONS.contains(param.args[1])) return;
                        logI("[SEARCH-ASYNC] BEFORE functionIdentity=" +
                                System.identityHashCode(param.args[1]) +
                                ", args=[" + describeArgs(param.args, 1800) + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length < 2 ||
                                !DIALPAD_SEARCH_FUNCTIONS.contains(param.args[1])) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        logI("[SEARCH-ASYNC] AFTER functionIdentity=" +
                                System.identityHashCode(param.args[1]) +
                                ", futureType=" + typeName(result) +
                                ", future=[" + safeDescribe(result, 1600) + "]");
                    }
                })) asyncInstalled++;
            }
            logI("[SEARCH-ASYNC] aU hooks installed=" + asyncInstalled);
        } catch (Throwable t) {
            logError("[SEARCH-FUNCTION] unable to install exact dialpad search hooks", t);
        }
    }

    /**
     * tlc is the Callable in Cp2DefaultDirectoryContactRetrieverImpl that
     * gathers the SmartDial futures and invokes xkx.aE() to build the list
     * returned to the caller. Its constructor stores the dialed query.
     */
    private static void installDialpadResultAggregatorHooks(ClassLoader classLoader) {
        try {
            Class<?> aggregatorClass = Class.forName("tlc", false, classLoader);
            installTlfMethodHooks(classLoader);
            int constructorHooks = 0;
            for (Constructor<?> constructor : aggregatorClass.getDeclaredConstructors()) {
                Class<?>[] p = constructor.getParameterTypes();
                if (p.length != 4 || p[3] != String.class) continue;
                constructor.setAccessible(true);
                if (hookConstructorOnce(constructor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args == null || param.args.length != 4 ||
                                !(param.args[3] instanceof String)) return;
                        String query = (String) param.args[3];
                        if (!isT9Query(query)) return;
                        DIALPAD_RESULT_AGGREGATORS.add(param.thisObject);
                        DIALPAD_RESULT_AGGREGATOR_QUERIES.put(param.thisObject, query);
                        logI("[RESULT-AGGREGATOR-CREATE] identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", query=[" + query + "], args=" +
                                describeArgs(param.args, 1800));
                    }
                })) constructorHooks++;
            }

            int callHooks = 0;
            for (Method method : aggregatorClass.getDeclaredMethods()) {
                if (!"call".equals(method.getName()) ||
                        method.getParameterTypes().length != 0) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!DIALPAD_RESULT_AGGREGATORS.contains(param.thisObject)) return;
                        String query = DIALPAD_RESULT_AGGREGATOR_QUERIES.get(param.thisObject);
                        DIALPAD_AGGREGATION_TRACE.set(query == null ? "<unknown>" : query);
                        Object tlfInstance = readInstanceField(param.thisObject, "a");
                        if (tlfInstance != null && query != null) {
                            TLF_INSTANCE_QUERIES.put(tlfInstance, query);
                            logI("[TLF-TRACE-BIND] query=[" + query + "], tlfIdentity=" +
                                    System.identityHashCode(tlfInstance) + ", tlfClass=" +
                                    tlfInstance.getClass().getName());
                        }
                        logI("[RESULT-AGGREGATOR] BEFORE identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", query=[" + query + "], fields=[" +
                                describeAggregatorFields(param.thisObject) +
                                "], tlfMethods=[" + describeAggregatorFieldMethods(param.thisObject, "a") + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!DIALPAD_RESULT_AGGREGATORS.contains(param.thisObject)) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        logI("[RESULT-AGGREGATOR] AFTER identity=" +
                                System.identityHashCode(param.thisObject) +
                                ", query=[" + DIALPAD_RESULT_AGGREGATOR_QUERIES.get(param.thisObject) +
                                "], fields=[" + describeAggregatorFields(param.thisObject) +
                                "], resultType=" + typeName(result) +
                                ", result=[" + safeDescribe(result, 5000) +
                                "], resultMethods=[" + describeTypeMethods(result == null ? null : result.getClass()) + "]");
                        DIALPAD_AGGREGATION_TRACE.remove();
                    }
                })) callHooks++;
            }
            logI("[RESULT-AGGREGATOR] constructorHooks=" + constructorHooks +
                    ", callHooks=" + callHooks);

            Class<?> consumerClass = Class.forName("xkx", false, classLoader);
            int consumerHooks = 0;
            for (Method method : consumerClass.getDeclaredMethods()) {
                if (!"aE".equals(method.getName()) ||
                        method.getParameterTypes().length != 3) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String trace = DIALPAD_AGGREGATION_TRACE.get();
                        String args = describeArgs(param.args, 5000);
                        if (trace == null && !args.contains("王圳")) return;
                        logI("[RESULT-BUILD] BEFORE trace=[" + trace +
                                "], method=" + method.toGenericString() +
                                ", args=[" + args + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        String trace = DIALPAD_AGGREGATION_TRACE.get();
                        String args = describeArgs(param.args, 5000);
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        String resultText = safeDescribe(result, 5000);
                        if (trace == null && !args.contains("王圳") &&
                                !resultText.contains("王圳")) return;
                        logI("[RESULT-BUILD] AFTER trace=[" + trace +
                                "], resultType=" + typeName(result) +
                                ", result=[" + resultText + "]");
                    }
                })) consumerHooks++;
            }
            logI("[RESULT-BUILD] xkx.aE hooks installed=" + consumerHooks);
        } catch (Throwable t) {
            logError("[RESULT-AGGREGATOR] unable to install final result hooks", t);
        }
    }

    /**
     * Trace the methods exposed by tlc's captured tlf dependency. These calls
     * execute synchronously inside tlc.call(); the aggregation ThreadLocal
     * therefore ties each invocation to the exact dialpad query.
     */
    private static void installTlfMethodHooks(ClassLoader classLoader) {
        try {
            Class<?> tlfClass = Class.forName("tlf", false, classLoader);
            int installed = 0;
            for (Method method : tlfClass.getDeclaredMethods()) {
                String name = method.getName();
                if (!("a".equals(name) || "b".equals(name) || "c".equals(name) ||
                        "d".equals(name) || "e".equals(name))) continue;
                if (Modifier.isStatic(method.getModifiers())) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        // tlf instances are reused by overlapping dialpad searches. Do not
                        // attach a query label by identity: it can silently label 9264 as 926.
                        logI("[TLF-CALL] BEFORE thread=" + Thread.currentThread().getId() +
                                ", method=" + method.toGenericString() + ", this=" +
                                System.identityHashCode(param.thisObject) +
                                ", args=[" + describeArgs(param.args, 4200) + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        Throwable error = null;
                        try { error = param.getThrowable(); } catch (Throwable ignored) { }
                        logI("[TLF-CALL] AFTER thread=" + Thread.currentThread().getId() +
                                ", method=" + method.getName() + ", this=" +
                                System.identityHashCode(param.thisObject) +
                                ", resultType=" + typeName(result) +
                                ", result=[" + safeDescribe(result, 4800) + "]" +
                                (result == null ? "" : ", resultMethods=[" +
                                        describeTypeMethods(result.getClass()) + "]") +
                                (error == null ? "" : ", error=" + error.getClass().getName() +
                                        ":" + error.getMessage()));
                    }
                })) installed++;
            }
            logI("[TLF-CALL] hooks installed=" + installed + ", class=" +
                    tlfClass.getName());

            // The d(List) future chain exposes afnz as the database query task.
            // Its execution method may not be named call/run/get, so inspect and
            // hook every declared instance method, filtering at runtime by SQL text.
            Class<?> queryTaskClass = Class.forName("afnz", false, classLoader);
            StringBuilder taskShape = new StringBuilder("class=").append(queryTaskClass.getName());
            for (Field field : queryTaskClass.getDeclaredFields()) {
                taskShape.append(";field=").append(field.getType().getSimpleName())
                        .append(" ").append(field.getName());
            }
            for (Method method : queryTaskClass.getDeclaredMethods()) {
                taskShape.append(";method=").append(method.toGenericString());
            }
            logI("[CONTACT-QUERY] shape=" + taskShape);
            int taskHooks = 0;
            for (Method method : queryTaskClass.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) ||
                        method.getDeclaringClass() == Object.class ||
                        "toString".equals(method.getName()) ||
                        "hashCode".equals(method.getName()) ||
                        "equals".equals(method.getName())) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    private boolean isContactQueryTask(Object instance) {
                        String object = safeDescribe(instance, 2200);
                        return object.contains("contact_id") || object.contains("SELECT");
                    }
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!isContactQueryTask(param.thisObject)) return;
                        if (param.args != null) {
                            for (int i = 0; i < param.args.length; i++) {
                                Object argument = param.args[i];
                                if (argument == null || !CONTACT_QUERY_ARGUMENT_SHAPES.add(argument.getClass())) continue;
                                Class<?> argumentClass = argument.getClass();
                                StringBuilder shape = new StringBuilder("class=").append(argumentClass.getName());
                                for (Field field : argumentClass.getDeclaredFields()) {
                                    shape.append(";field=").append(field.getType().getSimpleName())
                                            .append(" ").append(field.getName());
                                }
                                shape.append(";methods=").append(describeTypeMethods(argumentClass));
                                logI("[CONTACT-QUERY] arg-shape index=" + i + ", " + shape);
                            }
                        }
                        logI("[CONTACT-QUERY] BEFORE method=" + method.toGenericString() +
                                ", thread=" + Thread.currentThread().getId() +
                                ", task=" + safeDescribe(param.thisObject, 2200) +
                                ", args=" + describeArgs(param.args, 1800));
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!isContactQueryTask(param.thisObject)) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        Throwable error = null;
                        try { error = param.getThrowable(); } catch (Throwable ignored) { }
                        logI("[CONTACT-QUERY] AFTER method=" + method.getName() +
                                ", thread=" + Thread.currentThread().getId() +
                                ", resultType=" + typeName(result) +
                                ", result=" + safeDescribe(result, 3500) +
                                (error == null ? "" : ", error=" + error));
                    }
                })) taskHooks++;
            }
            logI("[CONTACT-QUERY] hooks installed=" + taskHooks + ", class=" +
                    queryTaskClass.getName());

            // afnn and ahdc are concrete ContentProvider query request objects.
            // Their a(CancellationSignal):Cursor methods are the point where the
            // actual database result becomes observable, unlike afnz's async wrapper.
            int cursorHooks = 0;
            for (String queryClassName : new String[] {"afnn", "ahdc"}) {
                try {
                    Class<?> queryClass = Class.forName(queryClassName, false, classLoader);
                    for (Method queryMethod : queryClass.getDeclaredMethods()) {
                        Class<?>[] parameterTypes = queryMethod.getParameterTypes();
                        if (!"a".equals(queryMethod.getName()) || parameterTypes.length != 1 ||
                                !"android.os.CancellationSignal".equals(parameterTypes[0].getName()) ||
                                !Cursor.class.isAssignableFrom(queryMethod.getReturnType())) continue;
                        queryMethod.setAccessible(true);
                        if (hookOnce(queryMethod, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                logI("[CONTACT-CURSOR] BEFORE class=" + queryClass.getName() +
                                        ", identity=" + System.identityHashCode(param.thisObject) +
                                        ", request=" + describeDeclaredFields(param.thisObject, 5000));
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                Object result = null;
                                try { result = param.getResult(); } catch (Throwable ignored) { }
                                Throwable error = null;
                                try { error = param.getThrowable(); } catch (Throwable ignored) { }
                                String cursorInfo = "null";
                                if (result instanceof Cursor) {
                                    Cursor cursor = (Cursor) result;
                                    try {
                                        cursorInfo = "count=" + cursor.getCount() +
                                                ", columns=" + java.util.Arrays.toString(cursor.getColumnNames()) +
                                                ", position=" + cursor.getPosition() +
                                                ", isClosed=" + cursor.isClosed();
                                        String request = describeDeclaredFields(param.thisObject, 5000);
                                        if (request.contains("content://com.android.contacts/data/phones") &&
                                                request.contains("contact_id IN")) {
                                            cursorInfo += ", rows=" + describePhoneCursorRows(cursor, 12);
                                        }
                                    } catch (Throwable t) {
                                        cursorInfo = "cursor-inspection-error=" + t.getClass().getSimpleName() +
                                                ":" + t.getMessage();
                                    }
                                } else if (result != null) {
                                    cursorInfo = typeName(result) + ":" + safeDescribe(result, 1000);
                                }
                                logI("[CONTACT-CURSOR] AFTER class=" + queryClass.getName() +
                                        ", identity=" + System.identityHashCode(param.thisObject) +
                                        ", resultType=" + typeName(result) + ", " + cursorInfo +
                                        (error == null ? "" : ", error=" + error));
                            }
                        })) cursorHooks++;
                    }
                } catch (Throwable queryClassError) {
                    logError("[CONTACT-CURSOR] unable to hook " + queryClassName, queryClassError);
                }
            }
            logI("[CONTACT-CURSOR] hooks installed=" + cursorHooks +
                    ", classes=afnn,ahdc");
        } catch (Throwable t) {
            logError("[TLF-CALL] unable to install tlf/query task hooks", t);
        }
    }

    /**
     * Diagnostic-only snapshot of tlc's captured inputs. Future.get() is called
     * strictly after isDone()==true, so this hook never waits for background work.
     */
    private static Object readInstanceField(Object target, String fieldName) {
        if (target == null || fieldName == null) return null;
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String describeAggregatorFields(Object target) {
        if (target == null) return "<null>";
        StringBuilder out = new StringBuilder();
        Class<?> type = target.getClass();
        int count = 0;
        int fieldCount = 0;
        out.append("class=").append(type.getName());
        while (type != null && type != Object.class && count < 40) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                fieldCount++;
                if (out.length() > 0) out.append(", ");
                if (out.length() > 9000) return out.append("…").toString();
                out.append(field.getName()).append(":").append(field.getType().getSimpleName()).append("=");
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    out.append(describeAggregatorFieldValue(value));
                } catch (Throwable t) {
                    out.append("<read-error:").append(t.getClass().getSimpleName()).append(">");
                }
            }
            type = type.getSuperclass();
            count++;
        }
        if (fieldCount == 0) out.append(", <no instance fields in class hierarchy>");
        return out.toString();
    }

    /** Lists the runtime API of a captured object (not its contents). */
    private static String describeAggregatorFieldMethods(Object target, String fieldName) {
        if (target == null || fieldName == null) return "<null>";
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                Object value = field.get(target);
                return describeTypeMethods(value == null ? null : value.getClass());
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable t) {
                return "<field-error:" + t.getClass().getSimpleName() + ">";
            }
        }
        return "<field-not-found:" + fieldName + ">";
    }

    private static String describeTypeMethods(Class<?> targetClass) {
        if (targetClass == null) return "<null>";
        StringBuilder out = new StringBuilder("class=").append(targetClass.getName());
        Set<String> signatures = new LinkedHashSet<>();
        Class<?> type = targetClass;
        int depth = 0;
        while (type != null && type != Object.class && depth++ < 8) {
            for (Method method : type.getDeclaredMethods()) {
                try {
                    signatures.add(method.getName() + "(" + parameterTypeNames(method.getParameterTypes()) +"):" +
                            method.getReturnType().getSimpleName() +
                            (Modifier.isStatic(method.getModifiers()) ? "[static]" : ""));
                } catch (Throwable ignored) { }
                if (signatures.size() >= 45) break;
            }
            for (Class<?> iface : type.getInterfaces()) {
                for (Method method : iface.getMethods()) {
                    signatures.add("I:" + method.getName() + "(" +
                            parameterTypeNames(method.getParameterTypes()) + "):" +
                            method.getReturnType().getSimpleName());
                    if (signatures.size() >= 45) break;
                }
                if (signatures.size() >= 45) break;
            }
            if (signatures.size() >= 45) break;
            type = type.getSuperclass();
        }
        int count = 0;
        for (String signature : signatures) {
            if (count++ >= 45) break;
            if (out.length() > 5200) { out.append(",…"); break; }
            out.append(";").append(signature);
        }
        return out.toString();
    }

    private static String parameterTypeNames(Class<?>[] types) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) out.append(',');
            out.append(types[i].getSimpleName());
        }
        return out.toString();
    }

    private static String describeAggregatorFieldValue(Object value) {
        if (value == null) return "null";
        if (value instanceof Future<?>) {
            Future<?> future = (Future<?>) value;
            boolean done;
            boolean cancelled;
            try { done = future.isDone(); } catch (Throwable t) { done = false; }
            try { cancelled = future.isCancelled(); } catch (Throwable t) { cancelled = false; }
            StringBuilder out = new StringBuilder("Future{")
                    .append("identity=").append(System.identityHashCode(value))
                    .append(",done=").append(done)
                    .append(",cancelled=").append(cancelled);
            if (done && !cancelled) {
                try {
                    Object resolved = future.get(); // non-blocking because isDone() was true
                    out.append(",valueType=").append(typeName(resolved))
                            .append(",value=").append(safeDescribe(resolved, 1800));
                } catch (Throwable t) {
                    out.append(",getError=").append(t.getClass().getSimpleName());
                    if (t.getCause() != null) out.append(":").append(t.getCause().getClass().getSimpleName());
                }
            }
            return out.append("}").toString();
        }
        return typeName(value) + "#" + System.identityHashCode(value) + "=" + safeDescribe(value, 1000);
    }

    private static boolean hookConstructorOnce(Constructor<?> constructor,
                                               XC_MethodHook callback) {
        synchronized (HOOKED_CONSTRUCTORS) {
            if (HOOKED_CONSTRUCTORS.contains(constructor)) return false;
            XposedBridge.hookMethod(constructor, callback);
            HOOKED_CONSTRUCTORS.add(constructor);
            return true;
        }
    }

    private static void installNameIndexHook(ClassLoader classLoader) {
        try {
            Class<?> targetClass = Class.forName(INDEX_CLASS, false, classLoader);
            logI("[INDEX] target class found: " + targetClass.getName());
            Method targetMethod = targetClass.getDeclaredMethod(
                    "j", Context.class, String.class);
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

                        List<String> additions = new ArrayList<>();
                        for (String digits : digitsVariants) {
                            String segment = encodeDollarSeparated(digits);
                            if (!originalIndex.contains(segment) && !additions.contains(segment)) {
                                additions.add(segment);
                            }
                        }
                        if (additions.isEmpty()) {
                            logI("[INDEX] skipped duplicate extension, call=" + callNumber +
                                    ", nameLength=" + name.length() +
                                    ", originalIndex=[" + originalIndex + "]");
                            return;
                        }

                        String extension = join(additions, "|");
                        String result = originalIndex.isEmpty()
                                ? extension : originalIndex + "|" + extension;
                        logI("[INDEX] call=" + callNumber + ", nameLength=" + name.length() +
                                ", originalIndex=[" + originalIndex +
                                "], appendedPinyinIndex=[" + extension +
                                "], resultLength=" + result.length());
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
                    ".j(Context, String): String", t);
        }
    }

    private static void installNameMatcherHook(ClassLoader classLoader) {
        try {
            Class<?> targetClass = Class.forName(MATCHER_CLASS, false, classLoader);
            logI("[MATCHER] target class found: " + targetClass.getName());
            Method targetMethod = targetClass.getDeclaredMethod(
                    "f", String.class, String.class, Context.class);
            if (targetMethod.getReturnType() != boolean.class ||
                    !Modifier.isStatic(targetMethod.getModifiers())) {
                throw new NoSuchMethodException("Expected public static boolean f(" +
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
                                    "942".equals(traceQuery)) {
                                String traceName = (String) param.args[1];
                                logI("[TRACE] query=[" + traceQuery + "], name=[" +
                                        traceName + "], thread=" +
                                        Thread.currentThread().getName());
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

                        Set<String> digitsVariants = makeT9Variants(name, (Context) param.args[2]);
                        String hit = null;
                        for (String digits : digitsVariants) {
                            if (digits.startsWith(query)) {
                                hit = digits;
                                break;
                            }
                        }
                        if (hit != null) {
                            logI("[MATCHER] call=" + callNumber + ", query=[" + query +
                                    "], nameLength=" + name.length() +
                                    ", native=false, custom=matched, t9Prefix=[" + hit + "]");
                            param.setResult(true);
                        } else {
                            logI("[MATCHER] call=" + callNumber + ", query=[" + query +
                                    "], nameLength=" + name.length() +
                                    ", native=false, custom=no-match");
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
                    ".f(String, String, Context): boolean", t);
        }
    }

    /**
     * Trace the methods seen immediately above tkx.f() in the captured Google Dialer
     * call stack. This does not alter arguments or return values; it only records the
     * results as the call unwinds, and only after the target contact has reached tkx.f().
     */
    private static void installPipelineTraceHooks(ClassLoader classLoader) {
        String[][] targets = {
                {"ldn", "apply"},
                {"ahwv", "apply"},
                {"ajge", "d"},
                {"ajgf", "run"},
                {"abwm", "run"},
                {"aizr", "run"},
                {"abbg", "run"},
                {"gtt", "run"},
                {"abxq", "run"}
        };
        for (String[] target : targets) {
            try {
                Class<?> clazz = Class.forName(target[0], false, classLoader);
                int installed = 0;
                for (Method method : clazz.getDeclaredMethods()) {
                    if (!method.getName().equals(target[1])) continue;
                    method.setAccessible(true);
                    boolean added = hookOnce(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            String trace = activePipelineTrace();
                            if (trace == null) return;
                            Object result = null;
                            try {
                                result = param.getResult();
                            } catch (Throwable ignored) { }
                            String resultText;
                            try {
                                resultText = result == null ? "null" : String.valueOf(result);
                            } catch (Throwable t) {
                                resultText = "<toString threw " + t.getClass().getSimpleName() + ">";
                            }
                            if (resultText.length() > 3600) {
                                resultText = resultText.substring(0, 3600) + "...<truncated>";
                            }
                            String resultSize = "";
                            try {
                                if (result instanceof java.util.Collection) {
                                    resultSize = ", resultSize=" + ((java.util.Collection<?>) result).size();
                                } else if (result != null && result.getClass().isArray()) {
                                    resultSize = ", resultSize=" + java.lang.reflect.Array.getLength(result);
                                }
                            } catch (Throwable ignored) { }
                            String resultType = typeName(result);
                            logI("[PIPE] target=[" + trace + "], frame=" +
                                    target[0] + "." + target[1] +
                                    ", resultType=" + resultType + resultSize +
                                    ", result=[" + resultText + "]");

                            // Focused diagnostics for the real result path. Include the
                            // exact obfuscated method signature and arguments so a false
                            // Boolean or a converted result can be attributed to its caller.
                            if ("aipz".equals(resultType) || "aiqe".equals(resultType) ||
                                    (result instanceof Boolean && !((Boolean) result))) {
                                logI("[PIPE-DETAIL] target=[" + trace +
                                        "], method=" + method.toGenericString() +
                                        ", args=[" + describeArgs(param.args, 2200) +
                                        "], resultType=" + resultType +
                                        ", result=[" + resultText + "]");
                            }

                            if ("aipz".equals(resultType) &&
                                    resultText.contains("王圳")) {
                                boolean newlyTracked = TRACED_RESULTS.add(result);
                                logI("[RESULT-LIST-V2] captured=" + newlyTracked +
                                        ", identity=" + System.identityHashCode(result) +
                                        ", source=" + target[0] + "." + target[1] +
                                        ", size=" + resultSize);
                            }
                        }
                    });
                    if (added) installed++;
                }
                logI("[PIPE] " + target[0] + "." + target[1] +
                        " hooks installed=" + installed);
            } catch (Throwable t) {
                logError("[PIPE] caller hook unavailable: " +
                        target[0] + "." + target[1], t);
            }
        }
    }


    /**
     * aipz is the immutable list returned by the Google Dialer search pipeline.
     * Observe reads from the exact instance that contains 王圳 to identify the
     * adapter/consumer that receives and enumerates the matching contacts.
     */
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
                            // get() is called from inside tgd.apply while it enumerates aipz.
                            // Preserve a marker on this same thread until tgd.apply returns.
                            if (itemText.contains("王圳")) {
                                String marker = "王圳; listIdentity=" +
                                        System.identityHashCode(param.thisObject) +
                                        "; index=" +
                                        (param.args != null && param.args.length > 0 ? param.args[0] : "?");
                                RESULT_TRANSFORM_TRACE.set(marker);
                                if (TRACED_RESULTS.contains(param.thisObject)) {
                                    RESULT_CONSUMER_TRACE.set(marker);
                                }
                            }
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
                if (!"apply".equals(method.getName()) ||
                        method.getParameterTypes().length != 1) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        // Do not depend on the list iterator and transform running on
                        // the same thread as aipz.get(). The active search marker is global.
                        String trace = activePipelineTrace();
                        if (trace == null) return;
                        Object input = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        Object output = null;
                        try { output = param.getResult(); } catch (Throwable ignored) { }
                        String inputText = safeDescribe(input, 1800);
                        String outputText = safeDescribe(output, 2400);

                        // Important: tgd.apply may create a NEW aipz list. The previous
                        // diagnostic only tracked the list returned by ldn.apply, so
                        // reads from this transformed output could go unnoticed.
                        boolean trackedOutput = false;
                        int outputIdentity = 0;
                        if (output != null && "aipz".equals(typeName(output)) &&
                                outputText.contains("王圳")) {
                            TRACED_RESULTS.add(output);
                            trackedOutput = true;
                            outputIdentity = System.identityHashCode(output);
                        }

                        logI("[RESULT-TRANSFORM] target=[" + trace +
                                "], method=" + method.toGenericString() +
                                ", inputType=" + typeName(input) +
                                ", input=[" + inputText + "]" +
                                ", outputType=" + typeName(output) +
                                ", outputIdentity=" + outputIdentity +
                                ", trackedOutput=" + trackedOutput +
                                ", output=[" + outputText + "]");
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
                if (!"aE".equals(method.getName()) ||
                        method.getParameterTypes().length != 3) continue;
                method.setAccessible(true);
                if (hookOnce(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String trace = activePipelineTrace();
                        if (trace == null) return;
                        StringBuilder caller = new StringBuilder();
                        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
                        int count = 0;
                        for (StackTraceElement frame : frames) {
                            String cls = frame.getClassName();
                            if (cls.contains("xposed") || cls.contains("Xposed")) continue;
                            if (count++ >= 12) break;
                            if (caller.length() > 0) caller.append(" <- ");
                            caller.append(cls).append(".").append(frame.getMethodName());
                        }
                        logI("[RESULT-CONSUMER] BEFORE target=[" + trace +
                                "], method=" + method.toGenericString() +
                                ", args=[" + describeArgs(param.args, 3200) + "]" +
                                ", caller=[" + caller + "]");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        String trace = activePipelineTrace();
                        if (trace == null) return;
                        Object result = null;
                        try { result = param.getResult(); } catch (Throwable ignored) { }
                        String resultText = safeDescribe(result, 4200);
                        // xkx.aE() is declared to return ailt, but the object
                        // observed at runtime is the concrete aipz result container.
                        // Track the runtime object type, not the declared interface.
                        boolean tracked = result != null && "aipz".equals(typeName(result)) &&
                                resultText.contains("王圳");
                        if (tracked) {
                            TRACED_RESULTS.add(result);
                        }
                        logI("[RESULT-CONSUMER] AFTER target=[" + trace +
                                "], method=" + method.toGenericString() +
                                ", resultType=" + typeName(result) +
                                ", resultIdentity=" + (result == null ? 0 : System.identityHashCode(result)) +
                                ", trackedGroupedResult=" + tracked +
                                ", result=[" + resultText + "]");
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

    private static String activePipelineTrace() {
        String trace = PIPELINE_TRACE;
        long startedAt = PIPELINE_TRACE_AT;
        if (trace == null) return null;
        if (startedAt <= 0L || System.currentTimeMillis() - startedAt > PIPELINE_TRACE_TTL_MS) {
            // Clear only the marker instance we inspected; a newer search may have
            // replaced it concurrently.
            if (PIPELINE_TRACE == trace && PIPELINE_TRACE_AT == startedAt) {
                PIPELINE_TRACE = null;
                PIPELINE_TRACE_AT = 0L;
            }
            return null;
        }
        return trace;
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

    private static String describeDeclaredFields(Object target, int maxLength) {
        if (target == null) return "null";
        StringBuilder out = new StringBuilder("class=").append(target.getClass().getName());
        for (Field field : target.getClass().getDeclaredFields()) {
            try {
                field.setAccessible(true);
                Object value = field.get(target);
                out.append("; ").append(field.getName()).append("=")
                        .append(describeFieldValue(value, 900));
            } catch (Throwable t) {
                out.append("; ").append(field.getName()).append("=<")
                        .append(t.getClass().getSimpleName()).append(">");
            }
            if (out.length() >= maxLength) break;
        }
        if (out.length() > maxLength) out.setLength(maxLength);
        return out.toString();
    }


    private static String describeFieldValue(Object value, int maxLength) {
        if (value == null) return "null";
        Class<?> type = value.getClass();
        if (!type.isArray()) return safeDescribe(value, maxLength);
        int length = java.lang.reflect.Array.getLength(value);
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < length; i++) {
            if (i > 0) out.append(", ");
            out.append(safeDescribe(java.lang.reflect.Array.get(value, i), 180));
            if (out.length() >= maxLength) break;
        }
        if (out.length() > maxLength) out.setLength(maxLength);
        return out.append("]").toString();
    }

    private static String describePhoneCursorRows(Cursor cursor, int limit) {
        int oldPosition = -1;
        try {
            oldPosition = cursor.getPosition();
            String[] wanted = {"display_name", "contact_id", "data1"};
            int[] indexes = new int[wanted.length];
            for (int i = 0; i < wanted.length; i++) {
                indexes[i] = cursor.getColumnIndex(wanted[i]);
            }
            StringBuilder out = new StringBuilder("[");
            int count = Math.min(cursor.getCount(), limit);
            for (int row = 0; row < count; row++) {
                if (!cursor.moveToPosition(row)) continue;
                if (row > 0) out.append(", ");
                out.append("{");
                for (int col = 0; col < wanted.length; col++) {
                    if (col > 0) out.append(", ");
                    out.append(wanted[col]).append("=");
                    int index = indexes[col];
                    if (index < 0 || cursor.isNull(index)) {
                        out.append("null");
                    } else {
                        String value = cursor.getString(index);
                        if ("data1".equals(wanted[col]) && value != null) {
                            value = value.length() <= 4 ? "****" : "****" + value.substring(value.length() - 4);
                        }
                        out.append(value);
                    }
                }
                out.append("}");
            }
            if (cursor.getCount() > limit) out.append(", ...+").append(cursor.getCount() - limit);
            return out.append("]").toString();
        } catch (Throwable t) {
            return "<row-dump-error:" + t.getClass().getSimpleName() + ">";
        } finally {
            try { cursor.moveToPosition(oldPosition); } catch (Throwable ignored) { }
        }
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

    /** Uses the same ICU + bundled-data pinyin variants as the AOSP branch. */
    private static Set<String> makeT9Variants(String name, Context context) {
        Set<String> output = new LinkedHashSet<>();
        Set<String> pinyinVariants = ChineseT9Hook.makePinyinVariants(name, context);
        for (String variant : pinyinVariants) {
            String normalizedVariant = variant.toLowerCase(Locale.ROOT);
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

            // The spaced variant carries explicit pinyin syllable boundaries (e.g. "zhang san").
            String trimmedVariant = normalizedVariant.trim();
            if (trimmedVariant.matches(".*\\s+.*")) {
                for (String syllable : trimmedVariant.split("\\s+")) {
                    addValidVariant(output, toT9Digits(syllable));
                }
            }

            if (wordDigits.size() > 1) {
                addValidVariant(output, initials.toString());
                addWordCombinations(wordDigits, output);
            }
            if (output.size() >= MAX_T9_VARIANTS) break;
        }
        return output;
    }

    private static void addWordCombinations(List<String> words, Set<String> output) {
        int variableWords = Math.min(words.size(), 6);
        int combinations = 1 << variableWords;
        for (int mask = 0; mask < combinations && output.size() < MAX_T9_VARIANTS; mask++) {
            StringBuilder candidate = new StringBuilder();
            for (int i = 0; i < words.size(); i++) {
                String word = words.get(i);
                boolean useFull = i < variableWords && (mask & (1 << i)) != 0;
                candidate.append(useFull ? word : word.charAt(0));
            }
            addValidVariant(output, candidate.toString());
        }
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
