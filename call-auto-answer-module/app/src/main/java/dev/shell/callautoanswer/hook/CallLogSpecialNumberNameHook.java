package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.View;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Shows exact offline service-number names in the final call-log name TextView.
 *
 * Lookup is performed on Dialer's existing loadData worker thread. Rendering
 * reads only the in-memory cache and replaces the first-line TextView after
 * Dialer's own setNameView() has written it. No service, observer or polling.
 */
public final class CallLogSpecialNumberNameHook {
    private static final String TAG = "CallLogSpecialNumberName";
    private static final String TARGET_ADAPTER =
            "com.android.dialer.app.calllog.CallLogAdapter";
    private static final String TARGET_HOLDER =
            "com.android.dialer.app.calllog.CallLogListItemViewHolder";
    private static final String TARGET_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";
    private static final String TARGET_DETAILS_VIEWS =
            "com.android.dialer.app.calllog.PhoneCallDetailsViews";
    private static final String TARGET_DETAILS_HELPER =
            "com.android.dialer.app.calllog.PhoneCallDetailsHelper";

    // A short local cache: no database or file access occurs during UI rendering.
    // Empty values cache exact misses and avoid repeating database lookups.
    private static final LruCache<String, String> LABEL_CACHE = new LruCache<>(256);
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
            Log.e(TAG, "Could not install final first-line service-number hook", error);
        }
    }

    private void install(ClassLoader loader) throws Exception {
        Class<?> adapterClass = Class.forName(TARGET_ADAPTER, false, loader);
        Class<?> holderClass = Class.forName(TARGET_HOLDER, false, loader);
        Class<?> detailsClass = Class.forName(TARGET_DETAILS, false, loader);
        Class<?> detailsViewsClass = Class.forName(TARGET_DETAILS_VIEWS, false, loader);
        Class<?> detailsHelperClass = Class.forName(TARGET_DETAILS_HELPER, false, loader);

        Method loadData = adapterClass.getDeclaredMethod(
                "loadData", holderClass, long.class, detailsClass);
        loadData.setAccessible(true);
        module.hook(loadData)
                .setId("call-log-special-number-lookup-worker")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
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
                            LABEL_CACHE.put(number, TextUtils.isEmpty(label) ? "" : label);
                        }
                    } catch (Throwable error) {
                        logError("Could not look up service number on loadData worker", error);
                    }
                    return result;
                });

        // This is the exact final first-line write in LineageOS Dialer:
        // PhoneCallDetailsHelper.setNameView() calls nameView.setText().
        Method setNameView = detailsHelperClass.getDeclaredMethod(
                "setNameView", detailsViewsClass, detailsClass);
        setNameView.setAccessible(true);
        module.hook(setNameView)
                .setId("call-log-special-number-final-name-text")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        Object details = chain.getArg(1);
                        String number = toString(getField(details, "number"));
                        String label = LABEL_CACHE.get(number);
                        if (!TextUtils.isEmpty(label)) {
                            Object detailsViews = chain.getArg(0);
                            Object nameView = getField(detailsViews, "nameView");
                            if (nameView instanceof TextView) {
                                TextView textView = (TextView) nameView;
                                textView.setText(label);
                                textView.setTextDirection(View.TEXT_DIRECTION_INHERIT);
                            }
                        }
                    } catch (Throwable error) {
                        logError("Could not set final service-number name TextView", error);
                    }
                    return result;
                });

        Log.i(TAG, "Installed final name TextView hook");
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
