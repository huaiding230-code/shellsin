package dev.shell.callautoanswer.hook;

import android.app.Application;
import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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
    private static final String TARGET_INCALL_CACHE =
            "com.android.incallui.ContactInfoCache";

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

        // The incoming-call screen uses ContactInfoCache instead of the
        // call-log PhoneCallDetails path. Hook the existing cache-population
        // method so the same local result is available before the UI binds.
        installIncomingGeoHook(loader);
    }

    private void installIncomingGeoHook(ClassLoader loader) {
        try {
            Class<?> cacheClass = Class.forName(TARGET_INCALL_CACHE, false, loader);
            Method populateCacheEntry = null;
            for (Method method : cacheClass.getDeclaredMethods()) {
                if ("populateCacheEntry".equals(method.getName())
                        && Modifier.isStatic(method.getModifiers())
                        && method.getParameterCount() == 4) {
                    populateCacheEntry = method;
                    break;
                }
            }
            if (populateCacheEntry == null) {
                throw new NoSuchMethodException(TARGET_INCALL_CACHE + ".populateCacheEntry");
            }
            populateCacheEntry.setAccessible(true);

            module.hook(populateCacheEntry)
                    .setId("call-log-special-number-incoming-cache")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            applyIncomingFallback(
                                    (Context) chain.getArg(0),
                                    chain.getArg(1),
                                    chain.getArg(2));
                        } catch (Throwable error) {
                            if (ERROR_LOGGED.compareAndSet(false, true)) {
                                Log.w(TAG, "Could not resolve incoming-call local label", error);
                            }
                        }
                        return result;
                    });
            Log.i(TAG, "Installed existing ContactInfoCache local-label fallback");
        } catch (Throwable error) {
            Log.e(TAG, "Could not install incoming-call local-label fallback", error);
        }
    }

    private void applyIncomingFallback(Context context, Object callerInfo, Object cacheEntry)
            throws Exception {
        if (context == null || callerInfo == null || cacheEntry == null) {
            return;
        }

        // Never replace a real contact's name/location.
        Object contactExists = getField(callerInfo, "contactExists");
        if (Boolean.TRUE.equals(contactExists)) {
            return;
        }

        String number = toString(getField(callerInfo, "phoneNumber"));
        String nativeDescription = toString(getField(callerInfo, "geoDescription"));
        String displayName = toString(getField(cacheEntry, "namePrimary"));

        // Preserve CNAP/business names. A name that is merely the number itself
        // is not a contact name and may still use the location line.
        if (!displayName.isEmpty() && !isSameDisplayedNumber(displayName, number)) {
            return;
        }

        if (PhoneGeoDatabase.hasUsableNativeLocation(nativeDescription)) {
            return;
        }

        boolean needsGeoLookup =
                PhoneGeoDatabase.needsSupplementalLookup(number, nativeDescription);
        if (needsGeoLookup) {
            String resolved = PhoneGeoDatabase.resolve(
                    context,
                    number,
                    toString(getField(callerInfo, "countryIso")),
                    nativeDescription,
                    moduleApkPath);
            if (!TextUtils.isEmpty(resolved) && !resolved.equals(nativeDescription)) {
                setField(cacheEntry, "location", resolved);
                setField(cacheEntry, "shouldShowLocation", true);
                return;
            }
        }

        if (!SpecialNumberDatabase.mayContain(number)) {
            return;
        }

        String specialLabel = SpecialNumberDatabase.lookup(context, number, moduleApkPath);
        if (!TextUtils.isEmpty(specialLabel)) {
            setField(cacheEntry, "location", specialLabel);
            setField(cacheEntry, "shouldShowLocation", true);
        }
    }

    private static boolean isSameDisplayedNumber(String displayedName, String number) {
        String displayedDigits = digitsOnly(displayedName);
        String numberDigits = digitsOnly(number);
        if (displayedDigits.startsWith("0086")) {
            displayedDigits = displayedDigits.substring(4);
        } else if (displayedDigits.startsWith("86")) {
            displayedDigits = displayedDigits.substring(2);
        }
        if (numberDigits.startsWith("0086")) {
            numberDigits = numberDigits.substring(4);
        } else if (numberDigits.startsWith("86")) {
            numberDigits = numberDigits.substring(2);
        }
        return !displayedDigits.isEmpty() && displayedDigits.equals(numberDigits);
    }

    private static String digitsOnly(String value) {
        StringBuilder digits = new StringBuilder(value == null ? 0 : value.length());
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c >= '0' && c <= '9') {
                    digits.append(c);
                }
            }
        }
        return digits.toString();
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
