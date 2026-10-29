package com.zettabridge.launcher;

import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs a plugin's services in-process. They are not in the launcher's manifest, so the system
 * cannot start them: startService/bindService for a plugin service (by class, or by an action
 * from its manifest intent filters) create it here and drive its lifecycle on the main thread,
 * as ActivityThread would. Service.attach gets an IActivityManager proxy so stopSelf and
 * startForeground come back here instead of reaching the system with an unknown token.
 */
final class PluginServices {
    private static final String TAG = "zb-launcher";

    private static final class Running {
        final Service service;
        final ComponentName name;
        boolean started;
        int lastStartId;
        IBinder binder;
        Intent bindIntent;
        final List<ServiceConnection> connections = new ArrayList<>();

        Running(Service service, ComponentName name) {
            this.service = service;
            this.name = name;
        }
    }

    private final LoadedPlugin plugin;
    private final String hostPackage;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Touched on the main thread only. */
    private final Map<String, Running> running = new HashMap<>();
    private final Set<ServiceConnection> bound = Collections.synchronizedSet(new HashSet<>());
    private Map<String, String> actions;
    private Object activityManager;

    PluginServices(LoadedPlugin plugin, String hostPackage) {
        this.plugin = plugin;
        this.hostPackage = hostPackage;
    }

    /** The plugin service class an intent names, or null when it is not one of ours. */
    synchronized String resolve(Intent intent) {
        if (intent == null) return null;
        ComponentName c = intent.getComponent();
        if (c != null) return plugin.services.containsKey(c.getClassName()) ? c.getClassName() : null;
        String pkg = intent.getPackage();
        if (pkg != null && !pkg.equals(plugin.packageName) && !pkg.equals(hostPackage)) return null;
        if (intent.getAction() == null) return null;
        if (actions == null) actions = ManifestReader.serviceActions(plugin.resources, plugin.packageName);
        return actions.get(intent.getAction());
    }

    ComponentName start(String cls, Intent intent) {
        main.post(() -> {
            Running r = running(cls);
            if (r == null) return;
            r.started = true;
            intent.setExtrasClassLoader(plugin.classLoader);
            try {
                r.service.onStartCommand(intent, 0, ++r.lastStartId);
            } catch (Throwable t) {
                Diagnostics.report(plugin.application, "plugin service " + cls + ": onStartCommand failed", t, false);
            }
        });
        return new ComponentName(plugin.packageName, cls);
    }

    void stop(String cls) {
        main.post(() -> {
            Running r = running.get(cls);
            if (r == null) return;
            r.started = false;
            destroyIfIdle(r);
        });
    }

    void bind(String cls, Intent intent, ServiceConnection conn) {
        bound.add(conn);
        // ponytail: one binder per service (the first bind intent's); real Android keys onBind by intent.
        main.post(() -> {
            Running r = running(cls);
            if (r == null) return;
            if (r.bindIntent == null) {
                r.bindIntent = intent;
                intent.setExtrasClassLoader(plugin.classLoader);
                try {
                    r.binder = r.service.onBind(intent);
                } catch (Throwable t) {
                    Diagnostics.report(plugin.application, "plugin service " + cls + ": onBind failed", t, false);
                }
            }
            if (!r.connections.contains(conn)) r.connections.add(conn);
            if (r.binder != null) conn.onServiceConnected(r.name, r.binder);
        });
    }

    /** False when conn is not bound to a plugin service. */
    boolean unbind(ServiceConnection conn) {
        if (!bound.remove(conn)) return false;
        main.post(() -> {
            for (Running r : new ArrayList<>(running.values())) {
                if (r.connections.remove(conn)) destroyIfIdle(r);
            }
        });
        return true;
    }

    private Running running(String cls) {
        Running r = running.get(cls);
        if (r != null) return r;
        try {
            Service s = (Service) plugin.classLoader.loadClass(cls).getDeclaredConstructor().newInstance();
            attach(s, cls);
            s.onCreate();
            r = new Running(s, new ComponentName(plugin.packageName, cls));
            running.put(cls, r);
            Log.i(TAG, "plugin " + plugin.packageName + ": service " + cls + " created");
            return r;
        } catch (Throwable t) {
            Diagnostics.report(plugin.application, "plugin service " + cls + " failed to start", t, false);
            return null;
        }
    }

    private void destroyIfIdle(Running r) {
        if (r.started || !r.connections.isEmpty()) return;
        running.remove(r.name.getClassName());
        try {
            if (r.bindIntent != null) r.service.onUnbind(r.bindIntent);
            r.service.onDestroy();
        } catch (Throwable t) {
            Log.w(TAG, "plugin service " + r.name.getClassName() + ": onDestroy failed", t);
        }
        Log.i(TAG, "plugin " + plugin.packageName + ": service " + r.name.getClassName() + " destroyed");
    }

    /** Service.attach(Context, ActivityThread, String className, IBinder token, Application, Object activityManager). */
    private void attach(Service s, String cls) throws Exception {
        Method attach = null;
        for (Method m : Service.class.getDeclaredMethods()) {
            if (m.getName().equals("attach") && m.getParameterTypes().length == 6) attach = m;
        }
        if (attach == null) throw new NoSuchMethodException("Service.attach");
        attach.setAccessible(true);
        Object thread = Reflect.method(Class.forName("android.app.ActivityThread"), "currentActivityThread").invoke(null);
        attach.invoke(s, plugin.application.getBaseContext(), thread, cls, new Binder(), plugin.application,
                activityManager());
    }

    /** IActivityManager that keeps stopSelf and startForeground for plugin services local. */
    private Object activityManager() throws Exception {
        if (activityManager != null) return activityManager;
        Class<?> iam = Class.forName("android.app.IActivityManager");
        Object real = Reflect.method(android.app.ActivityManager.class, "getService").invoke(null);
        activityManager = Proxy.newProxyInstance(iam.getClassLoader(), new Class<?>[] {iam}, (proxy, m, args) -> {
            switch (m.getName()) {
                case "stopServiceToken": {
                    // stopSelf(startId): stop unless a newer start arrived (startId < 0 is stopSelf()).
                    String cls = ((ComponentName) args[0]).getClassName();
                    int startId = (Integer) args[2];
                    Running r = running.get(cls);
                    if (r == null) return false;
                    if (startId >= 0 && startId != r.lastStartId) return false;
                    stop(cls);
                    return true;
                }
                case "setServiceForeground":
                    // ponytail: no foreground notification; the :guest process is alive while the app is open.
                    return null;
                default:
                    try {
                        return m.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
            }
        });
        return activityManager;
    }
}
