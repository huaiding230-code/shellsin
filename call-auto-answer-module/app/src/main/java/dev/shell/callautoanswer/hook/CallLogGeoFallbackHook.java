package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.PhoneGeoDatabase;
import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Independent offline geo fallback for call-log rows.
 *
 * Runs after Dialer's complete loadData path has populated native geo and
 * ContactInfo, but before the row is returned to the UI for rendering.
 */
public final class CallLogGeoFallbackHook {
    private static final String TAG = "CallLogGeoFallback";
    private static final String TARGET_ADAPTER =
            "com.android.dialer.app.calllog.CallLogAdapter";
    private static final String TARGET_HOLDER =
            "com.android.dialer.app.calllog.CallLogListItemViewHolder";
    private static final String TARGET_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";
    private static final String TARGET_LIST_ITEM_HELPER =
            "com.android.dialer.app.calllog.CallLogListItemHelper";

    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);

    private final XposedModule module;
    private final String moduleApkPath;
    private XposedInterface.HookHandle specialNumberNameHookHandle;
    private XposedInterface.HookHandle loadDataHookHandle;

    private CallLogGeoFallbackHook(XposedModule module) {
        this.module = module;
        this.moduleApkPath = module.getModuleApplicationInfo().sourceDir;
    }

    public static void prepare(XposedModule module, ClassLoader loader) {
        CallLogGeoFallbackHook hook = new CallLogGeoFallbackHook(module);
        try {
            hook.installSpecialNumberLabelHook(loader);
        } catch (Throwable error) {
            Log.e(TAG, "Could not install special-number label hook", error);
        }
        try {
            hook.installLoadDataHook(loader);
        } catch (Throwable error) {
            Log.e(TAG, "Could not prepare call-log geo fallback", error);
        }
    }

    /**
     * Set the native primary-name fields for exact service-number matches
     * before Dialer builds the call-log row text and accessibility description.
     */
    private void installSpecialNumberLabelHook(ClassLoader loader) throws Exception {
        Class<?> helperClass = Class.forName(TARGET_LIST_ITEM_HELPER, false, loader);
        Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
        Method updatePhoneCallDetails = helperClass.getDeclaredMethod(
                "updatePhoneCallDetails", detailsClass);
        updatePhoneCallDetails.setAccessible(true);

        specialNumberNameHookHandle = module.hook(updatePhoneCallDetails)
                .setId("call-log-special-number-primary-name")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        Object details = chain.getArg(0);
                        String number = toString(getField(details, "number"));
                        if (SpecialNumberDatabase.mayContain(number)) {
                            Object listItemHelper = chain.getThisObject();
                            Object detailsHelper = getField(
                                    listItemHelper, "phoneCallDetailsHelper");
                            Context context = (Context) getField(detailsHelper, "context");
                            String specialLabel = SpecialNumberDatabase.lookup(
                                    context, number, moduleApkPath);
                            if (!TextUtils.isEmpty(specialLabel)) {
                                // getPreferredName() may choose either field according
                                // to the user's contact-name display-order preference.
                                setField(details, "namePrimary", specialLabel);
                                setField(details, "nameAlternative", specialLabel);
                            }
                        }
                    } catch (Throwable error) {
                        if (ERROR_LOGGED.compareAndSet(false, true)) {
                            Log.w(TAG, "Could not resolve special call-log name", error);
                        }
                    }
                    return chain.proceed();
                });

        Log.i(TAG, "Installed first-line special-number name hook");
    }

    private void installLoadDataHook(ClassLoader loader) throws Exception {
        Class<?> adapterClass = Class.forName(TARGET_ADAPTER, false, loader);
        Class<?> holderClass = Class.forName(TARGET_HOLDER, false, loader);
        Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
        Method loadData = adapterClass.getDeclaredMethod(
                "loadData", holderClass, long.class, detailsClass);
        loadData.setAccessible(true);

        loadDataHookHandle = module.hook(loadData)
                .setId("call-log-native-geo-fallback")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result)) {
                        return result;
                    }

                    try {
                        Object holder = chain.getArg(0);
                        Object details = chain.getArg(2);
                        if (applyFallback(holder, details)) {
                            // loadData already ran Dialer's native updater.
                            // Rebuild its normal location/date text only when
                            // the fallback actually changed geocode or type.
                            Object adapter = chain.getThisObject();
                            Object listItemHelper = getField(adapter, "callLogListItemHelper");
                            Method updateDetails = listItemHelper.getClass().getDeclaredMethod(
                                    "updatePhoneCallDetails", detailsClass);
                            updateDetails.setAccessible(true);
                            updateDetails.invoke(listItemHelper, details);
                        }
                    } catch (Throwable error) {
                        if (ERROR_LOGGED.compareAndSet(false, true)) {
                            Log.w(TAG, "Could not resolve offline call-log geo", error);
                        }
                    }
                    return result;
                });

        Log.i(TAG, "Installed post-loadData call-log geo fallback");
    }

    private boolean applyFallback(Object holder, Object details) throws Exception {
        String number = toString(getField(details, "number"));
        String nativeDescription = toString(getField(details, "geocode"));

        // Preserve the established ordinary phone.dat behavior exactly:
        // no contact rows, and no override of a useful native region.
        if (!TextUtils.isEmpty(toString(getField(details, "namePrimary")))) {
            return false;
        }
        if (PhoneGeoDatabase.hasUsableNativeLocation(nativeDescription)) {
            return false;
        }
        if (!PhoneGeoDatabase.needsSupplementalLookup(number, nativeDescription)) {
            return false;
        }

        Context context = getHolderContext(holder);
        if (context == null) {
            return false;
        }

        String resolved = PhoneGeoDatabase.resolve(
                context,
                number,
                toString(getField(details, "countryIso")),
                nativeDescription,
                moduleApkPath);
        if (!TextUtils.isEmpty(resolved) && !resolved.equals(nativeDescription)) {
            setField(details, "geocode", resolved);
            return true;
        }
        return false;
    }

    private static Context getHolderContext(Object holder) throws Exception {
        Object itemView = getField(holder, "itemView");
        return itemView instanceof View ? ((View) itemView).getContext() : null;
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
