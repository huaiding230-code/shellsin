package dev.shell.callautoanswer.hook;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** Independent entry point for first-line service-number names in call history. */
public final class CallLogSpecialNumberNameModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        try {
            CallLogSpecialNumberNameHook.prepare(this, param.getClassLoader());
        } catch (Throwable error) {
            Log.e("CallLogSpecialNumberName",
                    "Failed to initialize first-line service-number names", error);
        }
    }
}
