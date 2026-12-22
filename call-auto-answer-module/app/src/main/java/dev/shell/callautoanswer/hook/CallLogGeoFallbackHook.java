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

        installSpecialNumberDisplayHook(loader);
    }

    private void installSpecialNumberDisplayHook(ClassLoader loader) {
        try {
            Class<?> helperClass = Class.forName(
                    "com.android.dialer.app.calllog.PhoneCallDetailsHelper", false, loader);
            Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
            Method getCallTypeOrLocation = helperClass.getDeclaredMethod(
                    "getCallTypeOrLocation", detailsClass);
            getCallTypeOrLocation.setAccessible(true);

            module.hook(getCallTypeOrLocation)
                    .setId("call-log-special-number-display")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object original = chain.proceed();
                        try {
                            return resolveSpecialNumberDisplay(
                                    chain.getThisObject(), chain.getArg(0), original);
                        } catch (Throwable error) {
                            if (ERROR_LOGGED.compareAndSet(false, true)) {
                                Log.w(TAG, "Could not resolve call-log service label", error);
                            }
                            return original;
                        }
                    });
            Log.i(TAG, "Installed call-log service-number display fallback");
        } catch (Throwable error) {
            Log.e(TAG, "Could not install call-log service-number display fallback", error);
        }
    }

    private Object resolveSpecialNumberDisplay(Object helper, Object details, Object original)
            throws Exception {
        if (details == null) {
            return original;
        }

        if (Boolean.TRUE.equals(getField(details, "isSpam"))
                || Boolean.TRUE.equals(getField(details, "isBlocked"))) {
            return original;
        }

        // A real native region always wins. Country-only results such as
        // "中国" are not a region and allow the final exact-match fallback.
        // Return before even checking the special-number candidate prefixes.
        String nativeDescription = toString(getField(details, "geocode"));
        if (PhoneGeoDatabase.hasUsableNativeLocation(nativeDescription)) {
            return original;
        }

        String number = toString(getField(details, "number"));
        // This is only a lightweight number-shape/prefix gate. The special
        // database is opened and searched only if this uncommon candidate
        // test passes; ordinary 11-digit mobile numbers stop here.
        if (!SpecialNumberDatabase.mayContain(number)) {
            return original;
        }

        // Preserve a real contact's chosen name and label. Unknown callers,
        // including rows whose display name is just the number, can use the
        // exact service-number label in the same second-line position.
        String namePrimary = toString(getField(details, "namePrimary"));
        if (!namePrimary.isEmpty() && !isSameDisplayedNumber(namePrimary, number)) {
            return original;
        }

        Context context = (Context) getField(helper, "context");
        if (context == null) {
            return original;
        }

        String specialLabel = SpecialNumberDatabase.lookup(
                context, number, moduleApkPath);
        return TextUtils.isEmpty(specialLabel) ? original : specialLabel;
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
        // any extra ordinary geo lookup for those rows.
        if (!TextUtils.isEmpty(toString(getField(details, "namePrimary")))) {
            return;
        }

        String number = toString(getField(details, "number"));
        String nativeDescription = toString(getField(details, "geocode"));

        // Native region first. The ordinary offline mobile prefix database is
        // only consulted for empty/country-only native results.
        if (PhoneGeoDatabase.hasUsableNativeLocation(nativeDescription)) {
            return;
        }
        if (!PhoneGeoDatabase.needsSupplementalLookup(number, nativeDescription)) {
            return;
        }

        Object phoneDetailsHelper = getField(listItemHelper, "phoneCallDetailsHelper");
        Context context = (Context) getField(phoneDetailsHelper, "context");
        if (context == null) {
            return;
        }

        String resolved = PhoneGeoDatabase.resolve(
                context,
                number,
                toString(getField(details, "countryIso")),
                nativeDescription,
                moduleApkPath);
        if (!TextUtils.isEmpty(resolved) && !resolved.equals(nativeDescription)) {
            setField(details, "geocode", resolved);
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
