package io.github.tom123do.origindock;

import android.service.notification.StatusBarNotification;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads the StatusBarNotification behind a notification row view without depending on a
 * particular ROM's row class.
 *
 * <p>Resolution order per class: direct getSbn()/getStatusBarNotification()/mSbn, then the
 * AOSP-derived "row -> entry -> StatusBarNotification" chain via getEntry()/mEntry. The
 * resolved plan is cached per class, including negative results.
 */
final class SbnAccessor {
    private static final Map<Class<?>, Object> CACHE = new ConcurrentHashMap<>();
    private static final Object NONE = new Object();

    private static final String[] DIRECT_METHODS = {"getSbn", "getStatusBarNotification"};
    private static final String[] DIRECT_FIELDS = {"mSbn"};
    private static final String[] ENTRY_METHODS = {
            "getEntry", "getNotificationEntry", "getRow", "getNotificationRow"
    };
    private static final String[] ENTRY_FIELDS = {"mEntry", "mNotificationEntry"};

    /** Chain of Method/Field steps from the row to either the SBN or an entry object. */
    private final Object[] steps;
    /** True when the last step yields an entry whose runtime class must be resolved again. */
    private final boolean dynamicLast;

    private SbnAccessor(Object[] steps, boolean dynamicLast) {
        this.steps = steps;
        this.dynamicLast = dynamicLast;
    }

    static SbnAccessor of(Class<?> type) {
        if (type == null) return null;
        Object found = CACHE.get(type);
        if (found == null) {
            SbnAccessor resolved = resolve(type, 0);
            found = resolved == null ? NONE : resolved;
            CACHE.put(type, found);
        }
        return found == NONE ? null : (SbnAccessor) found;
    }

    StatusBarNotification read(Object row) {
        try {
            Object value = row;
            for (int i = 0; i < steps.length; i++) {
                value = get(steps[i], value);
                if (value == null) return null;
                if (i == steps.length - 1 && dynamicLast) {
                    SbnAccessor next = of(value.getClass());
                    return next == null ? null : next.read(value);
                }
            }
            return value instanceof StatusBarNotification ? (StatusBarNotification) value : null;
        } catch (Throwable e) {
            return null;
        }
    }

    private static SbnAccessor resolve(Class<?> type, int depth) {
        if (type == null || depth > 3) return null;

        for (String name : DIRECT_METHODS) {
            Method m = method(type, name);
            if (m != null && StatusBarNotification.class.isAssignableFrom(m.getReturnType())) {
                return new SbnAccessor(new Object[]{m}, false);
            }
        }
        for (String name : DIRECT_FIELDS) {
            Field f = field(type, name);
            if (f != null && StatusBarNotification.class.isAssignableFrom(f.getType())) {
                return new SbnAccessor(new Object[]{f}, false);
            }
        }

        for (String name : ENTRY_METHODS) {
            Method m = method(type, name);
            if (m == null || m.getReturnType().isPrimitive()) continue;
            SbnAccessor nested = resolve(m.getReturnType(), depth + 1);
            if (nested != null) return prepend(m, nested);
            // Return type may be Object or an interface; resolve the real entry class at read time.
            return new SbnAccessor(new Object[]{m}, true);
        }
        for (String name : ENTRY_FIELDS) {
            Field f = field(type, name);
            if (f == null || f.getType().isPrimitive()) continue;
            SbnAccessor nested = resolve(f.getType(), depth + 1);
            if (nested != null) return prepend(f, nested);
            return new SbnAccessor(new Object[]{f}, true);
        }
        return null;
    }

    private static SbnAccessor prepend(Object step, SbnAccessor nested) {
        Object[] steps = new Object[nested.steps.length + 1];
        steps[0] = step;
        System.arraycopy(nested.steps, 0, steps, 1, nested.steps.length);
        return new SbnAccessor(steps, nested.dynamicLast);
    }

    private static Object get(Object step, Object target) throws Exception {
        if (step instanceof Method) return ((Method) step).invoke(target);
        return ((Field) step).get(target);
    }

    private static Method method(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
                // keep walking
            } catch (Throwable e) {
                return null;
            }
        }
        // Public methods inherited from interfaces are not found by getDeclaredMethod above.
        try {
            Method m = type.getMethod(name);
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                m.setAccessible(true);
                return m;
            }
        } catch (Throwable ignored) {
            // not present
        }
        return null;
    }

    private static Field field(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // keep walking
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }
}
