package dev.shell.callautoanswer.hook;

import android.app.Application;
import android.content.Context;
import android.text.TextUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import dev.shell.callautoanswer.phonegeo.PhoneGeoDatabase;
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
    private static final String TARGET_HELPER =
            "com.android.dialer.app.calllog.CallLogListItemHelper";
    private static final String TARGET_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";


    private final XposedModule module;
    private final String moduleApkPath;
    private XposedInterface.HookHandle startupHookHandle;
    private XposedInterface.HookHandle geoHookHandle;

    private volatile boolean cachedFieldsReady;
    private Field numberField;
    private Field geocodeField;
    private Field countryIsoField;
    private Field phoneCallDetailsHelperField;
    private Field phoneCallDetailsContextField;

    private CallLogGeoFallbackHook(XposedModule module) {
        this.module = module;
        this.moduleApkPath = module.getModuleApplicationInfo().sourceDir;
    }

    public static void prepare(XposedModule module) {
        try {
            new CallLogGeoFallbackHook(module).installStartupHook();
        } catch (Throwable error) {
            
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
                        }
                        return chain.proceed();
                    });
            
        } catch (Throwable error) {
            
        }
    }

    private void applyFallback(Object listItemHelper, Object details) throws Exception {
        if (!ensureCachedFields(listItemHelper, details)) {
            return;
        }

        String number = toString(numberField.get(details));
        String nativeDescription = toString(geocodeField.get(details));
        if (!PhoneGeoDatabase.needsSupplementalLookup(number, nativeDescription)) {
            return;
        }

        Object phoneDetailsHelper = phoneCallDetailsHelperField.get(listItemHelper);
        Context context = phoneDetailsHelper == null
                ? null : (Context) phoneCallDetailsContextField.get(phoneDetailsHelper);
        if (context == null) {
            return;
        }

        String countryIso = toString(countryIsoField.get(details));
        String resolved = PhoneGeoDatabase.resolveEligible(
                context,
                number,
                countryIso,
                nativeDescription,
                moduleApkPath);

        // Keep the original native result if the supplemental database cannot resolve it.
        if (!TextUtils.isEmpty(resolved) && !resolved.equals(nativeDescription)) {
            geocodeField.set(details, resolved);
        }
    }

    private boolean ensureCachedFields(Object listItemHelper, Object details) throws Exception {
        if (cachedFieldsReady) {
            return true;
        }

        synchronized (this) {
            if (cachedFieldsReady) {
                return true;
            }

            Field resolvedNumberField = findField(details.getClass(), "number");
            Field resolvedGeocodeField = findField(details.getClass(), "geocode");
            Field resolvedCountryIsoField = findField(details.getClass(), "countryIso");
            Field resolvedHelperField =
                    findField(listItemHelper.getClass(), "phoneCallDetailsHelper");
            Object phoneDetailsHelper = resolvedHelperField.get(listItemHelper);
            if (phoneDetailsHelper == null) {
                return false;
            }
            Field resolvedContextField =
                    findField(phoneDetailsHelper.getClass(), "context");

            numberField = resolvedNumberField;
            geocodeField = resolvedGeocodeField;
            countryIsoField = resolvedCountryIsoField;
            phoneCallDetailsHelperField = resolvedHelperField;
            phoneCallDetailsContextField = resolvedContextField;
            cachedFieldsReady = true;
            return true;
        }
    }

    private static String toString(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }
}
