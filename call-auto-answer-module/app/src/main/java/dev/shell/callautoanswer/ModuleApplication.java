package dev.shell.callautoanswer;

import android.app.Application;

import java.util.concurrent.CopyOnWriteArraySet;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/** Acquires the framework configuration service while the module settings app is open. */
public final class ModuleApplication extends Application
        implements XposedServiceHelper.OnServiceListener {

    public interface ServiceStateListener {
        void onServiceStateChanged(XposedService service);
    }

    private static volatile XposedService service;
    private static final CopyOnWriteArraySet<ServiceStateListener> listeners =
            new CopyOnWriteArraySet<>();

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(this);
    }

    public static XposedService getService() {
        return service;
    }

    public static void addServiceStateListener(
            ServiceStateListener listener, boolean notifyImmediately) {
        listeners.add(listener);
        if (notifyImmediately) listener.onServiceStateChanged(service);
    }

    public static void removeServiceStateListener(ServiceStateListener listener) {
        listeners.remove(listener);
    }

    private static void notifyListeners(XposedService current) {
        for (ServiceStateListener listener : listeners) {
            if (listeners.contains(listener)) listener.onServiceStateChanged(current);
        }
    }

    @Override
    public void onServiceBind(XposedService current) {
        service = current;
        notifyListeners(current);
    }

    @Override
    public void onServiceDied(XposedService deadService) {
        if (service == deadService) {
            service = null;
            notifyListeners(null);
        }
    }
}