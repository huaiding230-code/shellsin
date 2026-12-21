package dev.shell.launchericons;

import android.app.Application;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Holds the LSPosed Remote Preferences connection used by the editor. */
public final class LauncherIconApplication extends Application
        implements XposedServiceHelper.OnServiceListener {

    private static volatile XposedService sService;

    private final Object mServiceLock = new Object();
    private CountDownLatch mServiceBound = new CountDownLatch(1);
    private boolean mServiceListenerRegistered;

    public static XposedService getService() {
        return sService;
    }

    /**
     * Connect only for the one-time migration from old LSPosed Remote Preferences.
     * Ordinary icon reads and edits use the local store and never need this connection.
     */
    public XposedService awaitServiceForLegacyMigration(long timeoutMillis)
            throws InterruptedException {
        boolean registerListener = false;
        CountDownLatch serviceBound;

        synchronized (mServiceLock) {
            if (sService != null) return sService;

            if (!mServiceListenerRegistered) {
                mServiceListenerRegistered = true;
                registerListener = true;
            }
            serviceBound = mServiceBound;
        }

        if (registerListener) {
            XposedServiceHelper.registerListener(this);
        }

        serviceBound.await(timeoutMillis, TimeUnit.MILLISECONDS);
        return sService;
    }

    @Override
    public void onServiceBind(XposedService service) {
        synchronized (mServiceLock) {
            sService = service;
            mServiceBound.countDown();
        }
    }

    @Override
    public void onServiceDied(XposedService service) {
        synchronized (mServiceLock) {
            if (sService == service) {
                sService = null;
                mServiceBound = new CountDownLatch(1);
            }
        }
    }
}
