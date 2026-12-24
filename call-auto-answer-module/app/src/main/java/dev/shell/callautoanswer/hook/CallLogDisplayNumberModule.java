package dev.shell.callautoanswer.hook;


import io.github.libxposed.api.XposedModule;

import dev.shell.callautoanswer.config.FeatureConfig;

/** Dedicated entry point for the on-demand call-log display editor. */
public final class CallLogDisplayNumberModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())
                || !FeatureConfig.isEnabled(this, FeatureConfig.CALL_LOG_EDIT)) {
            return;
        }

        try {
            CallLogDisplayNumberHook.prepare(this);
        } catch (Throwable error) {
            
        }
    }
}
