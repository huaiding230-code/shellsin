package dev.shell.launchericons.hook;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Bundle;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;
import android.os.UserHandle;
import android.net.Uri;
import android.util.Log;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Replaces only the icon Drawable supplied to Trebuchet's normal app-icon loading pipeline.
 * Labels continue to be overridden on ItemInfo after the original cache entry is applied.
 */
public final class LauncherIconHook extends XposedModule {
    public static final String TARGET_PACKAGE = "com.android.launcher3";
    public static final String PREFS_GROUP = "trebuchet_icon_overrides";
    private static final String TAG = "TrebuchetIconHook";
    private static final String CACHE_HOOK_ID = "trebuchet-icon-label-override";
    private static final String SOURCE_HOOK_ID = "trebuchet-icon-source-override";
    private static final String EXTRA_EDIT_COMPONENT = "dev.shell.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER = "dev.shell.launchericons.EDIT_USER";
    private static final String EXTRA_EDIT_ICON = "dev.shell.launchericons.EDIT_ICON";
    private static final String EXTRA_EDIT_LABEL = "dev.shell.launchericons.EDIT_LABEL";
    private static final String EXTRA_EDITOR_RESULT_RECEIVER =
            "dev.shell.launchericons.EDITOR_RESULT_RECEIVER";
    private static final int RESULT_EDITOR_CHANGED = 1;
    private static final int RESULT_EDITOR_URI_GRANTS = 2;
    private static final String EXTRA_EDITOR_URI_GRANTS =
            "dev.shell.launchericons.EDITOR_URI_GRANTS";
    private static final String LOCAL_ICON_AUTHORITY = "dev.shell.launchericons.icons";
    private static final String HOST_OVERRIDE_PREFS = "launchericons_local_override_cache";
    private static final String HOST_OVERRIDE_INITIALIZED = "__initialized";
    private static final Uri LOCAL_OVERRIDES_URI =
            Uri.parse("content://" + LOCAL_ICON_AUTHORITY + "/overrides");
    private static final String MODULE_PACKAGE = "dev.shell.launchericons";
    private static final String MODULE_ACTIVITY =
            "dev.shell.launchericons.MainActivity";

