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
            CallLogDisplayNumberHook.prepare(this);
        } catch (Throwable error) {
            
        }
    }
}
