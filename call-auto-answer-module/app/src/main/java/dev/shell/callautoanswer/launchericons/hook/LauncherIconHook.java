package dev.shell.callautoanswer.launchericons.hook;

import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.ContentValues;
import android.database.Cursor;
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
import android.os.ResultReceiver;
import android.os.Process;
import android.os.UserHandle;
import android.net.Uri;
import android.util.Log;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

import dev.shell.callautoanswer.config.FeatureConfig;

/**
 * Replaces only the icon Drawable supplied to Trebuchet's normal app-icon loading pipeline.
 * Custom labels and processed images are persisted in Launcher3's IconDB when component entries are generated.
 */
public final class LauncherIconHook extends XposedModule {
    public static final String TARGET_PACKAGE = "com.android.launcher3";
    private static final String TAG = "TrebuchetIconHook";
    private static final String SOURCE_HOOK_ID = "trebuchet-icon-source-override";
    private static final String EXTRA_EDIT_COMPONENT = "dev.shell.callautoanswer.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER = "dev.shell.callautoanswer.launchericons.EDIT_USER";
    private static final String EXTRA_EDIT_ICON = "dev.shell.callautoanswer.launchericons.EDIT_ICON";
    private static final String EXTRA_EDIT_LABEL = "dev.shell.callautoanswer.launchericons.EDIT_LABEL";
    private static final String EXTRA_EDITOR_RESULT_RECEIVER =
            "dev.shell.callautoanswer.launchericons.EDITOR_RESULT_RECEIVER";
    private static final String EXTRA_LAUNCHER_USER_ID =
            "dev.shell.callautoanswer.launchericons.LAUNCHER_USER_ID";
    private static final int RESULT_EDITOR_CHANGED = 1;
    private static final int RESULT_EDITOR_FINISHED = 3;
    private static final int RESULT_EDITOR_URI_GRANTS = 2;
    private static final String EXTRA_EDITOR_URI_GRANTS =
            "dev.shell.callautoanswer.launchericons.EDITOR_URI_GRANTS";
    private static final String LOCAL_ICON_AUTHORITY = "dev.shell.callautoanswer.launchericons.icons";
    private static final String HOST_OVERRIDE_PREFS = "callautoanswer_launchericons_override_cache";
    private static final String HOST_OVERRIDE_INITIALIZED = "__initialized";
    private static final Uri LOCAL_OVERRIDES_URI =
            Uri.parse("content://" + LOCAL_ICON_AUTHORITY + "/overrides");
    private static final String MODULE_PACKAGE = "dev.shell.callautoanswer";
    private static final String MODULE_ACTIVITY =
            "dev.shell.callautoanswer.launchericons.MainActivity";

