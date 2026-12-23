package dev.shell.callautoanswer.hook;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.telecom.Call;
import android.util.AttributeSet;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

import dev.shell.callautoanswer.config.FeatureConfig;

public final class CallAutoAnswerHook extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";
    private static final String SETTINGS_FRAGMENT =
            "com.android.dialer.app.settings.DialerSettingsActivity$PrefsFragment";
    private static final String INCALL_SERVICE = "com.android.incallui.InCallServiceImpl";
    private static final String PREFERENCE_FILE = "call_auto_answer";
    private static final String PREFERENCE_ENABLED = "enabled";
    private static final String CALL_LOG_PREFERENCE_FILE =
            "call_log_display_number_feature";
    private static final String CALL_LOG_PREFERENCE_ENABLED = "enabled";

    private WeakReference<Object> autoAnswerScreen = new WeakReference<>(null);
    private HookHandle incomingCallHook;
    private HookHandle startupRestoreHook;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !FeatureConfig.isEnabled(this, FeatureConfig.AUTO_ANSWER)) return;

        try {
            installStartupRestoreHook(param.getClassLoader());
        } catch (Throwable ignored) {
        }
    }

    private void installSettingsHook(ClassLoader loader) throws Exception {
        Class<?> fragment = Class.forName(SETTINGS_FRAGMENT, false, loader);
        Method method = fragment.getDeclaredMethod(
                "onCreatePreferences", Bundle.class, String.class);

        hook(method)
                .setId("call-auto-answer-settings")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    addAutoAnswerPreference(chain.getThisObject());
                    return result;
                });
    }

    private void installStartupRestoreHook(ClassLoader loader) throws Exception {
        Method attachMethod = Application.class.getDeclaredMethod("attach", Context.class);

        startupRestoreHook = hook(attachMethod)
                .setId("call-auto-answer-startup-restore")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();

                    HookHandle handle = startupRestoreHook;
                    startupRestoreHook = null;
                    if (handle != null) handle.unhook();

                    Context context = (Context) chain.getArg(0);
                    if (context != null) {
                        boolean enabled = FeatureConfig.isEnabled(
                                CallAutoAnswerHook.this, FeatureConfig.AUTO_ANSWER);
                        setIncomingCallHookEnabled(loader, enabled);
                    }
                    return result;
                });
    }

    private void addAutoAnswerPreference(Object fragment) throws Exception {
        ClassLoader loader = fragment.getClass().getClassLoader();
        Class<?> fragmentClass = Class.forName(
                "androidx.preference.PreferenceFragmentCompat", false, loader);
        Context context = (Context) fragmentClass.getMethod("getContext").invoke(fragment);
        Object screen = fragmentClass.getMethod("getPreferenceScreen").invoke(fragment);
        if (context == null || screen == null || autoAnswerScreen.get() == screen) return;

        Class<?> switchClass = Class.forName(
                "androidx.preference.SwitchPreferenceCompat", true, loader);
        Class<?> preferenceClass = Class.forName(
                "androidx.preference.Preference", false, loader);
        Class<?> groupClass = Class.forName(
                "androidx.preference.PreferenceGroup", false, loader);
        Class<?> listenerClass = Class.forName(
                "androidx.preference.Preference$OnPreferenceChangeListener", false, loader);

        Object preference = switchClass.getConstructor(Context.class, AttributeSet.class)
                .newInstance(context, null);
        preferenceClass.getMethod("setTitle", CharSequence.class)
                .invoke(preference, "AutoAns");
        preferenceClass.getMethod("setSummary", CharSequence.class)
                .invoke(preference, "");

        SharedPreferences settings = getSettings(context);
        switchClass.getMethod("setChecked", boolean.class)
                .invoke(preference, settings.getBoolean(PREFERENCE_ENABLED, false));
        Object listener = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{listenerClass},
                (proxy, method, args) -> {
                    if (args != null && args.length == 2 && args[1] instanceof Boolean) {
                        boolean enabled = (Boolean) args[1];
                        settings.edit().putBoolean(PREFERENCE_ENABLED, enabled).apply();
                        setIncomingCallHookEnabled(loader, enabled);
                        return true;
                    }
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(method.getName())) return "AutoAnswerPreferenceListener";
                    return true;
                });

        findSingleArgumentMethod(
                preferenceClass, listenerClass, void.class).invoke(preference, listener);

        autoAnswerScreen = new WeakReference<>(screen);
        findAddPreference(groupClass, preferenceClass).invoke(screen, preference);

        Object callLogSwitch = switchClass
                .getConstructor(Context.class, AttributeSet.class)
                .newInstance(context, null);
        preferenceClass.getMethod("setTitle", CharSequence.class)
                .invoke(callLogSwitch, "CL Spoof");
        preferenceClass.getMethod("setSummary", CharSequence.class)
                .invoke(callLogSwitch, "");
        SharedPreferences callLogSettings = getCallLogSettings(context);
        switchClass.getMethod("setChecked", boolean.class)
                .invoke(callLogSwitch,
                        callLogSettings.getBoolean(CALL_LOG_PREFERENCE_ENABLED, false));
        Object callLogListener = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{listenerClass},
                (proxy, method, args) -> {
                    if (args != null && args.length == 2 && args[1] instanceof Boolean) {
                        CallLogDisplayNumberHook.setEnabled(context, (Boolean) args[1]);
                        return true;
                    }
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(method.getName())) return "CallLogSpoofPreferenceListener";
                    return true;
                });
        findSingleArgumentMethod(
                preferenceClass, listenerClass, void.class)
                .invoke(callLogSwitch, callLogListener);

        findAddPreference(groupClass, preferenceClass).invoke(screen, callLogSwitch);
    }

    private static SharedPreferences getCallLogSettings(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return app.getSharedPreferences(CALL_LOG_PREFERENCE_FILE, Context.MODE_PRIVATE);
    }

    private static SharedPreferences getSettings(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return app.getSharedPreferences(PREFERENCE_FILE, Context.MODE_PRIVATE);
    }

    private static Method findSingleArgumentMethod(
            Class<?> owner, Class<?> parameter, Class<?> returnType)
            throws NoSuchMethodException {
        for (Method method : owner.getMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (Modifier.isPublic(method.getModifiers())
                    && method.getReturnType() == returnType
                    && parameters.length == 1
                    && parameters[0] == parameter) {
                return method;
            }
        }
        throw new NoSuchMethodException();
    }

    private static Method findAddPreference(Class<?> group, Class<?> preference)
            throws NoSuchMethodException {
        for (Method method : group.getMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (Modifier.isPublic(method.getModifiers())
                    && method.getReturnType() == boolean.class
                    && parameters.length == 1
                    && parameters[0] == preference) {
                return method;
            }
        }
        throw new NoSuchMethodException();
    }

    private synchronized void setIncomingCallHookEnabled(ClassLoader loader, boolean enabled) {
        if (!enabled) {
            HookHandle handle = incomingCallHook;
            incomingCallHook = null;
            if (handle != null) handle.unhook();
            return;
        }

        if (incomingCallHook != null) return;

        try {
            Class<?> service = Class.forName(INCALL_SERVICE, false, loader);
            Method method = service.getDeclaredMethod("onCallAdded", Call.class);

            incomingCallHook = hook(method)
                    .setId("call-auto-answer-on-call-added")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        answerIncomingCall((Call) chain.getArg(0));
                        return result;
                    });
        } catch (Throwable ignored) {
        }
    }

    private static void answerIncomingCall(Call call) {
        if (call == null || call.getState() != Call.STATE_RINGING) return;

        Call.Details details = call.getDetails();
        if (details == null
                || details.getCallDirection() != Call.Details.DIRECTION_INCOMING) return;

        try {
            call.answer(details.getVideoState());
        } catch (Throwable ignored) {
        }
    }
}
