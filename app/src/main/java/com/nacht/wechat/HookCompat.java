package com.nacht.wechat;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Modern libxposed API 102 hook helper wrapping XposedInterface interceptor chains.
 * Loaded ONLY inside target hooked processes (never loaded in the module's UI Activity).
 */
public final class HookCompat {
    private HookCompat() {}

    public interface BeforeObserver {
        void onBefore(XposedInterface.Chain chain) throws Throwable;
    }

    public interface AfterObserver {
        void onAfter(XposedInterface.Chain chain, Object result) throws Throwable;
    }

    private static volatile XposedInterface sBridge;
    // Keyed by (Executable + logical slotTag) so distinct subsystems never silently drop each other's hooks
    private static final Set<String> HOOKED_EXECUTABLE_SLOTS = Collections.synchronizedSet(new HashSet<String>());
    private static final ConcurrentHashMap<String, Object> FIELD_CACHE = new ConcurrentHashMap<>(64);
    private static final Object MISSING_FIELD_SENTINEL = new Object();

    public static void attach(XposedInterface bridge) {
        if (bridge != null) {
            sBridge = bridge;
        }
    }

    public static void log(String msg) {
        XposedInterface b = sBridge;
        if (b != null && msg != null) {
            b.log(Log.INFO, "NachtWeChat", msg);
        }
    }

    public static void log(String msg, Throwable t) {
        XposedInterface b = sBridge;
        if (b != null && msg != null) {
            if (t != null) {
                b.log(Log.WARN, "NachtWeChat", msg, t);
            } else {
                b.log(Log.WARN, "NachtWeChat", msg);
            }
        }
    }

    public static Class<?> findClassIfExists(String className, ClassLoader cl) {
        if (cl == null || className == null || className.isEmpty()) {
            return null;
        }
        try {
            return Class.forName(className, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object getObjectField(Object target, String fieldName) {
        if (target == null || fieldName == null) return null;
        Class<?> leafCls = target.getClass();
        int clId = System.identityHashCode(leafCls.getClassLoader());
        String cacheKey = clId + "#" + leafCls.getName() + "#" + fieldName;
        Object cached = FIELD_CACHE.get(cacheKey);
        if (cached == MISSING_FIELD_SENTINEL) {
            return null;
        }
        if (cached instanceof Field) {
            try {
                return ((Field) cached).get(target);
            } catch (Throwable ignored) {
                return null;
            }
        }
        Class<?> cur = leafCls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                if (FIELD_CACHE.size() >= 256) {
                    FIELD_CACHE.clear();
                }
                FIELD_CACHE.put(cacheKey, f);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (FIELD_CACHE.size() >= 256) {
            FIELD_CACHE.clear();
        }
        FIELD_CACHE.put(cacheKey, MISSING_FIELD_SENTINEL);
        return null;
    }

    private static String buildExecutableSlotKey(Executable exec, String slotTag) {
        String safeSlot = (slotTag == null || slotTag.isEmpty()) ? "default" : slotTag;
        Class<?> declCls = exec.getDeclaringClass();
        int clId = System.identityHashCode(declCls.getClassLoader());
        return clId + "#" + declCls.getName() + "#" + exec.toGenericString() + "@" + safeSlot;
    }

    public static void hookIntercept(Executable exec, XposedInterface.Hooker hooker) {
        if (exec == null || hooker == null) return;
        hookIntercept(exec, hooker.getClass().getName(), hooker);
    }

    public static void hookIntercept(Executable exec, String slotTag, XposedInterface.Hooker hooker) {
        XposedInterface b = sBridge;
        if (b == null || exec == null || hooker == null) return;
        String slotKey = buildExecutableSlotKey(exec, slotTag);
        if (!HOOKED_EXECUTABLE_SLOTS.add(slotKey)) return;
        try {
            b.hook(exec).intercept(hooker);
        } catch (Throwable t) {
            HOOKED_EXECUTABLE_SLOTS.remove(slotKey);
            log("hookIntercept failed on " + exec + ": " + t.getMessage());
        }
    }

    public static void hookBefore(Executable exec, final BeforeObserver observer) {
        if (exec == null || observer == null) return;
        hookIntercept(exec, "before:" + observer.getClass().getName(), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    observer.onBefore(chain);
                } catch (Throwable t) {
                    log("beforeObserver error: " + t.getMessage(), t);
                }
                return chain.proceed();
            }
        });
    }

    public static void hookAfter(Executable exec, final AfterObserver observer) {
        if (exec == null || observer == null) return;
        hookIntercept(exec, "after:" + observer.getClass().getName(), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                try {
                    observer.onAfter(chain, res);
                } catch (Throwable t) {
                    log("afterObserver error: " + t.getMessage(), t);
                }
                return res;
            }
        });
    }

    private static String buildMethodSignatureKey(Method m) {
        StringBuilder sb = new StringBuilder(m.getName()).append('(');
        Class<?>[] pts = m.getParameterTypes();
        for (int i = 0; i < pts.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(pts[i].getName());
        }
        return sb.append(')').toString();
    }

    public static void hookAllMethodsBefore(Class<?> cls, String methodName, BeforeObserver observer) {
        if (cls == null || methodName == null || observer == null) return;
        Class<?> cur = cls;
        Set<String> hookedSigs = new HashSet<>();
        while (cur != null && cur != Object.class) {
            try {
                for (Method m : cur.getDeclaredMethods()) {
                    if (methodName.equals(m.getName()) && !Modifier.isAbstract(m.getModifiers()) && !m.isBridge()) {
                        if (hookedSigs.add(buildMethodSignatureKey(m))) {
                            m.setAccessible(true);
                            hookBefore(m, observer);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
    }

    public static void hookAllMethodsAfter(Class<?> cls, String methodName, AfterObserver observer) {
        if (cls == null || methodName == null || observer == null) return;
        Class<?> cur = cls;
        Set<String> hookedSigs = new HashSet<>();
        while (cur != null && cur != Object.class) {
            try {
                for (Method m : cur.getDeclaredMethods()) {
                    if (methodName.equals(m.getName()) && !Modifier.isAbstract(m.getModifiers()) && !m.isBridge()) {
                        if (hookedSigs.add(buildMethodSignatureKey(m))) {
                            m.setAccessible(true);
                            hookAfter(m, observer);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
    }

    public static void hookAllMethodsIntercept(Class<?> cls, String methodName, XposedInterface.Hooker hooker) {
        if (hooker == null) return;
        hookAllMethodsIntercept(cls, methodName, hooker.getClass().getName(), hooker);
    }

    public static void hookAllMethodsIntercept(Class<?> cls,
                                               String methodName,
                                               String slotTag,
                                               XposedInterface.Hooker hooker) {
        if (cls == null || methodName == null || hooker == null) return;
        Class<?> cur = cls;
        Set<String> hookedSigs = new HashSet<>();
        while (cur != null && cur != Object.class) {
            try {
                for (Method m : cur.getDeclaredMethods()) {
                    if (methodName.equals(m.getName()) && !Modifier.isAbstract(m.getModifiers()) && !m.isBridge()) {
                        if (hookedSigs.add(buildMethodSignatureKey(m))) {
                            m.setAccessible(true);
                            hookIntercept(m, slotTag, hooker);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
    }

    public static void hookAllConstructorsAfter(Class<?> cls, AfterObserver observer) {
        if (cls == null || observer == null) return;
        try {
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                c.setAccessible(true);
                hookAfter(c, observer);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void deoptimizeAllMethods(Class<?> cls, String methodName) {
        XposedInterface b = sBridge;
        if (b == null || cls == null || methodName == null) return;
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                for (Method m : cur.getDeclaredMethods()) {
                    if (methodName.equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())) {
                        try {
                            m.setAccessible(true);
                            b.deoptimize(m);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getSuperclass();
        }
    }

    public static void hookAllConstructorsIntercept(Class<?> cls, XposedInterface.Hooker hooker) {
        if (cls == null || hooker == null) return;
        try {
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                c.setAccessible(true);
                hookIntercept(c, hooker.getClass().getName(), hooker);
            }
        } catch (Throwable ignored) {
        }
    }
}