    // Persisted in the module's local provider; no Remote Preferences reads during normal use.
    private final Map<String, String> mOverrideValues = new ConcurrentHashMap<>();
    private final Object mOverrideLock = new Object();
    private final AtomicBoolean mLocalOverridesReady = new AtomicBoolean(false);
    private final LruCache<String, Bitmap> mIconBitmapCache =
            new LruCache<String, Bitmap>(8 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return Math.max(1, value.getByteCount());
                }
            };
    // The monochrome mask is also expensive to rebuild; cache its immutable ConstantState.
    private final LruCache<String, Drawable.ConstantState> mMonochromeLayerCache =
            new LruCache<String, Drawable.ConstantState>(4 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Drawable.ConstantState value) {
                    return 192 * 192 * 4;
                }
            };
    // Mark components whose custom Drawable entered Trebuchet's native source-icon pipeline.
    private final Set<String> mNativeIconOverrides = ConcurrentHashMap.newKeySet();
    // Fallback preserves custom colour icons if this ROM does not call the hooked IconProvider path.
    private final Map<String, Object> mFallbackBitmapInfoCache = new ConcurrentHashMap<>();
    private volatile ClassLoader mTargetClassLoader;
    private volatile Object mIconCacheInstance;
    private volatile Context mLauncherApplicationContext;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }

        mTargetClassLoader = param.getClassLoader();

        // The edit-menu hook does not depend on remote preferences or icon replacement.
        // Install it first so an unrelated icon-hook failure cannot disable the menu.
        try {
            installLongPressEditMenuHooks(mTargetClassLoader);
            log(Log.INFO, TAG, "Long-press Edit Name hook installed");
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to initialize long-press Edit Name hook", error);
        }

        try {
            installIconCacheHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to initialize icon cache hook", error);
        }

        try {
            installIconSourceHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to initialize icon source hook", error);
        }
    }

    /**
     * Load the persistent local configuration once, then receive local provider change events.
     * Only a pre-local version is migrated from LSPosed Remote Preferences, and that migration
     * is guarded by a durable marker in the provider.
     */
    private void ensureLocalOverridesLoaded(Context context) {
        if (context == null) return;
        mLauncherApplicationContext = context.getApplicationContext();
        if (mLocalOverridesReady.get()) return;

        synchronized (mOverrideLock) {
            if (mLocalOverridesReady.get()) return;

            // Normal launcher starts read only Trebuchet's own persistent cache.
            // The module Provider is consulted only once when this cache has never
            // been initialized, not on every icon load or after each resume.
            if (loadHostOverrideSnapshot(context)) {
                mLocalOverridesReady.set(true);
                return;
            }

            boolean loadedLocalStore = false;
            try {
                Bundle snapshot = readLocalOverrideSnapshot(context);
                if (snapshot != null && snapshot.getBoolean(
                        dev.shell.launchericons.LocalIconProvider.EXTRA_INITIALIZED, false)) {
                    replaceOverrideSnapshot(snapshot);
                    loadedLocalStore = true;
                }
            } catch (Throwable error) {
                log(Log.DEBUG, TAG, "Local override store is not initialized or accessible", error);
            }

            if (!loadedLocalStore) {
                // Older versions kept these mappings in LSPosed Remote Preferences.
                // Migrate them once into Trebuchet's own persistent cache.
                loadedLocalStore = loadLegacyOverridesInMemory(context);
            }
            if (!loadedLocalStore) {
                mOverrideValues.clear();
                persistHostOverrideSnapshot(context);
            }
            mLocalOverridesReady.set(true);
        }
    }

    private boolean loadHostOverrideSnapshot(Context context) {
        SharedPreferences hostPreferences =
                context.getSharedPreferences(HOST_OVERRIDE_PREFS, Context.MODE_PRIVATE);
        if (!hostPreferences.getBoolean(HOST_OVERRIDE_INITIALIZED, false)) return false;

        synchronized (mOverrideLock) {
            mOverrideValues.clear();
            for (Map.Entry<String, ?> entry : hostPreferences.getAll().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (!HOST_OVERRIDE_INITIALIZED.equals(key)
                        && (key.startsWith("label:") || key.startsWith("icon:"))
                        && value instanceof String) {
                    mOverrideValues.put(key, (String) value);
                }
            }
        }
        return true;
    }

    private void persistHostOverrideSnapshot(Context context) {
        SharedPreferences.Editor editor = context
                .getSharedPreferences(HOST_OVERRIDE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .putBoolean(HOST_OVERRIDE_INITIALIZED, true);
        for (Map.Entry<String, String> entry : mOverrideValues.entrySet()) {
            editor.putString(entry.getKey(), entry.getValue());
        }
        if (!editor.commit()) {
            log(Log.WARN, TAG, "Unable to persist the local launcher override cache");
        }
    }

    private boolean loadLegacyOverridesInMemory(Context context) {
        if ((getFrameworkProperties() & PROP_CAP_REMOTE) == 0) return false;
        try {
            SharedPreferences legacy = getRemotePreferences(PREFS_GROUP);
            Map<String, String> values = new HashMap<>();
            for (Map.Entry<String, ?> entry : legacy.getAll().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if ((key.startsWith("label:") || key.startsWith("icon:"))
                        && value instanceof String) {
                    values.put(key, (String) value);
                }
            }
            synchronized (mOverrideLock) {
                mOverrideValues.clear();
                mOverrideValues.putAll(values);
            }
            persistHostOverrideSnapshot(context);
            return true;
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to read legacy override snapshot", error);
            return false;
        }
    }

    private Bundle readLocalOverrideSnapshot(Context context) {
        return context.getContentResolver().call(
                LOCAL_OVERRIDES_URI,
                dev.shell.launchericons.LocalIconProvider.METHOD_GET_OVERRIDES,
                null, null);
    }

    private void replaceOverrideSnapshot(Bundle snapshot) {
        ArrayList<String> keys = snapshot.getStringArrayList(
                dev.shell.launchericons.LocalIconProvider.EXTRA_KEYS);
        ArrayList<String> values = snapshot.getStringArrayList(
                dev.shell.launchericons.LocalIconProvider.EXTRA_VALUES);
        Map<String, String> updated = new HashMap<>();
        if (keys != null && values != null) {
            for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
                String key = keys.get(i);
                String value = values.get(i);
                if (key != null && value != null
                        && (key.startsWith("label:") || key.startsWith("icon:"))) {
                    updated.put(key, value);
                }
            }
        }

        synchronized (mOverrideLock) {
            mOverrideValues.clear();
            mOverrideValues.putAll(updated);
        }
        Context context = mLauncherApplicationContext;
        if (context != null) persistHostOverrideSnapshot(context);
    }

    /** Applies only the component delta sent by the editor after a successful save/reset. */
    private void persistEditorUriGrants(Context context, Bundle result) {
        if (context == null || result == null) return;
        ArrayList<String> uris = result.getStringArrayList(EXTRA_EDITOR_URI_GRANTS);
        if (uris == null || uris.isEmpty()) return;

        int grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        for (String value : uris) {
            if (value == null || value.isEmpty()) continue;
            try {
                context.getContentResolver().takePersistableUriPermission(
                        Uri.parse(value), grantFlags);
            } catch (Throwable error) {
                log(Log.WARN, TAG, "Unable to persist launcher access to an icon URI", error);
            }
        }
    }

    private void applyEditorOverrideChanges(Bundle result) {
        if (result == null) return;

        String flattened = result.getString(EXTRA_EDIT_COMPONENT);
        UserHandle user = result.getParcelable(EXTRA_EDIT_USER, UserHandle.class);
        if (flattened == null || flattened.isEmpty() || user == null) return;
        ComponentName component = ComponentName.unflattenFromString(flattened);
        if (component == null) return;

        Context context = mLauncherApplicationContext;
        if (context == null && mIconCacheInstance != null) {
            try {
                context = getLauncherContext(mIconCacheInstance);
            } catch (Throwable ignored) {
                // The launcher context is normally captured by the icon-loading hook.
            }
        }
        if (context == null) {
            log(Log.WARN, TAG, "Cannot apply editor result without launcher context");
            return;
        }
        ensureLocalOverridesLoaded(context);

        String base = user.hashCode() + ":" + component.flattenToString();
        ArrayList<String> keys = result.getStringArrayList(
                dev.shell.launchericons.LocalIconProvider.EXTRA_KEYS);
        ArrayList<String> values = result.getStringArrayList(
                dev.shell.launchericons.LocalIconProvider.EXTRA_VALUES);
        ArrayList<String> removeKeys = result.getStringArrayList(
                dev.shell.launchericons.LocalIconProvider.EXTRA_REMOVE_KEYS);

        ArrayList<String> changedKeys = new ArrayList<>();
        ArrayList<String> changedPutKeys = new ArrayList<>();
        ArrayList<String> changedPutValues = new ArrayList<>();
        ArrayList<String> changedRemovals = new ArrayList<>();
        String previousIcon = null;
        boolean iconChanged = false;

        synchronized (mOverrideLock) {
            if (removeKeys != null) {
                for (String key : removeKeys) {
                    if (!(("label:" + base).equals(key) || ("icon:" + base).equals(key))) {
                        continue;
                    }
                    if (mOverrideValues.containsKey(key)) {
                        String previous = mOverrideValues.remove(key);
                        changedKeys.add(key);
                        changedRemovals.add(key);
                        if (key.startsWith("icon:")) {
                            previousIcon = previous;
                            iconChanged = true;
                        }
                    }
                }
            }

            if (keys != null && values != null) {
                for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
                    String key = keys.get(i);
                    String value = values.get(i);
                    if (value == null
                            || !(("label:" + base).equals(key) || ("icon:" + base).equals(key))) {
                        continue;
                    }
                    String previous = mOverrideValues.get(key);
                    if (!Objects.equals(previous, value)) {
                        mOverrideValues.put(key, value);
                        changedKeys.add(key);
                        changedPutKeys.add(key);
                        changedPutValues.add(value);
                        if (key.startsWith("icon:")) {
                            previousIcon = previous;
                            iconChanged = true;
                        }
                    }
                }
            }
        }

        // No effective change means no cache write and no launcher refresh.
        if (changedKeys.isEmpty()) return;

        persistHostOverrideDelta(
                context, changedPutKeys, changedPutValues, changedRemovals);

        if (iconChanged) {
            mNativeIconOverrides.remove(base);
            if (previousIcon != null) {
                String cacheKey = user.hashCode() + ":" + previousIcon;
                mIconBitmapCache.remove(cacheKey);
                mMonochromeLayerCache.remove(cacheKey);
                mFallbackBitmapInfoCache.remove(cacheKey);
                File hostCache = getHostIconCacheFile(context, user.hashCode(), previousIcon);
                if (hostCache != null) hostCache.delete();
            }
        }

        // One component only; do not invalidate every activity in the package.
        refreshComponent(component, user);
    }

    private void persistHostOverrideDelta(
            Context context,
            List<String> changedPutKeys,
            List<String> changedPutValues,
            List<String> changedRemovals) {
        SharedPreferences.Editor editor = context
                .getSharedPreferences(HOST_OVERRIDE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(HOST_OVERRIDE_INITIALIZED, true);
        for (String key : changedRemovals) {
            editor.remove(key);
        }
        for (int i = 0; i < Math.min(changedPutKeys.size(), changedPutValues.size()); i++) {
            editor.putString(changedPutKeys.get(i), changedPutValues.get(i));
        }
        if (!editor.commit()) {
            log(Log.WARN, TAG, "Unable to persist the changed launcher override; rewriting cache");
            persistHostOverrideSnapshot(context);
        }
    }

    private void installIconCacheHook(ClassLoader classLoader) throws Exception {
        Class<?> cacheClass = Class.forName(
                "com.android.launcher3.icons.IconCache", false, classLoader);
        Class<?> itemClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfoWithIcon", false, classLoader);

        Method target = null;
        for (Method candidate : cacheClass.getDeclaredMethods()) {
            Class<?>[] types = candidate.getParameterTypes();
            if ("applyCacheEntry".equals(candidate.getName())
                    && types.length == 2
                    && types[1].isAssignableFrom(itemClass)) {
                if (target != null) {
                    throw new NoSuchMethodException("Ambiguous IconCache.applyCacheEntry overload");
                }
                target = candidate;
            }
        }
        if (target == null) {
            throw new NoSuchMethodException(
                    "IconCache.applyCacheEntry(CacheEntry, ItemInfoWithIcon)");
        }

        hook(target)
                .setId(CACHE_HOOK_ID)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    mIconCacheInstance = chain.getThisObject();
                    try {
                        applyItemOverrides(chain.getArg(1), chain.getThisObject());
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Ignoring a label override error", error);
                    }
                    return result;
                });
    }

    /**
     * Hooks the exact method used by LauncherActivityCachingLogic to obtain the APK icon.
     * The returned Drawable is then passed unchanged to BaseIconFactory, which creates and
     * stores both the normal bitmap and the system-themed bitmap.
     */
    private void installIconSourceHook(ClassLoader classLoader) throws Exception {
        Class<?> requestClass = Class.forName(
                "com.android.launcher3.icons.cache.IconLoadRequest", false, classLoader);
        Method target = requestClass.getDeclaredMethod("getIcon", ComponentInfo.class);

        hook(target)
                .setId(SOURCE_HOOK_ID)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        Drawable replacement = getCustomIconDrawable(
                                chain.getThisObject(), (ComponentInfo) chain.getArg(0));
                        if (replacement != null) {
                            return replacement;
                        }
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to supply a custom icon Drawable", error);
                    }
                    return chain.proceed();
                });
    }

    private final Map<Object, LegacyEditShortcutMarker> mLegacyEditMarkers =
            Collections.synchronizedMap(new WeakHashMap<>());

    private void installLongPressEditMenuHooks(ClassLoader classLoader) throws Exception {
        Class<?> popupContainerClass = Class.forName(
                "com.android.launcher3.popup.PopupContainer", false, classLoader);
        Class<?> popupContainerWithArrowClass = Class.forName(
                "com.android.launcher3.popup.PopupContainerWithArrow", false, classLoader);

        boolean rendererInstalled = false;
        try {
            installComposeEditMenuHook(classLoader, popupContainerClass,
                    popupContainerWithArrowClass);
            rendererInstalled = true;
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Compose popup hook is unavailable", error);
        }

        try {
            installLegacyEditMenuHooks(classLoader, popupContainerClass,
                    popupContainerWithArrowClass);
            rendererInstalled = true;
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Legacy popup hook is unavailable", error);
        }

        if (!rendererInstalled) {
            throw new IllegalStateException("No supported app-icon popup renderer could be hooked");
        }
    }

    private int resolveEditIconResId(Context context) {
        Resources resources = context.getResources();
        int resourceId = resources.getIdentifier(
                "gm_edit_24", "drawable", context.getPackageName());
        return resourceId != 0 ? resourceId : android.R.drawable.ic_menu_edit;
    }

    private int resolveEditLabelResId(Context context) {
        Resources resources = context.getResources();
        int systemEditLabel = resources.getIdentifier(
                "whichEditApplicationLabel", "string", "android");
        if (systemEditLabel != 0) {
            return systemEditLabel;
        }

        int launcherFallback = resources.getIdentifier(
                "folder_hint_text", "string", context.getPackageName());
        if (launcherFallback == 0) {
            throw new Resources.NotFoundException("Edit menu label is unavailable");
        }
        return launcherFallback;
    }

    private void installComposeEditMenuHook(
            ClassLoader classLoader,
            Class<?> popupContainerClass,
            Class<?> popupContainerWithArrowClass) throws Exception {
        Class<?> popupItemClass = Class.forName(
                "com.android.launcher3.popup.ui.PopupItem", false, classLoader);
        Class<?> popupCategoryClass = Class.forName(
                "com.android.launcher3.popup.PopupCategory", false, classLoader);
        Class<?> function0Class = Class.forName(
                "kotlin.jvm.functions.Function0", false, classLoader);

        Constructor<?> popupItemConstructor = popupItemClass.getDeclaredConstructor(
                int.class, int.class, function0Class, popupCategoryClass);
        popupItemConstructor.setAccessible(true);
        Object fixedCategory = popupCategoryClass.getField("SYSTEM_SHORTCUT_FIXED").get(null);

        Method composeMethod = popupContainerWithArrowClass.getDeclaredMethod(
                "showComposePopup", List.class, int.class);
        hook(composeMethod)
                .setId("trebuchet-edit-shortcut-compose-input")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object[] patchedArgs = null;
                    try {
                        Object popup = chain.getThisObject();
                        Context popupContext = ((View) popup).getContext();
                        int iconResId = resolveEditIconResId(popupContext);
                        int labelResId = resolveEditLabelResId(popupContext);
                        List<?> current = (List<?>) chain.getArg(0);
                        ArrayList<Object> updated = new ArrayList<>(
                                current == null ? Collections.emptyList() : current);
                        updated.add(Math.min(1, updated.size()), createComposeEditItem(
                                popup, popupContainerClass, popupItemConstructor,
                                function0Class, fixedCategory, classLoader,
                                iconResId, labelResId));
                        patchedArgs = new Object[] {updated, chain.getArg(1)};
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to add Edit Name to Compose popup", error);
                    }
                    return patchedArgs == null ? chain.proceed() : chain.proceed(patchedArgs);
                });
    }

    private void installLegacyEditMenuHooks(
            ClassLoader classLoader,
            Class<?> popupContainerClass,
            Class<?> popupContainerWithArrowClass) throws Exception {
        Class<?> shortcutClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut", false, classLoader);
        Class<?> addToHomeClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut$AddToHomeScreen",
                false, classLoader);
        Class<?> activityContextClass = Class.forName(
                "com.android.launcher3.views.ActivityContext", false, classLoader);
        Class<?> itemInfoClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfo", false, classLoader);

        Constructor<?> addToHomeConstructor = addToHomeClass.getConstructor(
                activityContextClass, itemInfoClass, View.class);
        Method dismissMethod = shortcutClass.getDeclaredMethod("dismissTaskMenuView");
        dismissMethod.setAccessible(true);

        Method setIconAndLabelMethod = shortcutClass.getDeclaredMethod(
                "setIconAndLabelFor", View.class, TextView.class);
        hook(setIconAndLabelMethod)
                .setId("trebuchet-edit-shortcut-legacy-label")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();
                    ((View) chain.getArg(0)).setBackgroundResource(marker.iconResId);
                    ((TextView) chain.getArg(1)).setText(marker.labelResId);
                    return null;
                });

        Method setIconOnlyMethod = shortcutClass.getDeclaredMethod(
                "setIconAndContentDescriptionFor", ImageView.class);
        hook(setIconOnlyMethod)
                .setId("trebuchet-edit-shortcut-legacy-icon")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();
                    ImageView icon = (ImageView) chain.getArg(0);
                    icon.setImageResource(marker.iconResId);
                    icon.setContentDescription(marker.context.getText(marker.labelResId));
                    return null;
                });

        Method legacyClickMethod = addToHomeClass.getDeclaredMethod("onClick", View.class);
        hook(legacyClickMethod)
                .setId("trebuchet-edit-shortcut-legacy-click")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();

                    try {
                        dismissMethod.invoke(chain.getThisObject());
                    } catch (Throwable ignored) {
                        closePopupFromRow((View) chain.getArg(0));
                    }

                    try {
                        PopupIdentity identity = getPopupIdentity(
                                marker.popup, popupContainerClass);
                        if (identity != null) launchModuleEditor(identity);
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to resolve app for legacy Edit Name action", error);
                    }
                    return null;
                });

        Method legacyMethod = popupContainerWithArrowClass.getDeclaredMethod(
                "populateAndShowRows", int.class, List.class);
        hook(legacyMethod)
                .setId("trebuchet-edit-shortcut-view-input")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object[] patchedArgs = null;
                    try {
                        Object popup = chain.getThisObject();
                        Object itemInfo = popupContainerClass.getMethod("getItemInfo").invoke(popup);
                        View originalView = (View) popupContainerClass.getMethod(
                                "getOriginalView").invoke(popup);
                        if (itemInfo != null && originalView != null) {
                            Object activityContext = activityContextClass.getMethod(
                                    "lookupContext", Context.class)
                                    .invoke(null, originalView.getContext());
                            Object editShortcut = addToHomeConstructor.newInstance(
                                    activityContext, itemInfo, originalView);
                            Context popupContext = originalView.getContext();
                            int iconResId = resolveEditIconResId(popupContext);
                            int labelResId = resolveEditLabelResId(popupContext);
                            LegacyEditShortcutMarker marker = new LegacyEditShortcutMarker(
                                    popup, popupContext, iconResId, labelResId);
                            synchronized (mLegacyEditMarkers) {
                                mLegacyEditMarkers.put(editShortcut, marker);
                            }

                            List<?> current = (List<?>) chain.getArg(1);
                            ArrayList<Object> updated = new ArrayList<>(
                                    current == null ? Collections.emptyList() : current);
                            updated.add(Math.min(1, updated.size()), editShortcut);
                            patchedArgs = new Object[] {chain.getArg(0), updated};
                        }
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to add Edit Name to legacy popup", error);
                    }
                    return patchedArgs == null ? chain.proceed() : chain.proceed(patchedArgs);
                });
    }

    private LegacyEditShortcutMarker getMarkedEditShortcut(Object shortcut) {
        synchronized (mLegacyEditMarkers) {
            return mLegacyEditMarkers.get(shortcut);
        }
    }

    private Object createComposeEditItem(
            Object popup,
            Class<?> popupContainerClass,
            Constructor<?> popupItemConstructor,
            Class<?> function0Class,
            Object fixedCategory,
            ClassLoader classLoader,
            int iconResId,
            int labelResId) throws Exception {
        Object action = Proxy.newProxyInstance(
                classLoader,
                new Class<?>[] {function0Class},
                (proxy, method, args) -> {
                    if ("invoke".equals(method.getName())) {
                        try {
                            PopupIdentity identity = getPopupIdentity(popup, popupContainerClass);
                            if (identity != null) launchModuleEditor(identity);
                        } catch (Throwable error) {
                            log(Log.WARN, TAG, "Unable to resolve app for Edit Name action", error);
                        }
                        return Class.forName("kotlin.Unit", false, classLoader)
                                .getField("INSTANCE").get(null);
                    }
                    if ("toString".equals(method.getName())) return "TrebuchetEditAction";
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    return null;
                });
        return popupItemConstructor.newInstance(
                iconResId, labelResId, action, fixedCategory);
    }

    private static final class LegacyEditShortcutMarker {
        final Object popup;
        final Context context;
        final int iconResId;
        final int labelResId;

        LegacyEditShortcutMarker(
                Object popup, Context context, int iconResId, int labelResId) {
            this.popup = popup;
            this.context = context;
            this.iconResId = iconResId;
            this.labelResId = labelResId;
        }
    }

    private PopupIdentity getPopupIdentity(
            Object popup, Class<?> popupContainerClass) throws Exception {
        Object itemInfo = popupContainerClass.getMethod("getItemInfo").invoke(popup);
        View originalView = (View) popupContainerClass.getMethod(
                "getOriginalView").invoke(popup);
        return getIconIdentity(itemInfo, originalView);
    }

    private PopupIdentity getIconIdentity(Object itemInfo, View originalView) throws Exception {
        if (itemInfo == null || originalView == null) return null;

        Object componentObject = itemInfo.getClass()
                .getMethod("getTargetComponent").invoke(itemInfo);
        if (!(componentObject instanceof ComponentName)) return null;

        Object userObject = itemInfo.getClass().getField("user").get(itemInfo);
        if (!(userObject instanceof UserHandle)) return null;

        Context context = originalView.getContext();
        if (context == null) return null;

        String label = "";
        try {
            Object title = itemInfo.getClass().getField("title").get(itemInfo);
            if (title != null) label = title.toString();
        } catch (NoSuchFieldException ignored) {
            // The editor resolves the authoritative label asynchronously if unavailable here.
        }

        return new PopupIdentity(
                (ComponentName) componentObject,
                (UserHandle) userObject,
                context,
                label,
                getPopupIconBitmap(itemInfo));
    }

    private Bitmap getPopupIconBitmap(Object itemInfo) {
        try {
            Object bitmapInfo = itemInfo.getClass().getField("bitmap").get(itemInfo);
            Object icon = bitmapInfo.getClass().getField("icon").get(bitmapInfo);
            if (!(icon instanceof Bitmap)) return null;

            Bitmap source = (Bitmap) icon;
            int width = source.getWidth();
            int height = source.getHeight();
            int largest = Math.max(width, height);
            if (largest <= 96) return source;

            float scale = 96f / largest;
            return Bitmap.createScaledBitmap(
                    source,
                    Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)),
                    true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void closePopupFromRow(View clickedView) {
        Object parent = clickedView.getParent();
        while (parent instanceof View) {
            if ("com.android.launcher3.popup.PopupContainerWithArrow"
                    .equals(parent.getClass().getName())) {
                try {
                    parent.getClass().getMethod("close", boolean.class).invoke(parent, true);
                } catch (Throwable ignored) {
                    // The editor launch must not depend on popup dismissal succeeding.
                }
                return;
            }
            parent = ((View) parent).getParent();
        }
    }

    private void launchModuleEditor(PopupIdentity identity) {
        Intent intent = new Intent();
        intent.setClassName(MODULE_PACKAGE, MODULE_ACTIVITY);
        intent.putExtra(EXTRA_EDIT_COMPONENT, identity.component.flattenToString());
        intent.putExtra(EXTRA_EDIT_USER, identity.user);
        intent.putExtra(EXTRA_EDIT_LABEL, identity.label);
        if (identity.iconBitmap != null) {
            intent.putExtra(EXTRA_EDIT_ICON, identity.iconBitmap);
        }

        // The Binder callback exists only for this editor session.
        ResultReceiver resultReceiver = new ResultReceiver(
                new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                if (resultCode == RESULT_EDITOR_URI_GRANTS) {
                    persistEditorUriGrants(identity.context, resultData);
                } else if (resultCode == RESULT_EDITOR_CHANGED) {
                    applyEditorOverrideChanges(resultData);
                }
            }
        };
        intent.putExtra(EXTRA_EDITOR_RESULT_RECEIVER, resultReceiver);
        ActivityOptions options = ActivityOptions.makeBasic()
                .setShareIdentityEnabled(true);
        identity.context.startActivity(intent, options.toBundle());
    }

    private static final class PopupIdentity {
        final ComponentName component;
        final UserHandle user;
        final Context context;
        final String label;
        final Bitmap iconBitmap;

        PopupIdentity(
                ComponentName component, UserHandle user, Context context,
                String label, Bitmap iconBitmap) {
            this.component = component;
            this.user = user;
            this.context = context;
            this.label = label;
            this.iconBitmap = iconBitmap;
        }
    }

    private void applyItemOverrides(Object item, Object iconCache) throws Exception {
        if (item == null || iconCache == null) return;
        ensureLocalOverridesLoaded(getLauncherContext(iconCache));
        if (mOverrideValues.isEmpty()) return;

        Object component = item.getClass().getMethod("getTargetComponent").invoke(item);
        if (component == null) {
            return;
        }
        UserHandle user = (UserHandle) item.getClass().getField("user").get(item);
        if (user == null) {
            return;
        }

        String flattened = (String) component.getClass()
                .getMethod("flattenToString").invoke(component);
        String key = user.hashCode() + ":" + flattened;

        String label = mOverrideValues.get("label:" + key);
        if (label != null && !label.trim().isEmpty()) {
            Field title = item.getClass().getField("title");
            title.set(item, label);
        }

        // Normally the source hook has already supplied the custom Drawable, and the official
        // cache entry contains Trebuchet-generated themed data. If this ROM bypasses that method
        // or the source hook cannot resolve its profile key, retain the previously working icon
        // replacement as a colour-only fallback rather than losing the custom icon altogether.
        String iconFile = mOverrideValues.get("icon:" + key);
        if (iconFile != null && !iconFile.isEmpty() && !mNativeIconOverrides.contains(key)) {
            Object bitmapInfo = getFallbackBitmapInfo(iconFile, iconCache, user);
            if (bitmapInfo != null) {
                item.getClass().getField("bitmap").set(item, bitmapInfo);
            }
        }
    }

    private Object getFallbackBitmapInfo(String fileName, Object iconCache, UserHandle user)
            throws Exception {
        String cacheKey = user.hashCode() + ":" + fileName;
        Object cached = mFallbackBitmapInfoCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        Context context = getLauncherContext(iconCache);
        Bitmap bitmap = loadLocalIconBitmap(context, fileName, user);
        if (bitmap == null) {
            log(Log.WARN, TAG, "Unable to load local fallback custom icon file " + fileName);
            return null;
        }

        Class<?> launcherIconsClass = Class.forName(
                "com.android.launcher3.icons.LauncherIcons", true, mTargetClassLoader);
        Class<?> iconOptionsClass = Class.forName(
                "com.android.launcher3.icons.BaseIconFactory$IconOptions",
                false, mTargetClassLoader);
        Object factory = launcherIconsClass.getMethod("obtain", Context.class)
                .invoke(null, context);

        Object bitmapInfo;
        try {
            Object options = iconOptionsClass.getConstructor().newInstance();
            iconOptionsClass.getMethod("setUser", UserHandle.class).invoke(options, user);
            iconOptionsClass.getMethod("setWrapNonAdaptiveIcon", boolean.class)
                    .invoke(options, false);
            Drawable source = buildCustomAdaptiveIconDrawable(context, bitmap, cacheKey);
            bitmapInfo = launcherIconsClass.getMethod(
                    "createBadgedIconBitmap", Drawable.class, iconOptionsClass)
                    .invoke(factory, source, options);
            // Cached launcher entries can bypass IconLoadRequest entirely. Mirror the
            // platform's AppIconOverrides path so these fallback BitmapInfo objects also
            // contain the active wallpaper-themed bitmap instead of colour-only data.
            bitmapInfo = attachThemedBitmap(bitmapInfo, factory, bitmap, context, cacheKey);
        } finally {
            launcherIconsClass.getMethod("close").invoke(factory);
        }

        Object previous = mFallbackBitmapInfoCache.putIfAbsent(cacheKey, bitmapInfo);
        return previous != null ? previous : bitmapInfo;
    }

    /**
     * Matches Launcher3's own AppIconOverrides implementation. This is deliberately
     * applied to the fallback cache path only; normal IconLoadRequest replacement remains
     * untouched. If theme generation is unavailable, preserve the already-built colour icon.
     */
    private Object attachThemedBitmap(
            Object bitmapInfo, Object factory, Bitmap bitmap, Context context, String cacheKey) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return bitmapInfo;
        }

        try {
            Object themeController = factory.getClass()
                    .getMethod("getThemeController").invoke(factory);
            if (themeController == null) {
                return bitmapInfo;
            }

            // Use the same adaptive icon as the normal source hook, including the
            // extracted monochrome foreground mask. Otherwise cached icons would keep
            // the original solid image background in themed mode.
            Drawable themeDrawable = buildCustomAdaptiveIconDrawable(context, bitmap, cacheKey);
            if (!(themeDrawable instanceof AdaptiveIconDrawable)) {
                return bitmapInfo;
            }
            AdaptiveIconDrawable themeSource = (AdaptiveIconDrawable) themeDrawable;

            Method createThemedBitmap = null;
            for (Method method : themeController.getClass().getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if ("createThemedBitmap".equals(method.getName())
                        && types.length == 4
                        && types[0].isAssignableFrom(themeSource.getClass())
                        && types[1].isInstance(bitmapInfo)
                        && types[2].isInstance(factory)
                        && !types[3].isPrimitive()) {
                    createThemedBitmap = method;
                    break;
                }
            }
            if (createThemedBitmap == null) {
                throw new NoSuchMethodException("ThemeController.createThemedBitmap");
            }

            Object themedBitmap = createThemedBitmap.invoke(
                    themeController, themeSource, bitmapInfo, factory, null);

            if (themedBitmap == null) {
                return bitmapInfo;
            }

            // BitmapInfo is a Kotlin data class in LineageOS 24.0. Use its generated
            // copy$default method to replace only themedBitmap while preserving badge state.
            Class<?> infoClass = bitmapInfo.getClass();
            Method copyDefault = null;
            for (Method method : infoClass.getDeclaredMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if ("copy$default".equals(method.getName())
                        && java.lang.reflect.Modifier.isStatic(method.getModifiers())
                        && types.length == 11 && types[0] == infoClass
                        && types[5].isInstance(themedBitmap) && types[9] == int.class) {
                    copyDefault = method;
                    break;
                }
            }
            if (copyDefault == null) {
                throw new NoSuchMethodException("BitmapInfo.copy$default");
            }
            copyDefault.setAccessible(true);
            return copyDefault.invoke(null, bitmapInfo, null, 0, 0, null, themedBitmap,
                    null, null, null, 0xEF, null);
        } catch (Throwable error) {
            log(Log.WARN, TAG,
                    "Unable to create fallback themed bitmap; keeping custom colour icon", error);
            return bitmapInfo;
        }
    }

    /**
     * Returns the selected custom image as an APK-style adaptive icon. This Drawable is
     * passed into LauncherActivityCachingLogic's normal BaseIconFactory conversion.
     */
    private Drawable getCustomIconDrawable(Object iconLoadRequest, ComponentInfo componentInfo)
            throws Exception {
        if (componentInfo == null || componentInfo.applicationInfo == null
                || componentInfo.packageName == null || componentInfo.name == null) {
            return null;
        }

        Context context = getIconLoadRequestContext(iconLoadRequest);
        ensureLocalOverridesLoaded(context);
        if (mOverrideValues.isEmpty()) return null;

        UserHandle user = UserHandle.getUserHandleForUid(componentInfo.applicationInfo.uid);
        ComponentName component = new ComponentName(componentInfo.packageName, componentInfo.name);
        String key = user.hashCode() + ":" + component.flattenToString();
        String iconFile = mOverrideValues.get("icon:" + key);
        if (iconFile == null || iconFile.isEmpty()) return null;
        Bitmap bitmap = loadLocalIconBitmap(context, iconFile, user);
        if (bitmap == null) {
            log(Log.WARN, TAG, "Unable to load local icon file " + iconFile);
            return null;
        }

        Drawable replacement = buildCustomAdaptiveIconDrawable(
                context, bitmap, user.hashCode() + ":" + iconFile);
        if (mNativeIconOverrides.add(key)) {
            log(Log.INFO, TAG, "Custom APK icon supplied to IconLoadRequest for " + key);
        }
        return replacement;
    }

    /**
     * Builds a real AdaptiveIconDrawable with both colour and monochrome layers. The launcher
     * factory sees the same drawable shape it would receive from an APK's adaptive icon resource.
     */
    private Drawable buildCustomAdaptiveIconDrawable(
            Context context, Bitmap bitmap, String cacheKey) throws Exception {
        Resources resources = context.getResources();
        Drawable colorLayer = new BitmapDrawable(resources, bitmap);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return colorLayer;
        }

        Drawable.ConstantState cachedState = mMonochromeLayerCache.get(cacheKey);
        Drawable monochromeLayer = cachedState == null
                ? null : cachedState.newDrawable(resources).mutate();
        if (monochromeLayer == null) {
            monochromeLayer = buildMonochromeLayer(resources, bitmap);
            Drawable.ConstantState state = monochromeLayer.getConstantState();
            if (state != null) {
                mMonochromeLayerCache.put(cacheKey, state);
            }
        }

        Drawable background = new ColorDrawable(Color.TRANSPARENT);
        return new AdaptiveIconDrawable(background, colorLayer, monochromeLayer);
    }

    /**
     * Builds the themed foreground from the artwork only. For transparent PNGs, the supplied
     * alpha channel is authoritative. For opaque images, estimate the background from the outer
     * border and remove pixels matching that colour, retaining a soft alpha transition at edges.
     *
     * The original bitmap remains the normal colour layer; this mask is used only by Android's
     * themed-icon pipeline, so the wallpaper-derived system background replaces the source
     * image's black/yellow/white/etc. background.
     */
    private Drawable buildMonochromeLayer(Resources resources, Bitmap bitmap) throws Exception {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);

        // A real transparent canvas already describes the foreground exactly. Keep that alpha
        // mask rather than running luminance conversion, which could erase dark artwork.
        int edgeBand = Math.max(1, Math.min(6, Math.min(width, height) / 24));
        int edgePixels = 0;
        int transparentEdgePixels = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x < edgeBand || x >= width - edgeBand
                        || y < edgeBand || y >= height - edgeBand) {
                    edgePixels++;
                    if (Color.alpha(pixels[y * width + x]) <= 16) {
                        transparentEdgePixels++;
                    }
                }
            }
        }
        if (edgePixels > 0
                && transparentEdgePixels >= Math.max(1, Math.round(edgePixels * 0.60f))) {
            return createWhiteAlphaMask(resources, pixels, width, height);
        }

        // For opaque images, use Launcher3's own monochrome conversion without any custom
        // colour-keying or flood-fill. Its built-in luminance/edge-polarity logic determines
        // the foreground mask, while ThemeController supplies the wallpaper-derived background.
        Class<?> monoFactoryClass = Class.forName(
                "com.android.launcher3.icons.MonochromeIconFactory",
                true, mTargetClassLoader);
        Constructor<?> monoConstructor = monoFactoryClass.getDeclaredConstructor(int.class);
        monoConstructor.setAccessible(true);
        int monoSize = Math.max(1, Math.min(512, Math.max(width, height)));
        Object monoFactory = monoConstructor.newInstance(monoSize);

        AdaptiveIconDrawable maskSource = new AdaptiveIconDrawable(
                new ColorDrawable(Color.TRANSPARENT),
                new BitmapDrawable(resources, bitmap));
        monoFactoryClass.getMethod("wrap", AdaptiveIconDrawable.class)
                .invoke(monoFactory, maskSource);
        return (Drawable) monoFactory;
    }

    private Drawable createWhiteAlphaMask(
            Resources resources, int[] sourcePixels, int width, int height) {
        int[] maskPixels = new int[sourcePixels.length];
        for (int i = 0; i < sourcePixels.length; i++) {
            maskPixels[i] = Color.argb(Color.alpha(sourcePixels[i]), 255, 255, 255);
        }
        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        mask.setPixels(maskPixels, 0, width, 0, 0, width, height);
        return new BitmapDrawable(resources, mask);
    }

    private Context getIconLoadRequestContext(Object request) throws Exception {
        for (Class<?> type = request.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field contextField = type.getDeclaredField("context");
                contextField.setAccessible(true);
                Context context = (Context) contextField.get(request);
                if (context != null) {
                    Context appContext = context.getApplicationContext();
                    return appContext != null ? appContext : context;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue up the IconLoadRequest class hierarchy.
            }
        }
        throw new NoSuchFieldException("Unable to locate IconLoadRequest context");
    }

    private Context getLauncherContext(Object iconCache) throws Exception {
        for (Class<?> type = iconCache.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field contextField = type.getDeclaredField("context");
                contextField.setAccessible(true);
                Context context = (Context) contextField.get(iconCache);
                if (context != null) {
                    return context.getApplicationContext();
                }
            } catch (NoSuchFieldException ignored) {
                // Continue up the Launcher3 icon-cache superclass chain.
            }
        }
        throw new NoSuchFieldException("Unable to locate Launcher3 IconCache context");
    }

    private Bitmap loadLocalIconBitmap(Context context, String fileName, UserHandle user)
            throws Exception {
        if (context == null || fileName == null
                || !fileName.matches("icon_[0-9a-f]{32}\\.png")) {
            return null;
        }

        String cacheKey = user.hashCode() + ":" + fileName;
        Bitmap cached = mIconBitmapCache.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        if (cached != null) {
            mIconBitmapCache.remove(cacheKey);
        }

        File hostCache = getHostIconCacheFile(context, user.hashCode(), fileName);
        if (hostCache != null && hostCache.isFile()) {
            Bitmap diskBitmap = BitmapFactory.decodeFile(hostCache.getAbsolutePath());
            if (diskBitmap != null) {
                mIconBitmapCache.put(cacheKey, diskBitmap);
                return diskBitmap;
            }
            hostCache.delete();
        }

        Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(LOCAL_ICON_AUTHORITY)
                .appendPath("icons")
                .appendPath(fileName)
                .build();

        Bitmap bitmap = decodeLocalIcon(context, uri);
        if (bitmap == null) {
            bitmap = migrateLegacyRemoteIcon(context, uri, fileName);
        }
        if (bitmap == null) return null;

        persistHostIconCache(hostCache, bitmap);
        Bitmap existing = mIconBitmapCache.put(cacheKey, bitmap);
        if (existing != null && !existing.isRecycled()) {
            return existing;
        }
        return bitmap;
    }

    private File getHostIconCacheFile(Context context, int userHash, String fileName) {
        if (context == null || fileName == null
                || !fileName.matches("icon_[0-9a-f]{32}\\.png")) {
            return null;
        }
        File directory = new File(context.getFilesDir(), "launcher_icon_overrides");
        return new File(directory, "u" + userHash + "_" + fileName);
    }

    private void persistHostIconCache(File cacheFile, Bitmap bitmap) {
        if (cacheFile == null || bitmap == null || bitmap.isRecycled()) return;
        File directory = cacheFile.getParentFile();
        if (directory == null
                || (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())) {
            return;
        }

        File temporary = new File(directory, cacheFile.getName() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                temporary.delete();
                return;
            }
            output.flush();
        } catch (Throwable error) {
            temporary.delete();
            return;
        }

        if (cacheFile.exists() && !cacheFile.delete()) {
            temporary.delete();
            return;
        }
        if (!temporary.renameTo(cacheFile)) temporary.delete();
    }

    private Bitmap decodeLocalIcon(Context context, Uri uri) throws Exception {
        try {
            context.getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (RuntimeException ignored) {
            // The direct URI grant remains usable even if persistence is unsupported.
        }
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            return input == null ? null : BitmapFactory.decodeStream(input);
        } catch (FileNotFoundException | SecurityException ignored) {
            return null;
        }
    }

    /**
     * One-time compatibility path for icons saved by older builds in LSPosed Remote Files.
     * Before the editor grants local URI access, return the old remote bitmap as a temporary
     * fallback; once access is granted, copy it locally and serve subsequent reads from disk.
     */
    private Bitmap migrateLegacyRemoteIcon(Context context, Uri uri, String fileName) {
        try (ParcelFileDescriptor remote = openRemoteFile(fileName)) {
            ParcelFileDescriptor local;
            try {
                local = context.getContentResolver().openFileDescriptor(uri, "w");
            } catch (Throwable noLocalGrant) {
                return BitmapFactory.decodeFileDescriptor(remote.getFileDescriptor());
            }
            if (local == null) {
                return BitmapFactory.decodeFileDescriptor(remote.getFileDescriptor());
            }

            try (local) {
                FileInputStream input = new FileInputStream(remote.getFileDescriptor());
                FileOutputStream output = new FileOutputStream(local.getFileDescriptor());
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                output.flush();
            }
            return decodeLocalIcon(context, uri);
        } catch (Throwable error) {
            return null;
        }
    }

    private void refreshComponent(ComponentName component, UserHandle user) {
        ClassLoader classLoader = mTargetClassLoader;
        if (classLoader == null || component == null || user == null) return;

        try {
            Context context = mLauncherApplicationContext;
            if (context == null && mIconCacheInstance != null) {
                context = getLauncherContext(mIconCacheInstance);
            }
            if (context == null) throw new IllegalStateException("Launcher context is unavailable");

            Class<?> appStateClass = Class.forName(
                    "com.android.launcher3.LauncherAppState", true, classLoader);
            Object appState = appStateClass.getMethod(
                    "getInstance", Context.class).invoke(null, context);
            Object model = appStateClass.getMethod("getModel").invoke(appState);

            Class<?> modelClass = Class.forName(
                    "com.android.launcher3.LauncherModel", true, classLoader);
            Class<?> taskClass = Class.forName(
                    "com.android.launcher3.LauncherModel$ModelUpdateTask", false, classLoader);
            if (!taskClass.isInterface()) {
                throw new IllegalStateException("Launcher ModelUpdateTask is not an interface");
            }
            Method enqueue = modelClass.getMethod("enqueueModelUpdateTask", taskClass);

            Object task = Proxy.newProxyInstance(
                    classLoader,
                    new Class<?>[] {taskClass},
                    (proxy, method, args) -> {
                        if ("execute".equals(method.getName())
                                && args != null && args.length == 3) {
                            try {
                                refreshSingleComponent(
                                        appState, args[0], args[1], args[2],
                                        component, user, classLoader);
                            } catch (Throwable error) {
                                log(Log.ERROR, TAG, "Unable to refresh the edited launcher item", error);
                            }
                            return null;
                        }
                        if ("toString".equals(method.getName())) return "LauncherIconRefreshTask";
                        if ("hashCode".equals(method.getName())) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(method.getName())) {
                            return proxy == (args == null ? null : args[0]);
                        }
                        return null;
                    });
            enqueue.invoke(model, task);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to enqueue the single-component launcher refresh", error);
        }
    }

    private void refreshSingleComponent(
            Object appState,
            Object taskController,
            Object dataModel,
            Object allApps,
            ComponentName component,
            UserHandle user,
            ClassLoader classLoader) throws Exception {
        Object iconCache = appState.getClass().getMethod("getIconCache").invoke(appState);
        Class<?> itemInfoWithIconClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfoWithIcon", false, classLoader);

        // Current Launcher3 resolves an activity explicitly when refreshing an item.
        // The older two-argument getTitleAndIcon(ItemInfoWithIcon, boolean) overload is
        // not present in this build; the supported overload takes LauncherActivityInfo.
        Context launcherContext = mLauncherApplicationContext;
        if (launcherContext == null) {
            launcherContext = getLauncherContext(iconCache);
        }
        LauncherApps launcherApps = launcherContext.getSystemService(LauncherApps.class);
        if (launcherApps == null) {
            throw new IllegalStateException("LauncherApps service is unavailable");
        }
        LauncherActivityInfo targetActivity = null;
        for (LauncherActivityInfo activity :
                launcherApps.getActivityList(component.getPackageName(), user)) {
            if (component.equals(activity.getComponentName())) {
                targetActivity = activity;
                break;
            }
        }
        if (targetActivity == null) {
            throw new IllegalStateException(
                    "Launcher activity is unavailable for " + component.flattenToString());
        }
        final LauncherActivityInfo resolvedActivity = targetActivity;

        Class<?> lookupFlagClass = Class.forName(
                "com.android.launcher3.icons.cache.CacheLookupFlag", false, classLoader);
        Method getMatchingLookupFlag =
                itemInfoWithIconClass.getMethod("getMatchingLookupFlag");
        Method updateItemIcon = iconCache.getClass().getMethod(
                "getTitleAndIcon", itemInfoWithIconClass,
                LauncherActivityInfo.class, lookupFlagClass);

        int applicationItemType = 0;
        try {
            Class<?> favoritesClass = Class.forName(
                    "com.android.launcher3.LauncherSettings$Favorites", false, classLoader);
            applicationItemType = favoritesClass.getField("ITEM_TYPE_APPLICATION").getInt(null);
        } catch (Throwable ignored) {
            // ITEM_TYPE_APPLICATION is zero in Launcher3's model.
        }

        // Invalidate only this component for this user in both the memory cache and IconDB.
        // Clearing memory alone is insufficient: the next lookup can reload the old bitmap from
        // IconDB and never invoke the custom-icon loading hook.
        invalidateSingleIconCacheEntry(iconCache, component, user);

        Class<?> function1Class = Class.forName(
                "kotlin.jvm.functions.Function1", false, classLoader);
        final int applicationType = applicationItemType;
        Object workspaceItemUpdater = Proxy.newProxyInstance(
                classLoader,
                new Class<?>[] {function1Class},
                (proxy, method, args) -> {
                    if ("invoke".equals(method.getName())
                            && args != null && args.length == 1) {
                        Object item = args[0];
                        try {
                            if (!component.equals(item.getClass()
                                    .getMethod("getTargetComponent").invoke(item))) {
                                return Boolean.FALSE;
                            }
                            if (item.getClass().getField("itemType").getInt(item)
                                    != applicationType) {
                                return Boolean.FALSE;
                            }
                            Object lookupFlag = getMatchingLookupFlag.invoke(item);
                            updateItemIcon.invoke(
                                    iconCache, item, resolvedActivity, lookupFlag);
                            return Boolean.TRUE;
                        } catch (Throwable error) {
                            log(Log.WARN, TAG,
                                    "Unable to update the matching workspace item", error);
                            return Boolean.FALSE;
                        }
                    }
                    if ("toString".equals(method.getName())) {
                        return "LauncherSingleWorkspaceItemUpdater";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    return null;
                });

        // LineageOS 24.0 exposes updateAndCollectWorkspaceItemInfos(UserHandle, Function1).
        // It updates the model and returns the changed workspace entries, including Hotseat items.
        Method updateWorkspaceItems = dataModel.getClass().getMethod(
                "updateAndCollectWorkspaceItemInfos", UserHandle.class, function1Class);
        Object updatedWorkspaceItems =
                updateWorkspaceItems.invoke(dataModel, user, workspaceItemUpdater);

        // BgDataModel dispatches directly only when the full repository-binding path is enabled.
        // In the legacy callback path, explicitly bind the changed items so workspace and Hotseat
        // views receive the updated BitmapInfo instead of continuing to display their old Drawable.
        Class<?> launcherModelClass = Class.forName(
                "com.android.launcher3.LauncherModel", false, classLoader);
        Method useRepositoryBinding =
                launcherModelClass.getMethod("useModelRepositoryBinding");
        boolean repositoryBinding = (Boolean) useRepositoryBinding.invoke(null);
        if (!repositoryBinding && updatedWorkspaceItems instanceof Collection<?>
                && !((Collection<?>) updatedWorkspaceItems).isEmpty()) {
            Method bindUpdatedWorkspaceItems = taskController.getClass().getMethod(
                    "bindUpdatedWorkspaceItems", Collection.class);
            bindUpdatedWorkspaceItems.invoke(taskController, updatedWorkspaceItems);
        }

        // Update the matching AppInfo, then notify Launcher with a one-item update.
        // Do not set AllAppsList.mDataChanged: bindApplicationsIfNeeded() rebinds every app.
        Object changedAppInfo = null;
        try {
            Field dataField = allApps.getClass().getField("data");
            Object data = dataField.get(allApps);
            Class<?> appInfoClass = Class.forName(
                    "com.android.launcher3.model.data.AppInfo", false, classLoader);
            Method updateSection = allApps.getClass().getMethod(
                    "updateSectionName", appInfoClass);

            if (data instanceof Iterable<?>) {
                for (Object appInfo : (Iterable<?>) data) {
                    if (!component.equals(appInfo.getClass()
                            .getMethod("getTargetComponent").invoke(appInfo))) {
                        continue;
                    }
                    UserHandle itemUser = (UserHandle) appInfo.getClass()
                            .getField("user").get(appInfo);
                    if (!user.equals(itemUser)) continue;

                    Object lookupFlag = getMatchingLookupFlag.invoke(appInfo);
                    updateItemIcon.invoke(iconCache, appInfo, resolvedActivity, lookupFlag);
                    updateSection.invoke(allApps, appInfo);
                    changedAppInfo = appInfo;
                    break;
                }
            }
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to update the matching app-drawer entry", error);
        }

        if (changedAppInfo != null) {
            bindSingleUpdatedApp(taskController, changedAppInfo, classLoader);
        }
    }

    private void invalidateSingleIconCacheEntry(
            Object iconCache, ComponentName component, UserHandle user) {
        try {
            Class<?> baseCacheClass = iconCache.getClass().getSuperclass();
            if (baseCacheClass == null) {
                throw new NoSuchFieldException("IconCache has no BaseIconCache superclass");
            }

            // LineageOS 24.0 BaseIconCache declares @JvmField protected var iconDb.
            Field dbField = baseCacheClass.getDeclaredField("iconDb");
            dbField.setAccessible(true);
            Object iconDb = dbField.get(iconCache);
            if (iconDb == null) throw new IllegalStateException("IconDB is null");

            long userSerial = ((Number) iconCache.getClass()
                    .getMethod("getSerialNumberForUser", UserHandle.class)
                    .invoke(iconCache, user)).longValue();
            String componentColumn = (String) baseCacheClass
                    .getField("COLUMN_COMPONENT").get(null);
            String userColumn = (String) baseCacheClass
                    .getField("COLUMN_USER").get(null);
            iconDb.getClass().getMethod("delete", String.class, String[].class)
                    .invoke(iconDb,
                            componentColumn + " = ? AND " + userColumn + " = ?",
                            new String[] {
                                    component.flattenToString(), Long.toString(userSerial)
                            });

            iconCache.getClass().getMethod("remove", ComponentName.class, UserHandle.class)
                    .invoke(iconCache, component, user);
        } catch (Throwable error) {
            log(Log.WARN, TAG,
                    "Unable to invalidate the single-component persistent icon cache", error);
        }
    }

    private void bindSingleUpdatedApp(
            Object taskController, Object appInfo, ClassLoader classLoader) throws Exception {
        Class<?> callbackTaskClass = Class.forName(
                "com.android.launcher3.LauncherModel$CallbackTask", false, classLoader);
        Method scheduleCallback = taskController.getClass().getMethod(
                "scheduleCallbackTask", callbackTaskClass);
        Object callbackTask = Proxy.newProxyInstance(
                classLoader,
                new Class<?>[] {callbackTaskClass},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName()) && args != null && args.length == 1) {
                        try {
                            Object launcher = getCurrentLauncherFromActivityTracker(classLoader);
                            Object appsView = launcher.getClass().getMethod("getAppsView")
                                    .invoke(launcher);
                            Object appsStore = appsView.getClass().getMethod("getAppsStore")
                                    .invoke(appsView);

                            Class<?> appsStoreClass = Class.forName(
                                    "com.android.launcher3.allapps.AllAppsStore",
                                    false, classLoader);
                            Method notifyUpdate = appsStoreClass.getDeclaredMethod("notifyUpdate");
                            notifyUpdate.setAccessible(true);
                            notifyUpdate.invoke(appsStore);

                            Class<?> appInfoClass = Class.forName(
                                    "com.android.launcher3.model.data.AppInfo",
                                    false, classLoader);
                            appsStoreClass.getMethod("updateProgressBar", appInfoClass)
                                    .invoke(appsStore, appInfo);
                        } catch (Throwable error) {
                            // A reflective callback must never terminate the Launcher main thread.
                            log(Log.WARN, TAG,
                                    "Unable to apply the single-app drawer update", error);
                        }
                        return null;
                    }
                    if ("toString".equals(method.getName())) return "LauncherSingleAppUpdate";
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    return null;
                });
        scheduleCallback.invoke(taskController, callbackTask);
    }

    private Object getCurrentLauncherFromActivityTracker(ClassLoader classLoader)
            throws Exception {
        Class<?> launcherClass = Class.forName(
                "com.android.launcher3.Launcher", false, classLoader);
        Object tracker = launcherClass.getField("ACTIVITY_TRACKER").get(null);
        Class<?> contextTrackerClass = Class.forName(
                "com.android.launcher3.util.ContextTracker", false, classLoader);
        Object launcher = contextTrackerClass.getMethod("getCreatedContext").invoke(tracker);
        if (launcher == null || !launcherClass.isInstance(launcher)) {
            throw new IllegalStateException("No active Launcher Activity is registered");
        }
        return launcher;
    }
}
