package dev.shell.callautoanswer.hook;

import io.github.libxposed.api.XposedModule;

/** Dedicated entry point for the on-demand call-log display editor. */
public final class CallLogDisplayNumberModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        try {
            CallLogDisplayNumberHook.install(
                    this,
                    param.getClassLoader(),
                    getModuleApplicationInfo().sourceDir);
        } catch (Throwable error) {
            log(io.github.libxposed.api.XposedInterface.PRIORITY_ERROR,
                    "CallLogDisplayNumber",
                    "Failed to initialize call-log display editor",
                    error);
        }
    }
}
