package dev.shell.callautoanswer.hook;


import io.github.libxposed.api.XposedModule;

import dev.shell.callautoanswer.config.FeatureConfig;

/** Independent entry point for fallback geo lookups on ordinary call-log rows. */
public final class CallLogGeoFallbackModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !FeatureConfig.isEnabled(this, FeatureConfig.CALL_LOG_GEO)) {
            return;
        }

        try {
            CallLogGeoFallbackHook.prepare(this);
        } catch (Throwable error) {
            
        }
    }
}
