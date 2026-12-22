package dev.shell.callautoanswer.hook;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.ContextMenu;
import android.view.Menu;
import android.view.View;
import android.widget.EditText;

import dev.shell.callautoanswer.data.PhoneGeoDatabase;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Local-only call-log display-number editor.
 *
 * The call-log row's real number field is deliberately never changed. Only
 * PhoneCallDetails.displayNumber and the location text used by the list are
 * overridden for the selected row.
 */
public final class CallLogDisplayNumberHook {
    private static final String TAG = "CallLogDisplayNumber";
    private static final String CALL_LOG_ADAPTER =
            "com.android.dialer.app.calllog.CallLogAdapter";
    private static final String CALL_LOG_VIEW_HOLDER =
            "com.android.dialer.app.calllog.CallLogListItemViewHolder";
    private static final String PHONE_CALL_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";

    private static final String PREFS_NAME = "call_log_display_number_overrides";
    private static final String PREF_KEY_PREFIX = "row_";
    private static final int MENU_EDIT_DISPLAY_NUMBER = 0x06A1B001;
    private static final String LOCATION_KEY_PREFIX = "geo_";
    private static final String HAS_OVERRIDES_KEY = "has_overrides";

    private final Map<Long, OverrideValue> overrides = new ConcurrentHashMap<>();
    private volatile boolean overridesLoaded;
    private XposedInterface.HookHandle loadDataHookHandle;

    private static final class OverrideValue {
        final String number;
        volatile String location;
        volatile boolean locationResolved;

        OverrideValue(String number, String location, boolean locationResolved) {
            this.number = number;
            this.location = location;
            this.locationResolved = locationResolved;
        }
    }

    private final XposedModule module;
    private final ClassLoader appClassLoader;
    private final String moduleApkPath;
    private final Class<?> holderClass;
    private final Class<?> detailsClass;

    private CallLogDisplayNumberHook(
            XposedModule module, ClassLoader appClassLoader, String moduleApkPath,
            Class<?> holderClass, Class<?> detailsClass) {
        this.module = module;
        this.appClassLoader = appClassLoader;
        this.moduleApkPath = moduleApkPath;
        this.holderClass = holderClass;
        this.detailsClass = detailsClass;
    }

    public static void install(XposedModule module, ClassLoader loader, String moduleApkPath) {
        try {
            Class<?> holder = Class.forName(CALL_LOG_VIEW_HOLDER, false, loader);
            Class<?> details = Class.forName(PHONE_CALL_DETAILS, false, loader);
            CallLogDisplayNumberHook hook =
                    new CallLogDisplayNumberHook(module, loader, moduleApkPath, holder, details);

            // Dormant event hooks only. No call-log row scanning or database access occurs here.
            // The row-render hook is added only after at least one display override exists.
            hook.installContextMenuHook();
            hook.installFragmentResumeHook();
        } catch (Throwable error) {
            Log.e(TAG, "Failed to initialize call-log display-number feature", error);
        }
    }