    // Launcher-owned snapshot; loaded once and used only during icon/label cache generation.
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
    private volatile ClassLoader mTargetClassLoader;
    private volatile Context mLauncherApplicationContext;
    private volatile HookHandle mLauncherContextHookHandle;
    private HookHandle mIconLabelHookHandle;
    private HookHandle mIconSourceHookHandle;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()
                || !FeatureConfig.isEnabled(this, FeatureConfig.LAUNCHER_ICON_EDIT)) {
            return;
        }

        mTargetClassLoader = param.getClassLoader();

        // The edit-menu hook does not load icon or label overrides.
        // Install it first so an unrelated icon-hook failure cannot disable the menu.
        try {
            installLongPressEditMenuHooks(mTargetClassLoader);
            log(Log.INFO, TAG, "Long-press Edit Name hook installed");
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to initialize long-press Edit Name hook", error);
        }

        // Keep lightweight cache-generation hooks in Launcher3. They read its saved
        // overrides only when an IconDB entry actually needs to be regenerated.
        try {
            installLauncherContextHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to capture Launcher context", error);
        }
        try {
            installIconLabelHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to install persistent label cache hook", error);
        }
        try {
            installIconSourceHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to install persistent icon cache hook", error);
        }
    }

    /**
     * Load the launcher-owned override table once per Launcher process.
     * Cache hits do not call this; only cache generation/editor updates need the snapshot.
     */
    private void ensureLocalOverridesLoaded(Context context) {
        if (context == null) return;
        Context appContext = context.getApplicationContext();
        mLauncherApplicationContext = appContext != null ? appContext : context;
        if (mLocalOverridesReady.get()) return;

        synchronized (mOverrideLock) {
            if (mLocalOverridesReady.get()) return;
            mOverrideValues.clear();
            loadHostOverrideSnapshot(mLauncherApplicationContext);
            mLocalOverridesReady.set(true);
        }
    }

    /**
     * Import the legacy Provider store only from an explicit editor callback. Normal launcher
     * startup and icon cache generation never start the editor's Provider process.
     */
    private void ensureEditorOverrideStoreLoaded(Context context) throws Exception {
        ensureLocalOverridesLoaded(context);
        if (context == null || context.getSharedPreferences(
                HOST_OVERRIDE_PREFS, Context.MODE_PRIVATE)
                .getBoolean(HOST_OVERRIDE_INITIALIZED, false)) {
            return;
        }

        synchronized (mOverrideLock) {
            if (context.getSharedPreferences(HOST_OVERRIDE_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(HOST_OVERRIDE_INITIALIZED, false)) {
                return;
            }
            Bundle snapshot = readLocalOverrideSnapshot(context);
            if (snapshot == null) {
                throw new IllegalStateException("Legacy icon settings are unavailable");
            }
            if (snapshot.getBoolean(
                    dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_INITIALIZED,
                    false)) {
                cacheLegacyIconFiles(context, snapshot);
                replaceOverrideSnapshot(snapshot);
            } else {
                persistHostOverrideSnapshot(context);
            }
        }
    }

    /**
     * Capture Launcher3's application context before model/icon cache generation begins.
     */
    private void installLauncherContextHook(ClassLoader classLoader) throws Exception {
        Class<?> appStateClass = Class.forName(
                "com.android.launcher3.LauncherAppState", false, classLoader);
        Method target = appStateClass.getDeclaredMethod("getInstance", Context.class);
        mLauncherContextHookHandle = hook(target)
                .setId("trebuchet-launcher-context-capture")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Context context = (Context) chain.getArg(0);
                    if (context != null) {
                        ensureLocalOverridesLoaded(context);
                        HookHandle contextHook = mLauncherContextHookHandle;
                        mLauncherContextHookHandle = null;
                        if (contextHook != null) {
                            contextHook.unhook();
                        }
                    }
                    return chain.proceed();
                });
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

    private Bundle readLocalOverrideSnapshot(Context context) {
        return context.getContentResolver().call(
                LOCAL_OVERRIDES_URI,
                dev.shell.callautoanswer.launchericons.LocalIconProvider.METHOD_GET_OVERRIDES,
                null, null);
    }

    private void replaceOverrideSnapshot(Bundle snapshot) {
        ArrayList<String> keys = snapshot.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_KEYS);
        ArrayList<String> values = snapshot.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_VALUES);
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
        if (result == null) {
            releaseEditorSessionState();
            return;
        }

        String flattened = result.getString(EXTRA_EDIT_COMPONENT);
        UserHandle user = result.getParcelable(EXTRA_EDIT_USER, UserHandle.class);
        if (flattened == null || flattened.isEmpty() || user == null) {
            releaseEditorSessionState();
            return;
        }
        ComponentName component = ComponentName.unflattenFromString(flattened);
        if (component == null) {
            releaseEditorSessionState();
            return;
        }

        Context context = mLauncherApplicationContext;
        if (context == null) {
            log(Log.WARN, TAG, "Cannot apply editor result without launcher context");
            releaseEditorSessionState();
            return;
        }
        try {
            ensureEditorOverrideStoreLoaded(context);
        } catch (Exception error) {
            log(Log.ERROR, TAG, "Unable to load existing launcher icon overrides", error);
            releaseEditorSessionState();
            return;
        }

        String base = user.hashCode() + ":" + component.flattenToString();
        ArrayList<String> keys = result.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_KEYS);
        ArrayList<String> values = result.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_VALUES);
        ArrayList<String> removeKeys = result.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_REMOVE_KEYS);

        ArrayList<String> changedKeys = new ArrayList<>();
        ArrayList<String> changedPutKeys = new ArrayList<>();
        ArrayList<String> changedPutValues = new ArrayList<>();
        ArrayList<String> changedRemovals = new ArrayList<>();
        String previousIcon = null;
        boolean iconChanged = false;
        boolean iconRefreshRequired = false;
        boolean forceRefresh = false;

        synchronized (mOverrideLock) {
            if (removeKeys != null) {
                for (String key : removeKeys) {
                    if (!(("label:" + base).equals(key) || ("icon:" + base).equals(key))) {
                        continue;
                    }
                    forceRefresh = true;
                    if (("icon:" + base).equals(key)) iconRefreshRequired = true;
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
                    forceRefresh = true;
                    if (("icon:" + base).equals(key)) iconRefreshRequired = true;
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

        // An explicit editor save/reset may need to reapply an unchanged stored value
        // after an app update has replaced the native IconDB row.
        if (!forceRefresh) {
            releaseEditorSessionState();
            return;
        }

        if (!changedKeys.isEmpty()) {
            persistHostOverrideDelta(
                    context, changedPutKeys, changedPutValues, changedRemovals);
        }

        if (iconChanged && previousIcon != null
                && !isHostIconStillReferenced(user.hashCode(), previousIcon)) {
            String cacheKey = user.hashCode() + ":" + previousIcon;
            mIconBitmapCache.remove(cacheKey);
            mMonochromeLayerCache.remove(cacheKey);
            File hostCache = getHostIconCacheFile(context, user.hashCode(), previousIcon);
            if (hostCache != null) hostCache.delete();
        }

        // Copy the selected image into Launcher3's private storage before the editor process
        // exits. Later cache rebuilds must not need the editor's ContentProvider.
        if (iconRefreshRequired) {
            String currentIcon = mOverrideValues.get("icon:" + base);
            if (currentIcon != null) {
                try {
                    cacheLocalIconBitmap(context, currentIcon, user);
                } catch (Throwable error) {
                    log(Log.ERROR, TAG, "Unable to copy the edited icon into Launcher storage", error);
                }
            }
        }

        // One component only; do not invalidate every activity in the package.
        refreshComponent(component, user, iconRefreshRequired);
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

    /**
     * Overrides the label only while Launcher3 is generating a persistent IconDB entry.
     * Normal cache hits and icon binding do not invoke this hook.
     */
    private void installIconLabelHook(ClassLoader classLoader) throws Exception {
        Class<?> logicClass = Class.forName(
                "com.android.launcher3.icons.cache.LauncherActivityCachingLogic",
                false, classLoader);
        Method target = logicClass.getDeclaredMethod("getLabel", LauncherActivityInfo.class);

        mIconLabelHookHandle = hook(target)
                .setId("trebuchet-icon-label-cache-override")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    CharSequence original = (CharSequence) chain.proceed();
                    try {
                        String label = getCustomLabelForActivity(
                                (LauncherActivityInfo) chain.getArg(0));
                        return label == null ? original : label;
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to apply the persistent custom label", error);
                        return original;
                    }
                });
    }

    private String getCustomLabelForActivity(LauncherActivityInfo activity) {
        if (activity == null) return null;
        ComponentName component = activity.getComponentName();
        UserHandle user = activity.getUser();
        Context context = mLauncherApplicationContext;
        if (context == null) return null;
        ensureLocalOverridesLoaded(context);
        if (mOverrideValues.isEmpty()) return null;

        String key = user.hashCode() + ":" + component.flattenToString();
        String label = mOverrideValues.get("label:" + key);
        return label == null || label.trim().isEmpty() ? null : label;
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

        mIconSourceHookHandle = hook(target)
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

    /**
     * The editor process has finished, but the saved override table and cache-generation hooks
     * belong to Launcher3. Keep them for later IconDB rebuilds.
     */
    private void releaseEditorSessionState() {
        // The editor has no retained process-local state in Launcher3.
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
        Context appContext = identity.context.getApplicationContext();
        final Context launcherContext = appContext != null ? appContext : identity.context;
        mLauncherApplicationContext = launcherContext;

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
                    persistEditorUriGrants(launcherContext, resultData);
                } else if (resultCode == RESULT_EDITOR_CHANGED) {
                    applyEditorOverrideChanges(resultData);
                } else if (resultCode == RESULT_EDITOR_FINISHED) {
                    releaseEditorSessionState();
                }
            }
        };
        intent.putExtra(EXTRA_EDITOR_RESULT_RECEIVER, resultReceiver);
        intent.putExtra(EXTRA_LAUNCHER_USER_ID, Process.myUserHandle().hashCode());
        ActivityOptions options = ActivityOptions.makeBasic()
                .setShareIdentityEnabled(true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        launcherContext.startActivity(intent, options.toBundle());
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

        UserHandle user = UserHandle.getUserHandleForUid(componentInfo.applicationInfo.uid);
        ComponentName component = new ComponentName(componentInfo.packageName, componentInfo.name);
        Context context = getIconLoadRequestContext(iconLoadRequest);
        ensureLocalOverridesLoaded(context);
        if (mOverrideValues.isEmpty()) return null;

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

    /**
     * Normal cache regeneration reads only Launcher3-owned memory/disk data. It never starts
     * the editor process or opens an editor-owned content URI.
     */
    private Bitmap loadLocalIconBitmap(Context context, String fileName, UserHandle user) {
        if (context == null || fileName == null
                || !fileName.matches("icon_[0-9a-f]{32}\\.png")) {
            return null;
        }

        String cacheKey = user.hashCode() + ":" + fileName;
        Bitmap cached = mIconBitmapCache.get(cacheKey);
        if (cached != null && !cached.isRecycled()) return cached;
        if (cached != null) mIconBitmapCache.remove(cacheKey);

        File hostCache = getHostIconCacheFile(context, user.hashCode(), fileName);
        if (hostCache == null || !hostCache.isFile()) return null;

        Bitmap diskBitmap = BitmapFactory.decodeFile(hostCache.getAbsolutePath());
        if (diskBitmap == null) {
            hostCache.delete();
            return null;
        }
        mIconBitmapCache.put(cacheKey, diskBitmap);
        return diskBitmap;
    }

    /**
     * One-time transfer performed only while an explicit editor callback is active.
     * Once copied, all later icon reads are served from Launcher3's own private files.
     */
    private void cacheLocalIconBitmap(Context context, String fileName, UserHandle user)
            throws Exception {
        if (user == null) throw new IllegalArgumentException("Missing icon user");
        cacheLocalIconBitmap(context, fileName, user.hashCode());
    }

    private void cacheLocalIconBitmap(Context context, String fileName, int userHash)
            throws Exception {
        File hostCache = getHostIconCacheFile(context, userHash, fileName);
        if (hostCache != null && hostCache.isFile()) return;

        Uri uri = new Uri.Builder()
                .scheme("content")
                .authority(LOCAL_ICON_AUTHORITY)
                .appendPath("icons")
                .appendPath(fileName)
                .build();
        Bitmap bitmap = decodeLocalIcon(context, uri);
        if (bitmap == null) {
            throw new FileNotFoundException("Unable to read edited icon " + fileName);
        }

        persistHostIconCache(hostCache, bitmap);
        if (hostCache == null || !hostCache.isFile()) {
            throw new IOException("Unable to persist edited icon in Launcher storage");
        }
        mIconBitmapCache.put(userHash + ":" + fileName, bitmap);
    }

    private void cacheLegacyIconFiles(Context context, Bundle snapshot) throws Exception {
        ArrayList<String> keys = snapshot.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_KEYS);
        ArrayList<String> values = snapshot.getStringArrayList(
                dev.shell.callautoanswer.launchericons.LocalIconProvider.EXTRA_VALUES);
        if (keys == null || values == null) return;

        for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
            String key = keys.get(i);
            String iconFile = values.get(i);
            if (key == null || !key.startsWith("icon:") || iconFile == null) continue;

            String identity = key.substring("icon:".length());
            int separator = identity.indexOf(':');
            if (separator <= 0) continue;
            try {
                int userHash = Integer.parseInt(identity.substring(0, separator));
                cacheLocalIconBitmap(context, iconFile, userHash);
            } catch (NumberFormatException ignored) {
                // Ignore malformed legacy keys; they cannot identify a Launcher user.
            }
        }
    }

    private boolean isHostIconStillReferenced(int userHash, String fileName) {
        String prefix = "icon:" + userHash + ":";
        for (Map.Entry<String, String> entry : mOverrideValues.entrySet()) {
            if (entry.getKey().startsWith(prefix) && fileName.equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    private File getHostIconCacheFile(Context context, int userHash, String fileName) {
        if (context == null || fileName == null
                || !fileName.matches("icon_[0-9a-f]{32}\\.png")) {
            return null;
        }
        File directory = new File(context.getFilesDir(), "callautoanswer_launcher_icon_overrides");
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

    private void refreshComponent(
            ComponentName component, UserHandle user, boolean rebuildIcon) {
        ClassLoader classLoader = mTargetClassLoader;
        if (classLoader == null || component == null || user == null) {
            releaseEditorSessionState();
            return;
        }

        try {
            Context context = mLauncherApplicationContext;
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
                                        component, user, classLoader, rebuildIcon);
                            } catch (Throwable error) {
                                log(Log.ERROR, TAG, "Unable to refresh the edited launcher item", error);
                            } finally {
                                releaseEditorSessionState();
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
            releaseEditorSessionState();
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
            ClassLoader classLoader,
            boolean rebuildIcon) throws Exception {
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

        if (rebuildIcon) {
            // The Launcher3-resident hook applies the saved override during regeneration.
            invalidateSingleIconCacheEntry(iconCache, component, user);
            rebuildPersistentIconCacheEntry(iconCache, resolvedActivity, user, classLoader);
        } else {
            // A name-only edit must keep the existing icon bytes (including legacy custom icons).
            String overrideKey = user.hashCode() + ":" + component.flattenToString();
            String customLabel = mOverrideValues.get("label:" + overrideKey);
            CharSequence labelToPersist = customLabel == null || customLabel.trim().isEmpty()
                    ? resolvedActivity.getLabel() : customLabel;
            updatePersistentIconLabel(iconCache, component, user, labelToPersist);
        }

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

    private void rebuildPersistentIconCacheEntry(
            Object iconCache,
            LauncherActivityInfo activity,
            UserHandle user,
            ClassLoader classLoader) throws Exception {
        Class<?> baseCacheClass = Class.forName(
                "com.android.launcher3.icons.cache.BaseIconCache", false, classLoader);
        Class<?> cachingLogicClass = Class.forName(
                "com.android.launcher3.icons.cache.CachingLogic", false, classLoader);
        Class<?> activityLogicClass = Class.forName(
                "com.android.launcher3.icons.cache.LauncherActivityCachingLogic",
                false, classLoader);
        Object activityLogic = activityLogicClass.getField("INSTANCE").get(null);
        long userSerial = ((Number) iconCache.getClass()
                .getMethod("getSerialNumberForUser", UserHandle.class)
                .invoke(iconCache, user)).longValue();

        Method addIconToDb = baseCacheClass.getMethod(
                "addIconToDBAndMemCache", Object.class, cachingLogicClass, long.class);
        addIconToDb.invoke(iconCache, activity, activityLogic, userSerial);
    }

    /**
     * Updates only the label in the existing IconDB row, preserving the exact cached icon data.
     * This is required for legacy custom icons which may exist in Launcher3's IconDB but have
     * no corresponding icon file in this module's local settings.
     */
    private void updatePersistentIconLabel(
            Object iconCache, ComponentName component, UserHandle user, CharSequence label)
            throws Exception {
        if (label == null) label = component.getPackageName();

        synchronized (iconCache) {
            Class<?> baseCacheClass = iconCache.getClass().getSuperclass();
            if (baseCacheClass == null) {
                throw new NoSuchFieldException("IconCache has no BaseIconCache superclass");
            }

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
            String selection = componentColumn + " = ? AND " + userColumn + " = ?";
            String[] selectionArgs = new String[] {
                    component.flattenToString(), Long.toString(userSerial)
            };

            Method query = iconDb.getClass().getMethod(
                    "query", String[].class, String.class, String[].class);
            Cursor cursor = (Cursor) query.invoke(
                    iconDb, new Object[] {null, selection, selectionArgs});
            if (cursor == null) throw new IllegalStateException("IconDB query returned null");

            ContentValues row = new ContentValues();
            boolean found = false;
            try {
                if (!cursor.moveToFirst()) {
                    throw new IllegalStateException(
                            "Existing IconDB row is missing for " + component.flattenToString());
                }
                int labelIndex = cursor.getColumnIndex("label");
                if (labelIndex < 0) labelIndex = cursor.getColumnIndex("title");
                if (labelIndex < 0) {
                    throw new NoSuchFieldException("IconDB label/title column is unavailable");
                }

                String[] columns = cursor.getColumnNames();
                for (int i = 0; i < columns.length; i++) {
                    String column = columns[i];
                    if (column == null || "rowid".equalsIgnoreCase(column)) continue;
                    if (i == labelIndex) {
                        row.put(column, label.toString());
                        continue;
                    }
                    switch (cursor.getType(i)) {
                        case Cursor.FIELD_TYPE_NULL:
                            row.putNull(column);
                            break;
                        case Cursor.FIELD_TYPE_INTEGER:
                            row.put(column, cursor.getLong(i));
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            row.put(column, cursor.getDouble(i));
                            break;
                        case Cursor.FIELD_TYPE_BLOB:
                            row.put(column, cursor.getBlob(i));
                            break;
                        default:
                            row.put(column, cursor.getString(i));
                            break;
                    }
                }
                found = true;
            } finally {
                cursor.close();
            }

            if (!found) throw new IllegalStateException("Unable to read existing IconDB row");
            iconDb.getClass().getMethod("insertOrReplace", ContentValues.class)
                    .invoke(iconDb, row);
            // Drop only the in-memory lookup entry. The persistent icon bitmap is untouched.
            iconCache.getClass().getMethod("remove", ComponentName.class, UserHandle.class)
                    .invoke(iconCache, component, user);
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
