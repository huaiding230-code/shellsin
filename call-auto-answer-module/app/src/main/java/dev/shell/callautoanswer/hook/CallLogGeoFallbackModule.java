package dev.shell.callautoanswer.hook;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** Independent entry point for offline call-log geo fallback. */
public final class CallLogGeoFallbackModule extends XposedModule {
    private static final String TARGET_PACKAGE = "com.android.dialer";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        try {
            CallLogGeoFallbackHook.prepare(this, param.getClassLoader());
        } catch (Throwable error) {
            Log.e("CallLogGeoFallback",
                    "Failed to initialize call-log geo fallback", error);
        }
    }
}
