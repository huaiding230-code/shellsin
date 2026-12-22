package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Injects exact offline service-number names into Lineage Dialer's native
 * ContactInfo result, before CallLogAdapter copies info.name into
 * PhoneCallDetails.namePrimary.
 *
 * The number database is accessed only when the existing call-log code asks
 * ContactInfoCache for a number. The original ContactInfo/cache objects are
 * not mutated. No service, observer, timer or polling is started.
 */
public final class CallLogSpecialNumberNameHook {
    private static final String TAG = "CallLogSpecialNumberName";
    private static final String TARGET_CONTACT_INFO_CACHE =
            "com.android.dialer.app.contactinfo.ContactInfoCache";
    private static final String TARGET_CONTACT_INFO =
            "com.android.dialer.phonenumbercache.ContactInfo";

    private static final String[] CONTACT_INFO_FIELDS = {
            "lookupUri",
            "lookupKey",
            "name",
            "nameAlternative",
            "type",
            "label",
            "number",
            "formattedNumber",
            "geoDescription",
            "normalizedNumber",
            "photoId",
            "photoUri",
            "isBadData",
            "objectId",
            "userType",
            "sourceType",
            "contactExists",
            "carrierPresence"
    };

    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);

    private final XposedModule module;
    private final String moduleApkPath;

    private CallLogSpecialNumberNameHook(XposedModule module) {
        this.module = module;
        this.moduleApkPath = module.getModuleApplicationInfo().sourceDir;
    }

    public static void prepare(XposedModule module, ClassLoader loader) {
        CallLogSpecialNumberNameHook hook = new CallLogSpecialNumberNameHook(module);
        try {
            hook.install(loader);
        } catch (Throwable error) {
            Log.e(TAG, "Could not install native ContactInfo name hook", error);
        }
    }

    private void install(ClassLoader loader) throws Exception {
        Class<?> cacheClass = Class.forName(TARGET_CONTACT_INFO_CACHE, false, loader);
        Class<?> contactInfoClass = Class.forName(TARGET_CONTACT_INFO, false, loader);

        // Exact LineageOS 24.0 signature used by CallLogAdapter.loadData():
        // getValue(String, String, ContactInfo, boolean).
        Method getValue = cacheClass.getDeclaredMethod(
                "getValue",
                String.class,
                String.class,
                contactInfoClass,
                boolean.class);
        getValue.setAccessible(true);

        module.hook(getValue)
                .setId("call-log-special-number-contact-info")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object original = chain.proceed();
                    try {
                        String number = toString(chain.getArg(0));
                        if (TextUtils.isEmpty(number)
                                || !SpecialNumberDatabase.mayContain(number)
                                || original == null) {
                            return original;
                        }

                        if (!TextUtils.isEmpty(toString(getField(original, "name")))
                                || !TextUtils.isEmpty(
                                        toString(getField(original, "nameAlternative")))
                                || Boolean.TRUE.equals(getField(original, "contactExists"))) {
                            // Never replace an actual contact or an existing caller-ID name.
                            return original;
                        }

                        Object cache = chain.getThisObject();
                        Object helper = getField(cache, "contactInfoHelper");
                        Context context = (Context) getField(helper, "context");
                        String label = SpecialNumberDatabase.lookup(
                                context, number, moduleApkPath);
                        if (TextUtils.isEmpty(label)) {
                            return original;
                        }

                        // Return a per-row copy. Do not mutate ContactInfo.EMPTY,
                        // the call-log cursor snapshot, or ContactInfoCache's shared entry.
                        return copyWithName(contactInfoClass, original, label);
                    } catch (Throwable error) {
                        logError("Could not inject service name into ContactInfo", error);
                        return original;
                    }
                });

        Log.i(TAG, "Installed native ContactInfoCache.getValue hook");
    }

    private static Object copyWithName(
            Class<?> contactInfoClass, Object original, String label) throws Exception {
        Constructor<?> constructor = contactInfoClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object copy = constructor.newInstance();

        for (String fieldName : CONTACT_INFO_FIELDS) {
            setField(copy, fieldName, getField(original, fieldName));
        }

        setField(copy, "name", label);
        setField(copy, "nameAlternative", label);
        return copy;
    }

    private static void logError(String message, Throwable error) {
        if (ERROR_LOGGED.compareAndSet(false, true)) {
            Log.w(TAG, message, error);
        }
    }

    private static String toString(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }
}
