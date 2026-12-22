package dev.shell.callautoanswer.hook;

import android.app.Application;
import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.PhoneGeoDatabase;
import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Independent native call-log geo fallback.
 *
 * Hooks Dialer's worker-thread PhoneCallDetails preparation, after native and
 * contact geo data have been populated but before the display line is built.
 * It does not depend on the display-number editor and never writes CallLog data.
 */
public final class CallLogGeoFallbackHook {
    private static final String TAG = "CallLogGeoFallback";
    private static final String TARGET_HELPER =
            "com.android.dialer.app.calllog.CallLogListItemHelper";
    private static final String TARGET_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";

    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);

    private final XposedModule module;
    private final String moduleApkPath;
    private XposedInterface.HookHandle startupHookHandle;
    private XposedInterface.HookHandle geoHookHandle;

    private CallLogGeoFallbackHook(XposedModule module) {
        this.module = module;
        this.moduleApkPath = module.getModuleApplicationInfo().sourceDir;
    }

    public static void prepare(XposedModule module) {
        try {
            new CallLogGeoFallbackHook(module).installStartupHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not prepare native call-log geo fallback", error);
        }
    }

    private void installStartupHook() throws Exception {
        Method attach = Application.class.getDeclaredMethod("attach", Context.class);
        startupHookHandle = module.hook(attach)
                .setId("call-log-native-geo-fallback-startup")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Context context = (Context) chain.getArg(0);
                    installGeoHook(context.getClassLoader());

                    XposedInterface.HookHandle handle = startupHookHandle;
                    startupHookHandle = null;
                    if (handle != null) {
                        handle.unhook();
                    }
                    return result;
                });
    }

    private void installGeoHook(ClassLoader loader) {
        try {
            Class<?> helperClass = Class.forName(TARGET_HELPER, false, loader);
            Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
            Method updateDetails = helperClass.getDeclaredMethod(
                    "updatePhoneCallDetails", detailsClass);
            updateDetails.setAccessible(true);

            geoHookHandle = module.hook(updateDetails)
                    .setId("call-log-native-geo-fallback")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            applyFallback(chain.getThisObject(), chain.getArg(0));
                        } catch (Throwable error) {
                            if (ERROR_LOGGED.compareAndSet(false, true)) {
                                Log.w(TAG, "Could not resolve native call-log geo", error);
                            }
                        }
                        return chain.proceed();
                    });
            Log.i(TAG, "Installed worker-thread native call-log geo fallback");
        } catch (Throwable error) {
            Log.e(TAG, "Could not install native call-log geo fallback", error);
        }
    }

    private void applyFallback(Object listItemHelper, Object details) throws Exception {
        // Contacts already have their own name and number label. Avoid doing
        // any extra local lookup for those rows.
        if (!TextUtils.isEmpty(toString(getField(details, "namePrimary")))) {
            return;
        }

        String number = toString(getField(details, "number"));
        String nativeDescription = toString(getField(details, "geocode"));

        // Priority 1: keep any usable result from Dialer's native geocoder.
        // In this case neither supplemental database is consulted.
        if (PhoneGeoDatabase.hasUsableNativeLocation(nativeDescription)) {
            return;
        }

        Context context = null;
        boolean needsGeoLookup =
                PhoneGeoDatabase.needsSupplementalLookup(number, nativeDescription);

        // Priority 2: only when native lookup missed, try the ordinary
        // mainland-mobile prefix database first.
        if (needsGeoLookup) {
            Object phoneDetailsHelper = getField(listItemHelper, "phoneCallDetailsHelper");
            context = (Context) getField(phoneDetailsHelper, "context");
            if (context != null) {
                String countryIso = toString(getField(details, "countryIso"));
                String resolved = PhoneGeoDatabase.resolve(
                        context,
                        number,
                        countryIso,
                        nativeDescription,
                        moduleApkPath);

                if (!TextUtils.isEmpty(resolved) && !resolved.equals(nativeDescription)) {
                    setField(details, "geocode", resolved);
                    return;
                }
            }
        }

        // Priority 3: only after native and ordinary offline geo lookup miss,
        // test whether this uncommon number could be a known service number.
        if (!SpecialNumberDatabase.mayContain(number)) {
            return;
        }

        if (context == null) {
            Object phoneDetailsHelper = getField(listItemHelper, "phoneCallDetailsHelper");
            context = (Context) getField(phoneDetailsHelper, "context");
        }
        if (context == null) {
            return;
        }

        String specialLabel = SpecialNumberDatabase.lookup(
                context, number, moduleApkPath);
        if (!TextUtils.isEmpty(specialLabel)) {
            setField(details, "geocode", specialLabel);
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
