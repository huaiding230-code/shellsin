package dev.shell.callautoanswer.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.telecom.Call;
import android.view.View;
import android.view.ViewGroup;
import android.util.AttributeSet;
import android.widget.CompoundButton;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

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

    private WeakReference<Object> autoAnswerPreference = new WeakReference<>(null);
    private WeakReference<Object> callLogPreference = new WeakReference<>(null);
    private WeakReference<Object> autoAnswerScreen = new WeakReference<>(null);
    private WeakReference<Context> autoAnswerContext = new WeakReference<>(null);
    private WeakReference<Context> callLogContext = new WeakReference<>(null);

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) return;

        ClassLoader loader = param.getClassLoader();
        try {
            installPreferenceBindHook(loader);
            installSettingsHook(loader);
        } catch (Throwable ignored) {
        }
        try {
            installIncomingCallHook(loader);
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

        Object preference = switchClass.getConstructor(Context.class, AttributeSet.class).newInstance(context, null);
        SharedPreferences settings = getSettings(context);
        switchClass.getMethod("setChecked", boolean.class)
                .invoke(preference, settings.getBoolean(PREFERENCE_ENABLED, false));
        Object listener = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{listenerClass},
                (proxy, method, args) -> {
                    if (args != null && args.length == 2 && args[1] instanceof Boolean) {
                        settings.edit()
                                .putBoolean(PREFERENCE_ENABLED, (Boolean) args[1])
                                .apply();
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

        autoAnswerPreference = new WeakReference<>(preference);
        autoAnswerScreen = new WeakReference<>(screen);
        autoAnswerContext = new WeakReference<>(context);
        findAddPreference(groupClass, preferenceClass).invoke(screen, preference);

        Object callLogSwitch = switchClass
                .getConstructor(Context.class, AttributeSet.class)
                .newInstance(context, null);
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

        callLogPreference = new WeakReference<>(callLogSwitch);
        callLogContext = new WeakReference<>(context);
        findAddPreference(groupClass, preferenceClass).invoke(screen, callLogSwitch);
    }

    private void installPreferenceBindHook(ClassLoader loader) throws Exception {
        Class<?> switchClass = Class.forName(
                "androidx.preference.SwitchPreferenceCompat", true, loader);
        Class<?> holderClass = Class.forName(
                "androidx.preference.PreferenceViewHolder", false, loader);
        Method bindMethod = null;

        for (Method method : switchClass.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (Modifier.isPublic(method.getModifiers())
                    && method.getReturnType() == void.class
                    && parameters.length == 1
                    && parameters[0] == holderClass) {
                bindMethod = method;
                break;
            }
        }
        if (bindMethod == null) throw new NoSuchMethodException();

        hook(bindMethod)
                .setId("call-auto-answer-preference-bind")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object currentPreference = chain.getThisObject();
                    Object preference = autoAnswerPreference.get();
                    if (preference != null && preference == currentPreference) {
                        bindAutoAnswerPreference(chain.getArg(0));
                    } else {
                        Object callLog = callLogPreference.get();
                        if (callLog != null && callLog == currentPreference) {
                            bindCallLogPreference(chain.getArg(0));
                        }
                    }
                    return result;
                });
    }

    private void bindAutoAnswerPreference(Object holder) throws Exception {
        View itemView = findItemView(holder);
        if (itemView == null) return;

        TextView title = itemView.findViewById(android.R.id.title);
        if (title != null) {
            title.setText("AutoAns");
            title.setVisibility(View.VISIBLE);
        }

        TextView summary = itemView.findViewById(android.R.id.summary);
        if (summary != null) {
            summary.setVisibility(View.GONE);
        }

        CompoundButton switchView = findCompoundButton(itemView);
        Context context = autoAnswerContext.get();
        if (switchView != null && context != null) {
            switchView.setChecked(getSettings(context).getBoolean(PREFERENCE_ENABLED, false));
        }
    }

    private void bindCallLogPreference(Object holder) throws Exception {
        View itemView = findItemView(holder);
        if (itemView == null) return;

        TextView title = itemView.findViewById(android.R.id.title);
        if (title != null) {
            title.setText("CL Spoof");
            title.setVisibility(View.VISIBLE);
        }

        TextView summary = itemView.findViewById(android.R.id.summary);
        if (summary != null) {
            summary.setVisibility(View.GONE);
        }

        CompoundButton switchView = findCompoundButton(itemView);
        Context context = callLogContext.get();
        if (switchView != null && context != null) {
            switchView.setChecked(
                    getCallLogSettings(context)
                            .getBoolean(CALL_LOG_PREFERENCE_ENABLED, false));
        }
    }

    private static View findItemView(Object holder) throws IllegalAccessException {
        for (Field field : holder.getClass().getFields()) {
            if (View.class.isAssignableFrom(field.getType())) {
                Object value = field.get(holder);
                if (value instanceof View) return (View) value;
            }
        }
        return null;
    }

    private static CompoundButton findCompoundButton(View view) {
        if (view instanceof CompoundButton) return (CompoundButton) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                CompoundButton result = findCompoundButton(group.getChildAt(i));
                if (result != null) return result;
            }
        }
        return null;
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

    private void installIncomingCallHook(ClassLoader loader) throws Exception {
        Class<?> service = Class.forName(INCALL_SERVICE, false, loader);
        Method method = service.getDeclaredMethod("onCallAdded", Call.class);

        hook(method)
                .setId("call-auto-answer-on-call-added")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Context context = (Context) chain.getThisObject();
                    Call call = (Call) chain.getArg(0);
                    answerIfEnabled(context, call);
                    return result;
                });
    }

    private static void answerIfEnabled(Context context, Call call) {
        if (call == null || call.getState() != Call.STATE_RINGING) return;

        Call.Details details = call.getDetails();
        if (details == null
                || details.getCallDirection() != Call.Details.DIRECTION_INCOMING) return;

        if (!getSettings(context).getBoolean(PREFERENCE_ENABLED, false)) return;

        try {
            call.answer(details.getVideoState());
        } catch (Throwable ignored) {
        }
    }
}