    private synchronized void installLoadDataHook() throws Exception {
        if (loadDataHookHandle != null || overrides.isEmpty()) {
            return;
        }

        Class<?> adapterClass = Class.forName(CALL_LOG_ADAPTER, false, appClassLoader);
        Method loadData =
                adapterClass.getDeclaredMethod("loadData", holderClass, long.class, detailsClass);
        loadData.setAccessible(true);

        loadDataHookHandle = module.hook(loadData)
                .setId("call-log-display-number-load-data")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result) || overrides.isEmpty()) {
                        return result;
                    }

                    Object holder = chain.getArg(0);
                    long rowId = ((Number) chain.getArg(1)).longValue();
                    OverrideValue override = overrides.get(rowId);
                    if (override == null) {
                        return result;
                    }

                    Context context = getHolderContext(holder);
                    if (context == null) {
                        return result;
                    }

                    try {
                        Object details = chain.getArg(2);
                        applyDisplayOverride(holder, details, override);

                        // Re-run Dialer's formatter on its existing worker thread, using
                        // the custom number and cached location for this row only.
                        Object helper = getField(chain.getThisObject(), "callLogListItemHelper");
                        Method updateDetails =
                                helper.getClass().getMethod("updatePhoneCallDetails", detailsClass);
                        updateDetails.invoke(helper, details);

                        CharSequence locationAndDate =
                                (CharSequence) getField(details, "callLocationAndDate");
                        String marker = "已修改显示";
                        setField(
                                details,
                                "callLocationAndDate",
                                TextUtils.isEmpty(locationAndDate)
                                        ? marker
                                        : marker + " · " + locationAndDate);

                        // displayNumber is presentation-only. The real number field remains
                        // untouched for callback, copy, SMS and block/report actions.
                        setField(holder, "displayNumber", override.number);
                    } catch (Throwable error) {
                        Log.e(TAG, "Could not apply display-number override", error);
                    }
                    return result;
                });
    }

    private void installContextMenuHook() throws Exception {
        Method createMenu =
                holderClass.getDeclaredMethod(
                        "onCreateContextMenu",
                        ContextMenu.class,
                        View.class,
                        ContextMenu.ContextMenuInfo.class);
        createMenu.setAccessible(true);

        module.hook(createMenu)
                .setId("call-log-display-number-context-menu")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object holder = chain.getThisObject();
                    ContextMenu menu = (ContextMenu) chain.getArg(0);

                    long rowId = getRowId(holder);
                    String realNumber = (String) getField(holder, "number");
                    if (rowId <= 0 || TextUtils.isEmpty(realNumber)) {
                        return result;
                    }

                    menu.add(
                                    Menu.NONE,
                                    MENU_EDIT_DISPLAY_NUMBER,
                                    Menu.NONE,
                                    "修改显示号码")
                            .setOnMenuItemClickListener(
                                    item -> {
                                        showEditor(holder);
                                        return true;
                                    });

                    return result;
                });
    }

    private void installFragmentResumeHook() throws Exception {
        Class<?> fragmentClass =
                Class.forName(
                        "com.android.dialer.app.calllog.CallLogFragment",
                        false,
                        appClassLoader);
        Method onResume = fragmentClass.getDeclaredMethod("onResume");
        onResume.setAccessible(true);

        module.hook(onResume)
                .setId("call-log-display-number-lazy-activate")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    activateIfVisible(chain.getThisObject(), fragmentClass);
                    // Restore values from local cache only; no number lookup happens here.
                    return chain.proceed();
                });

        // ViewPager can resume a tab while hidden and reveal it later without another onResume.
        Method setUserVisibleHint =
                fragmentClass.getMethod("setUserVisibleHint", boolean.class);
        module.hook(setUserVisibleHint)
                .setId("call-log-display-number-visible-cache-restore")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    boolean visible = Boolean.TRUE.equals(chain.getArg(0));
                    Object fragment = chain.getThisObject();
                    Object result = chain.proceed();
                    if (visible) {
                        activateIfVisible(fragment, fragmentClass);
                    }
                    return result;
                });
    }

    private void activateIfVisible(Object fragment, Class<?> fragmentClass) {
        try {
            Method getContext = fragmentClass.getMethod("getContext");
            Context context = (Context) getContext.invoke(fragment);
            if (context == null) {
                return;
            }

            boolean visible = true;
            try {
                Method getUserVisibleHint = fragmentClass.getMethod("getUserVisibleHint");
                visible = Boolean.TRUE.equals(getUserVisibleHint.invoke(fragment));
            } catch (Throwable ignored) {
            }

            if (visible) {
                activateFromStoredOverrides(context);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not restore saved call-log display cache", error);
        }
    }

    private synchronized void activateFromStoredOverrides(Context context) {
        if (!overridesLoaded) {
            overridesLoaded = true;
            SharedPreferences preferences = getPreferences(context);
            // With no custom rows saved, do not load the row table or enable row rendering.
            if (!preferences.getBoolean(HAS_OVERRIDES_KEY, false)) {
                return;
            }
            Map<String, ?> all = preferences.getAll();
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (!key.startsWith(PREF_KEY_PREFIX) || !(value instanceof String)) {
                    continue;
                }

                try {
                    long rowId = Long.parseLong(key.substring(PREF_KEY_PREFIX.length()));
                    String number = (String) value;
                    if (rowId <= 0 || TextUtils.isEmpty(number)) {
                        continue;
                    }

                    String locationKey = LOCATION_KEY_PREFIX + rowId;
                    boolean locationResolved = all.containsKey(locationKey);
                    String location = locationResolved
                            ? getPreferences(context).getString(locationKey, "")
                            : null;
                    overrides.put(
                            rowId,
                            new OverrideValue(number, location, locationResolved));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        if (!overrides.isEmpty()) {
            try {
                installLoadDataHook();
            } catch (Throwable error) {
                Log.e(TAG, "Could not activate saved call-log display overrides", error);
            }
        }
    }

    private void showEditor(Object holder) {
        try {
            Context context = getHolderContext(holder);
            long rowId = getRowId(holder);
            if (context == null || rowId <= 0) {
                return;
            }

            // Explicit menu selection restores persisted display values into the memory cache.
            // This reads only saved values; it does not load the phone database.
            activateFromStoredOverrides(context);

            String savedOverride = getOverride(context, rowId);
            String currentDisplay = savedOverride;
            if (TextUtils.isEmpty(currentDisplay)) {
                currentDisplay = (String) getField(holder, "displayNumber");
            }
            if (TextUtils.isEmpty(currentDisplay)) {
                currentDisplay = (String) getField(holder, "number");
            }

            EditText input = new EditText(context);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_PHONE);
            input.setHint("输入要显示的号码");
            input.setText(currentDisplay == null ? "" : currentDisplay);
            input.setSelection(input.length());

            AlertDialog.Builder builder =
                    new AlertDialog.Builder(context)
                            .setTitle("修改通话记录显示号码")
                            .setMessage(
                                    "仅修改本机通话记录列表的显示号码和归属地。真实通话记录、回拨号码及通话操作保持不变。")
                            .setView(input)
                            .setPositiveButton(
                                    "保存",
                                    (dialog, which) -> {
                                        String value = input.getText().toString().trim();
                                        if (value.isEmpty()) {
                                            clearOverride(context, rowId);
                                        } else {
                                            saveOverride(context, holder, rowId, value);
                                        }
                                        refreshRow(holder);
                                    })
                            .setNegativeButton("取消", null);

            if (!TextUtils.isEmpty(savedOverride)) {
                builder.setNeutralButton(
                        "恢复原号码",
                        (dialog, which) -> {
                            clearOverride(context, rowId);
                            refreshRow(holder);
                        });
            }
            builder.show();
        } catch (Throwable error) {
            Log.e(TAG, "Could not open display-number editor", error);
        }
    }

    private void applyDisplayOverride(
            Object holder, Object details, OverrideValue override) throws Exception {
        // List binding only reads the already-resolved location from the memory cache.
        // Number-range database access is confined to the explicit Save action.
        String location =
                override.locationResolved && !TextUtils.isEmpty(override.location)
                        ? override.location
                        : null;
        setField(details, "displayNumber", override.number);
        setField(details, "geocode", location);

        // Only the list presentation is changed. Contact data and the real number stay intact.
        setField(details, "namePrimary", null);
        setField(details, "nameAlternative", null);
        setField(holder, "displayNumber", override.number);
    }

    private String lookupWithDialerGeocoder(Context context, String number, String countryIso) {
        try {
            Class<?> helper =
                    Class.forName(
                            "com.android.dialer.phonenumberutil.PhoneNumberHelper",
                            false,
                            appClassLoader);
            Method lookup =
                    helper.getDeclaredMethod(
                            "getGeoDescription", Context.class, String.class, String.class);
            Object result = lookup.invoke(null, context, number, countryIso);
            return result == null ? null : result.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void saveOverride(
            Context context, Object holder, long rowId, String number) {
        OverrideValue old = overrides.get(rowId);
        boolean sameNumber = old != null && number.equals(old.number);

        if (sameNumber && old.locationResolved) {
            overrides.put(rowId, old);
            getPreferences(context)
                    .edit()
                    .putString(PREF_KEY_PREFIX + rowId, number)
                    .putString(
                            LOCATION_KEY_PREFIX + rowId,
                            old.location == null ? "" : old.location)
                    .putBoolean(HAS_OVERRIDES_KEY, true)
                    .commit();
        } else {
            // Persist the edited number immediately. Geo lookup is a short one-shot task
            // started only by this explicit Save action; it is never a service or scheduled job.
            OverrideValue pending = new OverrideValue(number, null, false);
            overrides.put(rowId, pending);
            getPreferences(context)
                    .edit()
                    .putString(PREF_KEY_PREFIX + rowId, number)
                    .remove(LOCATION_KEY_PREFIX + rowId)
                    .putBoolean(HAS_OVERRIDES_KEY, true)
                    .commit();

            String countryIso = null;
            try {
                countryIso = (String) getField(holder, "countryIso");
            } catch (Throwable ignored) {
            }
            final String savedCountryIso = countryIso;
            final Context lookupContext = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;

            Thread lookupThread = new Thread(() -> {
                String location = PhoneGeoDatabase.lookup(moduleApkPath, number);
                if (TextUtils.isEmpty(location)) {
                    location = lookupWithDialerGeocoder(
                            lookupContext, number, savedCountryIso);
                }
                final String resolvedLocation = location == null ? "" : location;

                OverrideValue current = overrides.get(rowId);
                if (current != pending || !number.equals(current.number)) {
                    return;
                }

                current.location = resolvedLocation;
                current.locationResolved = true;
                getPreferences(lookupContext)
                        .edit()
                        .putString(LOCATION_KEY_PREFIX + rowId, resolvedLocation)
                        .apply();

                new Handler(Looper.getMainLooper()).post(() -> {
                    // RecyclerView may have reused this holder while lookup was running.
                    if (getRowId(holder) == rowId) {
                        refreshRow(holder);
                    }
                });
            }, "CallLogGeoLookup");
            lookupThread.start();
        }

        try {
            installLoadDataHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not activate call-log display override", error);
        }
    }

    private synchronized void clearOverride(Context context, long rowId) {
        overrides.remove(rowId);
        SharedPreferences preferences = getPreferences(context);
        SharedPreferences.Editor editor = preferences.edit()
                .remove(PREF_KEY_PREFIX + rowId)
                .remove(LOCATION_KEY_PREFIX + rowId);
        if (overrides.isEmpty()) {
            editor.putBoolean(HAS_OVERRIDES_KEY, false);
        }
        editor.commit();

        // Remove the per-row callback immediately when the last override is cleared.
        if (overrides.isEmpty() && loadDataHookHandle != null) {
            loadDataHookHandle.unhook();
            loadDataHookHandle = null;
        }
    }

    private static String getOverride(Context context, long rowId) {
        return getPreferences(context).getString(PREF_KEY_PREFIX + rowId, null);
    }

    private static SharedPreferences getPreferences(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static Context getHolderContext(Object holder) {
        try {
            Object itemView = getField(holder, "itemView");
            return itemView instanceof View ? ((View) itemView).getContext() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long getRowId(Object holder) {
        try {
            return ((Number) getField(holder, "rowId")).longValue();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static void refreshRow(Object holder) {
        try {
            Method getAdapter = holder.getClass().getMethod("getBindingAdapter");
            Method getPosition = holder.getClass().getMethod("getBindingAdapterPosition");
            Object adapter = getAdapter.invoke(holder);
            int position = ((Number) getPosition.invoke(holder)).intValue();
            if (adapter != null && position >= 0) {
                Method notifyChanged =
                        adapter.getClass().getMethod("notifyItemChanged", int.class);
                notifyChanged.invoke(adapter, position);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not rebind edited call-log row", error);
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("Target is null for field " + name);
        }
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("Target is null for field " + name);
        }
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }
}
