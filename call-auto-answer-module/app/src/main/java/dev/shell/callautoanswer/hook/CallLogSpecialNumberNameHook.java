package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Adds offline service-number display names to Lineage Dialer's native
 * "no matching contact" display-name fallback.
 *
 * Lineage call-log flow:
 * PhoneCallDetails.updateDisplayNumber()
 *   -> PhoneNumberDisplayUtil.getDisplayNumber()
 *   -> PhoneNumberDisplayUtil.getDisplayName()
 *   -> PhoneCallDetailsHelper.setNameView() displays details.displayNumber
 *      when there is no preferred contact name.
 *
 * The lookup is performed in the caller's existing worker thread. No
 * background thread, service, observer, timer, or polling is created.
 */
public final class CallLogSpecialNumberNameHook {
    private static final String TAG = "CallLogSpecialNumberName";
    private static final String TARGET_DISPLAY_UTIL =
            "com.android.dialer.calllogutils.PhoneNumberDisplayUtil";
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
            Log.e(TAG, "Could not install native display-name fallback hook", error);
        }
    }

    private void install(ClassLoader loader) throws Exception {
        Class<?> displayUtilClass = Class.forName(TARGET_DISPLAY_UTIL, false, loader);
        Method getDisplayName = displayUtilClass.getDeclaredMethod(
                "getDisplayName",
                Context.class,
                CharSequence.class,
                int.class,
                boolean.class);
        getDisplayName.setAccessible(true);

        module.hook(getDisplayName)
                .setId("call-log-special-number-display-name-fallback")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object original = chain.proceed();

                    // Keep Lineage's native presentation names and voicemail text.
                    if (!TextUtils.isEmpty((CharSequence) original)) {
                        return original;
                    }

                    try {
                        Context context = (Context) chain.getArg(0);
                        CharSequence numberValue = (CharSequence) chain.getArg(1);
                        boolean isVoicemail = Boolean.TRUE.equals(chain.getArg(3));
                        if (isVoicemail || context == null || numberValue == null) {
                            return original;
                        }

                        String number = numberValue.toString();
                        if (!SpecialNumberDatabase.mayContain(number)) {
                            return original;
                        }

                        String label = SpecialNumberDatabase.lookup(
                                context, number, moduleApkPath);
                        return TextUtils.isEmpty(label) ? original : label;
                    } catch (Throwable error) {
                        logError("Could not resolve special-number display name", error);
                        return original;
                    }
                });

        Log.i(TAG, "Installed Lineage PhoneNumberDisplayUtil.getDisplayName hook");
    }

    private static void logError(String message, Throwable error) {
        if (ERROR_LOGGED.compareAndSet(false, true)) {
            Log.w(TAG, message, error);
        }
    }
}
