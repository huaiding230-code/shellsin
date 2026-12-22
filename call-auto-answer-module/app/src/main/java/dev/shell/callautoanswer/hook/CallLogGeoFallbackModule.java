package dev.shell.callautoanswer.hook;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** Independent entry point for fallback geo lookups on ordinary call-log rows. */
public final class CallLogGeoFallbackModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        try {
            CallLogGeoFallbackHook.prepare(this);
        } catch (Throwable error) {
            Log.e("CallLogGeoFallback",
                    "Failed to initialize native call-log geo fallback", error);
        }
    }
}
