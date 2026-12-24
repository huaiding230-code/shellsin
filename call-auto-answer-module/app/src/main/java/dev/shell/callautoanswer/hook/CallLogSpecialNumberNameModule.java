package dev.shell.callautoanswer.hook;


import io.github.libxposed.api.XposedModule;

import dev.shell.callautoanswer.config.FeatureConfig;

/** Independent entry point for first-line service-number names in call history. */
public final class CallLogSpecialNumberNameModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !FeatureConfig.isEnabled(this, FeatureConfig.CALL_LOG_SPECIAL_NAME)) {
            return;
        }

        try {
            CallLogSpecialNumberNameHook.prepare(this, param.getClassLoader());
        } catch (Throwable error) {
            
        }
    }
}
