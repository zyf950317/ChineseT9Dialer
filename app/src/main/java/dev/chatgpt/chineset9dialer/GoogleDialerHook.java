package dev.chatgpt.chineset9dialer;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Independent, read-only diagnostics for Google Dialer's obfuscated name method. */
public final class GoogleDialerHook {
    private static final String TAG = "ChineseT9-Google";
    private static final String TARGET_CLASS = "Laeqm";
    private static final String TARGET_METHOD = "j";
    private static final AtomicLong CALL_COUNT = new AtomicLong();
    private static final Set<Method> HOOKED_METHODS = new HashSet<>();

    private GoogleDialerHook() { }

    public static void install(ClassLoader classLoader) {
        logI("Google Dialer branch loaded");
        if (classLoader == null) {
            logError("Google Dialer ClassLoader is null", new IllegalStateException(
                    "Cannot resolve " + TARGET_CLASS + " without the app ClassLoader"));
            return;
        }

        final Class<?> targetClass;
        try {
            targetClass = Class.forName(TARGET_CLASS, false, classLoader);
            logI("Target class found: " + targetClass.getName());
        } catch (Throwable t) {
            logError("Target class lookup failed: " + TARGET_CLASS, t);
            return;
        }

        final Method targetMethod;
        try {
            targetMethod = targetClass.getDeclaredMethod(
                    TARGET_METHOD, Context.class, String.class);
            if (targetMethod.getReturnType() != String.class) {
                throw new NoSuchMethodException("Unexpected return type for " +
                        targetMethod.toGenericString() + "; expected java.lang.String");
            }
            targetMethod.setAccessible(true);
            logI("Target method found: " + targetMethod.toGenericString());
        } catch (Throwable t) {
            logError("Target method lookup/signature check failed: " +
                    TARGET_CLASS + "." + TARGET_METHOD + "(Context, String): String", t);
            return;
        }

        synchronized (HOOKED_METHODS) {
            if (HOOKED_METHODS.contains(targetMethod)) {
                logI("Hook already installed: " + targetMethod.toGenericString());
                return;
            }
            try {
                XposedBridge.hookMethod(targetMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        long callNumber = CALL_COUNT.incrementAndGet();
                        try {
                            if (param.args == null || param.args.length < 2 ||
                                    !(param.args[1] instanceof String)) {
                                logI("Invocation #" + callNumber +
                                        " has no String argument at index 1");
                                return;
                            }

                            Throwable originalFailure = param.getThrowable();
                            if (originalFailure != null) {
                                logError("Target method threw during invocation #" +
                                        callNumber, originalFailure);
                                return;
                            }

                            String input = (String) param.args[1];
                            boolean containsHan = containsHan(input);
                            if (!containsHan) return;

                            Object rawResult = param.getResult();
                            String result = rawResult instanceof String
                                    ? (String) rawResult : null;
                            int resultLength = result == null ? -1 : result.length();
                            logI("NAME_INDEX_CALL #" + callNumber +
                                    ", inputLength=" + input.length() +
                                    ", containsHan=true" +
                                    ", isStatic=" + Modifier.isStatic(targetMethod.getModifiers()) +
                                    ", originalReturnLength=" + resultLength +
                                    ", originalReturn=[" + String.valueOf(result) + "]");
                        } catch (Throwable t) {
                            logError("Error in afterHookedMethod for invocation #" +
                                    callNumber, t);
                        }
                    }
                });
                HOOKED_METHODS.add(targetMethod);
                logI("Hook installed: " + targetMethod.toGenericString() +
                        ", isStatic=" + Modifier.isStatic(targetMethod.getModifiers()));
            } catch (Throwable t) {
                logError("Hook installation failed: " + targetMethod.toGenericString(), t);
            }
        }
    }

    private static boolean containsHan(String value) {
        for (int i = 0; i < value.length();) {
            int codePoint = value.codePointAt(i);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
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
