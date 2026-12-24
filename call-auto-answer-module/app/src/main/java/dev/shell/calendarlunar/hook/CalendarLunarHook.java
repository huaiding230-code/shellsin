package dev.shell.calendarlunar.hook;

import android.content.Context;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import dev.shell.calendarlunar.data.CalendarLunarData;
import dev.shell.callautoanswer.config.FeatureConfig;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

/** Hooks only the existing LineageOS Etar calendar process. */
public final class CalendarLunarHook extends XposedModule {
    private static final String TARGET_PACKAGE = "org.lineageos.etar";
    private static final String LUNAR_UTILS = "com.android.calendar.LunarUtils";
    private static final String LUNAR_LOADER =
            "com.android.calendar.LunarUtils$LunarInfoLoader";

    private final List<HookHandle> hookHandles = new ArrayList<>();

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !FeatureConfig.isEnabled(this, FeatureConfig.CALENDAR_LUNAR)) {
            return;
        }

        ClassLoader loader = param.getClassLoader();
        try {
            installShowLunarHook(loader);
        } catch (Throwable ignored) {
        }
        try {
            installLunarDataHook(loader);
        } catch (Throwable ignored) {
        }
        try {
            bypassVendorLunarLoader(loader);
        } catch (Throwable ignored) {
        }
    }

    private void installShowLunarHook(ClassLoader loader) throws Exception {
        Class<?> lunarUtils = Class.forName(LUNAR_UTILS, false, loader);
        Method method = lunarUtils.getDeclaredMethod("showLunar", Context.class);

        HookHandle handle = hook(method)
                .setId("calendar-lunar-enable-display")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> true);
        hookHandles.add(handle);
    }

    private void installLunarDataHook(ClassLoader loader) throws Exception {
        Class<?> lunarUtils = Class.forName(LUNAR_UTILS, false, loader);
        Method method = lunarUtils.getDeclaredMethod(
                "get",
                Context.class,
                int.class,
                int.class,
                int.class,
                int.class,
                boolean.class,
                ArrayList.class);

        HookHandle handle = hook(method)
                .setId("calendar-lunar-local-data")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        int year = (Integer) chain.getArg(1);
                        int month = (Integer) chain.getArg(2);
                        int day = (Integer) chain.getArg(3);
                        int format = (Integer) chain.getArg(4);
                        boolean showBeforeFestival = (Boolean) chain.getArg(5);
                        @SuppressWarnings("unchecked")
                        ArrayList<String> output =
                                (ArrayList<String>) chain.getArg(6);
                        return CalendarLunarData.get(year, month, day, format,
                                showBeforeFestival, output);
                    } catch (Throwable ignored) {
                        return chain.proceed();
                    }
                });
        hookHandles.add(handle);
    }

    private void bypassVendorLunarLoader(ClassLoader loader) throws Exception {
        Class<?> loaderClass = Class.forName(LUNAR_LOADER, false, loader);
        for (Method method : loaderClass.getDeclaredMethods()) {
            if (!"load".equals(method.getName())) {
                continue;
            }

            Class<?>[] parameters = method.getParameterTypes();
            if (parameters.length == 0) {
                continue;
            }
            boolean integerArgumentsOnly = true;
            for (Class<?> parameter : parameters) {
                if (parameter != int.class) {
                    integerArgumentsOnly = false;
                    break;
                }
            }
            if (!integerArgumentsOnly) {
                continue;
            }

            HookHandle handle = hook(method)
                    .setId("calendar-lunar-disable-vendor-load-" + parameters.length)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> null);
            hookHandles.add(handle);
        }
    }
}
