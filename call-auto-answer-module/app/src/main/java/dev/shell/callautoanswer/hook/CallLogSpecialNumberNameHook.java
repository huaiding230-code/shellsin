package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.util.Log;
import android.util.LruCache;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Displays exact offline service-number names in the call-log primary name row.
 *
 * The database lookup runs only in Dialer's existing loadData worker thread.
 * The final name fields are applied at setPhoneCallDetails(), immediately before
 * the native helper writes the first-line TextView. No service, observer or polling
 * is started, and the second-line location/date text is left untouched.
 */
public final class CallLogSpecialNumberNameHook {
    private static final String TAG = "CallLogSpecialNumberName";
    private static final String TARGET_ADAPTER =
            "com.android.dialer.app.calllog.CallLogAdapter";
    private static final String TARGET_HOLDER =
            "com.android.dialer.app.calllog.CallLogListItemViewHolder";
    private static final String TARGET_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";
    private static final String TARGET_LIST_ITEM_HELPER =
            "com.android.dialer.app.calllog.CallLogListItemHelper";

    private static final LruCache<Long, LabelValue> LABEL_CACHE = new LruCache<>(128);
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
            Log.e(TAG, "Could not install first-line service-number name hooks", error);
        }
    }

    private void install(ClassLoader loader) throws Exception {
        Class<?> adapterClass = Class.forName(TARGET_ADAPTER, false, loader);
        Class<?> holderClass = Class.forName(TARGET_HOLDER, false, loader);
        Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
        Class<?> helperClass = Class.forName(TARGET_LIST_ITEM_HELPER, false, loader);

        Method loadData = adapterClass.getDeclaredMethod(
                "loadData", holderClass, long.class, detailsClass);
        loadData.setAccessible(true);
        module.hook(loadData)
                .setId("call-log-special-number-lookup-worker")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    long rowId = ((Number) chain.getArg(1)).longValue();
                    LABEL_CACHE.remove(rowId);

                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result)) {
                        return result;
                    }

                    try {
                        Object holder = chain.getArg(0);
                        Object details = chain.getArg(2);
                        String number = toString(getField(details, "number"));
                        if (SpecialNumberDatabase.mayContain(number)) {
                            Context context = getHolderContext(holder);
                            String label = SpecialNumberDatabase.lookup(
                                    context, number, moduleApkPath);
                            if (label != null && !label.isEmpty()) {
                                LABEL_CACHE.put(rowId, new LabelValue(number, label));
                            }
                        }
                    } catch (Throwable error) {
                        logError("Could not look up service number on loadData worker", error);
                    }
                    return result;
                });

        Method setPhoneCallDetails = helperClass.getDeclaredMethod(
                "setPhoneCallDetails", holderClass, detailsClass);
        setPhoneCallDetails.setAccessible(true);
        module.hook(setPhoneCallDetails)
                .setId("call-log-special-number-primary-name-render")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        Object holder = chain.getArg(0);
                        Object details = chain.getArg(1);
                        long rowId = ((Number) getField(holder, "rowId")).longValue();
                        LabelValue value = LABEL_CACHE.get(rowId);
                        if (value != null
                                && value.number.equals(toString(getField(details, "number")))) {
                            // Both fields are set because getPreferredName() follows the
                            // user's name display-order preference.
                            setField(details, "namePrimary", value.label);
                            setField(details, "nameAlternative", value.label);
                        }
                    } catch (Throwable error) {
                        logError("Could not apply service number to first call-log line", error);
                    }
                    return chain.proceed();
                });

        Log.i(TAG, "Installed worker lookup and final first-line render hooks");
    }

    private static Context getHolderContext(Object holder) throws Exception {
        Object itemView = getField(holder, "itemView");
        return itemView instanceof View ? ((View) itemView).getContext() : null;
    }

    private static String toString(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static void logError(String message, Throwable error) {
        if (ERROR_LOGGED.compareAndSet(false, true)) {
            Log.w(TAG, message, error);
        }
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

    private static final class LabelValue {
        final String number;
        final String label;

        LabelValue(String number, String label) {
            this.number = number;
            this.label = label;
        }
    }
}
