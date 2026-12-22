package dev.shell.callautoanswer.hook;

import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.text.TextUtils;
import android.util.Log;
import android.view.ContextMenu;
import android.view.Menu;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dev.shell.callautoanswer.phonegeo.PhoneGeoDatabase;
import dev.shell.callautoanswer.phonegeo.SpecialNumberDatabase;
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
    private static final String HAS_OVERRIDES_KEY = "has_overrides";
    private static final String GEO_NUMBER_KEY_PREFIX = "geo_v6_number_row_";
    private static final String GEO_COUNTRY_KEY_PREFIX = "geo_v6_country_row_";
    private static final String GEO_VALUE_KEY_PREFIX = "geo_v6_value_row_";
    private static final String FEATURE_PREFS_NAME = "call_log_display_number_feature";
    private static final String FEATURE_ENABLED_KEY = "enabled";
    private static volatile CallLogDisplayNumberHook instance;

    private final Map<Long, OverrideValue> overrides = new ConcurrentHashMap<>();
    private final Map<Long, GeoCacheValue> geoCache = new ConcurrentHashMap<>();
    private volatile boolean overridesLoaded;
    private XposedInterface.HookHandle loadDataHookHandle;
    private XposedInterface.HookHandle startupGateHookHandle;
    private XposedInterface.HookHandle contextMenuHookHandle;
    private XposedInterface.HookHandle fragmentResumeHookHandle;
    private XposedInterface.HookHandle visibleHintHookHandle;
    private volatile boolean featureEnabled;

    private static final class OverrideValue {
        final String number;
        OverrideValue(String number) {
            this.number = number;
        }
    }

    private static final class GeoCacheValue {
        final String number;
        final String countryIso;
        final String description;

        GeoCacheValue(String number, String countryIso, String description) {
            this.number = number;
            this.countryIso = countryIso;
            this.description = description;
        }

        boolean matches(String number, String countryIso) {
            return this.number.equals(number) && this.countryIso.equals(countryIso);
        }
    }

    private final XposedModule module;
    private final String moduleApkPath;
    private ClassLoader appClassLoader;
    private Class<?> holderClass;
    private Class<?> detailsClass;

    private CallLogDisplayNumberHook(XposedModule module) {
        this.module = module;
        this.moduleApkPath = module.getModuleApplicationInfo().sourceDir;
    }

    public static void prepare(XposedModule module) {
        try {
            CallLogDisplayNumberHook hook = new CallLogDisplayNumberHook(module);
            instance = hook;
            hook.installStartupGate();
        } catch (Throwable error) {
            Log.e(TAG, "Failed to prepare call-log display-number feature", error);
        }
    }

    public static void setEnabled(Context context, boolean enabled) {
        CallLogDisplayNumberHook current = instance;
        if (current != null) {
            current.updateFeatureEnabled(context, enabled);
        }
    }

    private void installStartupGate() throws Exception {
        Method attach = Application.class.getDeclaredMethod("attach", Context.class);
        startupGateHookHandle = module.hook(attach)
                .setId("call-log-display-number-startup-gate")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Context context = (Context) chain.getArg(0);
                    initializeFeatureFromPreferences(context);
                    XposedInterface.HookHandle handle = startupGateHookHandle;
                    startupGateHookHandle = null;
                    if (handle != null) {
                        handle.unhook();
                    }
                    return result;
                });
    }

    private synchronized void initializeFeatureFromPreferences(Context context) {
        boolean enabled = getFeaturePreferences(context)
                .getBoolean(FEATURE_ENABLED_KEY, false);
        if (enabled) {
            boolean hasStoredOverrides = getPreferences(context)
                    .getBoolean(HAS_OVERRIDES_KEY, false);
            activateFeature(context.getClassLoader(), hasStoredOverrides);
        }
    }

    private synchronized void updateFeatureEnabled(Context context, boolean enabled) {
        getFeaturePreferences(context).edit()
                .putBoolean(FEATURE_ENABLED_KEY, enabled)
                .apply();
        if (enabled) {
            boolean hasStoredOverrides = getPreferences(context)
                    .getBoolean(HAS_OVERRIDES_KEY, false);
            activateFeature(context.getClassLoader(), hasStoredOverrides);
        } else {
            deactivateFeature();
        }
    }

    private void activateFeature(ClassLoader loader, boolean restoreStoredOverrides) {
        if (featureEnabled) {
            return;
        }
        featureEnabled = true;
        try {
            appClassLoader = loader;
            holderClass = Class.forName(CALL_LOG_VIEW_HOLDER, false, loader);
            detailsClass = Class.forName(PHONE_CALL_DETAILS, false, loader);
            installContextMenuHook();
            // Saved row overrides need one lazy restore. With no saved rows,
            // avoid keeping fragment lifecycle hooks installed while the app runs.
            if (restoreStoredOverrides) {
                installFragmentResumeHook();
            }
        } catch (Throwable error) {
            deactivateFeature();
            Log.e(TAG, "Could not activate call-log display-number feature", error);
        }
    }

    private synchronized void deactivateFeature() {
        featureEnabled = false;
        unhook(contextMenuHookHandle);
        contextMenuHookHandle = null;
        unhook(fragmentResumeHookHandle);
        fragmentResumeHookHandle = null;
        unhook(visibleHintHookHandle);
        visibleHintHookHandle = null;
        unhook(loadDataHookHandle);
        loadDataHookHandle = null;
        overrides.clear();
        geoCache.clear();
        overridesLoaded = false;
        holderClass = null;
        detailsClass = null;
        appClassLoader = null;
    }

    private static void unhook(XposedInterface.HookHandle handle) {
        if (handle != null) {
            handle.unhook();
        }
    }

    private void uninstallFragmentRestoreHooks() {
        unhook(fragmentResumeHookHandle);
        fragmentResumeHookHandle = null;
        unhook(visibleHintHookHandle);
        visibleHintHookHandle = null;
    }

    private static SharedPreferences getFeaturePreferences(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return app.getSharedPreferences(FEATURE_PREFS_NAME, Context.MODE_PRIVATE);
    }

    private synchronized void installLoadDataHook() throws Exception {
        if (!featureEnabled || loadDataHookHandle != null || overrides.isEmpty()) {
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
                    if (overrides.isEmpty()) {
                        return chain.proceed();
                    }

                    Object holder = chain.getArg(0);
                    long rowId = ((Number) chain.getArg(1)).longValue();
                    OverrideValue override = overrides.get(rowId);
                    if (override == null) {
                        return chain.proceed();
                    }

                    Object details = chain.getArg(2);
                    Object adapter = chain.getThisObject();
                    Object result = chain.proceed();

                    if (Boolean.TRUE.equals(result)) {
                        Object originalNumber = null;
                        try {
                            // Use the latest override in case the user saved again while this
                            // worker was loading the call-log row.
                            OverrideValue current = overrides.get(rowId);
                            if (current == null) {
                                return result;
                            }

                            originalNumber = getField(details, "number");
                            applyDisplayOverride(holder, details, current);

                            // loadData runs on Dialer's worker thread. Resolve geo here, before
                            // the row is returned for UI binding, so number and location appear
                            // together in the same native bind operation.
                            String geoDescription =
                                    getCachedNativeGeoDescription(
                                            holder, details, rowId, current.number);
                            setField(details, "geocode", geoDescription);

                            // Build the native location/date text with the edited number, then
                            // restore the real number before Dialer binds call actions.
                            setField(details, "number", current.number);
                            updateNativeCallLocationAndDate(adapter, details);
                            postVisibleLocationUpdate(
                                    holder, adapter, details, rowId, current.number);
                        } catch (Throwable error) {
                            Log.e(TAG, "Could not prepare edited call-log row", error);
                        } finally {
                            if (originalNumber != null) {
                                setField(details, "number", originalNumber);
                            }
                        }
                    }
                    return result;
                });
    }

    private String getCachedNativeGeoDescription(
            Object holder, Object details, long rowId, String number) {
        try {
            Context context = getHolderContext(holder);
            if (context == null) {
                return null;
            }

            String countryIso = (String) getField(details, "countryIso");
            if (TextUtils.isEmpty(countryIso) && getRowId(holder) == rowId) {
                Object holderCountryIso = getField(holder, "countryIso");
                countryIso = holderCountryIso == null ? "" : holderCountryIso.toString();
            }

            // The call-log cursor normally supplies countryIso. If it is absent,
            // use Dialer's own network/locale fallback for this phone account.
            if (TextUtils.isEmpty(countryIso)) {
                Class<?> helperClass =
                        Class.forName(
                                "com.android.dialer.phonenumberutil.PhoneNumberHelper",
                                false,
                                appClassLoader);
                Class<?> accountHandleClass =
                        Class.forName("android.telecom.PhoneAccountHandle");
                Method getCurrentCountryIso =
                        helperClass.getDeclaredMethod(
                                "getCurrentCountryIso", Context.class, accountHandleClass);
                Object accountHandle = getField(details, "accountHandle");
                Object resolved =
                        getCurrentCountryIso.invoke(null, context, accountHandle);
                countryIso = resolved == null ? "" : resolved.toString();
            }

            return getCachedGeoDescription(context, rowId, number, countryIso);
        } catch (Throwable error) {
            Log.w(TAG, "Could not read call-log country or resolve edited geo", error);
            return null;
        }
    }

    private String getCachedGeoDescription(
            Context context, long rowId, String number, String countryIso) {
        String normalizedCountry = countryIso == null ? "" : countryIso;

        // Read the versioned local result cache first. On a miss, Dialer's native
        // offline geocoder runs before the optional local database fallback.
        synchronized (geoCache) {
            GeoCacheValue cached = geoCache.get(rowId);
            if (cached != null && cached.matches(number, normalizedCountry)) {
                return TextUtils.isEmpty(cached.description) ? null : cached.description;
            }

            SharedPreferences preferences = getPreferences(context);
            String numberKey = GEO_NUMBER_KEY_PREFIX + rowId;
            String countryKey = GEO_COUNTRY_KEY_PREFIX + rowId;
            String valueKey = GEO_VALUE_KEY_PREFIX + rowId;

            String storedNumber = preferences.getString(numberKey, null);
            String storedCountry = preferences.getString(countryKey, "");
            if (number.equals(storedNumber) && normalizedCountry.equals(storedCountry)) {
                String storedDescription = preferences.getString(valueKey, "");
                geoCache.put(
                        rowId,
                        new GeoCacheValue(number, normalizedCountry, storedDescription));
                return TextUtils.isEmpty(storedDescription) ? null : storedDescription;
            }

            OverrideValue activeOverride = overrides.get(rowId);
            if (activeOverride == null || !number.equals(activeOverride.number)) {
                return null;
            }

            try {
                Context appContext = context.getApplicationContext();
                if (appContext == null) {
                    appContext = context;
                }
                String nativeDescription = "";
                try {
                    Class<?> helperClass =
                            Class.forName(
                                    "com.android.dialer.phonenumberutil.PhoneNumberHelper",
                                    false,
                                    appClassLoader);
                    Method getGeoDescription =
                            helperClass.getDeclaredMethod(
                                    "getGeoDescription", Context.class, String.class, String.class);
                    Object result =
                            getGeoDescription.invoke(
                                    null, appContext, number, normalizedCountry);
                    nativeDescription = result == null ? "" : result.toString();
                } catch (Throwable nativeError) {
                    Log.w(TAG, "Native offline geo lookup failed; trying local fallback", nativeError);
                }

                // The local database is touched only when native lookup is empty or
                // returns a country-only description. Successful native regions win.
                String description = PhoneGeoDatabase.resolve(
                        appContext, number, normalizedCountry, nativeDescription, moduleApkPath);
                if (description == null) {
                    description = "";
                }

                // A newer edit may have arrived while the offline lookup was running.
                activeOverride = overrides.get(rowId);
                if (activeOverride == null || !number.equals(activeOverride.number)) {
                    return null;
                }

                // Store successful and empty results alike. Future row binds are cache-only.
                geoCache.put(
                        rowId,
                        new GeoCacheValue(number, normalizedCountry, description));
                preferences.edit()
                        .putString(numberKey, number)
                        .putString(countryKey, normalizedCountry)
                        .putString(valueKey, description)
                        .apply();

                Log.d(TAG, "Resolved edited call-log geo for row " + rowId
                        + ", result length=" + description.length());
                return TextUtils.isEmpty(description) ? null : description;
            } catch (Throwable error) {
                Log.w(TAG, "Could not resolve edited call-log geo for row " + rowId, error);
                return null;
            }
        }
    }

    private void updateNativeCallLocationAndDate(Object adapter, Object details) {
        try {
            Object listItemHelper = getField(adapter, "callLogListItemHelper");
            Object phoneCallDetailsHelper = getField(listItemHelper, "phoneCallDetailsHelper");
            Method getCallLocationAndDate =
                    phoneCallDetailsHelper.getClass().getDeclaredMethod(
                            "getCallLocationAndDate", detailsClass);
            getCallLocationAndDate.setAccessible(true);
            CharSequence locationAndDate =
                    (CharSequence) getCallLocationAndDate.invoke(phoneCallDetailsHelper, details);
            setField(details, "callLocationAndDate", locationAndDate);
        } catch (Throwable error) {
            Log.w(TAG, "Could not rebuild native call-log geo text", error);
        }
    }

    private void postVisibleLocationUpdate(
            Object holder, Object adapter, Object details, long rowId, String editedNumber) {
        try {
            Object itemViewObject = getField(holder, "itemView");
            if (!(itemViewObject instanceof View)) {
                return;
            }

            Object listItemHelper = getField(adapter, "callLogListItemHelper");
            Object phoneCallDetailsHelper = getField(listItemHelper, "phoneCallDetailsHelper");
            Object phoneCallDetailsViews = getField(holder, "phoneCallDetailsViews");
            Method setDetailText =
                    phoneCallDetailsHelper.getClass().getDeclaredMethod(
                            "setDetailText", phoneCallDetailsViews.getClass(),
                            Integer.class, detailsClass);
            setDetailText.setAccessible(true);

            int[] callTypes = (int[]) getField(details, "callTypes");
            Integer callCount = callTypes != null && callTypes.length > 3
                    ? callTypes.length : null;

            View itemView = (View) itemViewObject;
            boolean posted = itemView.post(() -> {
                try {
                    // A recycled holder must never receive another row's geo text.
                    if (getRowId(holder) != rowId) {
                        return;
                    }
                    OverrideValue current = overrides.get(rowId);
                    if (current == null || !editedNumber.equals(current.number)) {
                        return;
                    }
                    // Use Dialer's own renderer for the location/date line, including
                    // grouped-call count and voicemail duration, but update only this TextView.
                    setDetailText.invoke(
                            phoneCallDetailsHelper, phoneCallDetailsViews, callCount, details);
                } catch (Throwable error) {
                    Log.w(TAG, "Could not update visible call-log geo text", error);
                }
            });
            if (!posted) {
                Log.w(TAG, "Visible call-log geo update was not queued");
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not schedule visible call-log geo update", error);
        }
    }

    private void installContextMenuHook() throws Exception {
        Method createMenu =
                holderClass.getDeclaredMethod(
                        "onCreateContextMenu",
                        ContextMenu.class,
                        View.class,
                        ContextMenu.ContextMenuInfo.class);
        createMenu.setAccessible(true);

        contextMenuHookHandle = module.hook(createMenu)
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

        fragmentResumeHookHandle = module.hook(onResume)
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
        visibleHintHookHandle = module.hook(setUserVisibleHint)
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
        if (!featureEnabled) {
            return;
        }
        if (!overridesLoaded) {
            overridesLoaded = true;
            SharedPreferences preferences = getPreferences(context);
            // With no custom rows saved, do not load the row table or enable row rendering.
            if (!preferences.getBoolean(HAS_OVERRIDES_KEY, false)) {
                uninstallFragmentRestoreHooks();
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

                    overrides.put(rowId, new OverrideValue(number));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        if (overrides.isEmpty()) {
            uninstallFragmentRestoreHooks();
            return;
        }

        try {
            installLoadDataHook();
            // Once the persisted row map and its rendering hook are ready, no
            // further fragment visibility callbacks are needed in this process.
            if (loadDataHookHandle != null) {
                uninstallFragmentRestoreHooks();
            }
        } catch (Throwable error) {
            // Keep the lazy restore hooks so a later visible resume can retry.
            Log.e(TAG, "Could not activate saved call-log display overrides", error);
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

            final boolean[] refreshAfterDismiss = new boolean[]{false};

            EditText input = new EditText(context);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
            input.setHint("输入号码（仅数字）");
            input.setText(normalizeInitialNumber(currentDisplay));
            input.setSelection(input.length());

            AlertDialog.Builder builder =
                    new AlertDialog.Builder(context)
                            .setTitle("修改通话记录显示号码")
                            .setMessage("仅修改本机通话记录列表中的号码显示，其他通话操作保持不变。")
                            .setView(input)
                            .setPositiveButton("保存", null)
                            .setNegativeButton("取消", null);

            if (!TextUtils.isEmpty(savedOverride)) {
                builder.setNeutralButton(
                        "恢复原号码",
                        (dialog, which) -> {
                            clearOverride(context, rowId);
                            refreshAfterDismiss[0] = true;
                        });
            }

            AlertDialog dialog = builder.create();
            dialog.setOnShowListener(ignored -> {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    String value = input.getText().toString();
                    if (!isDigitsOnly(value)) {
                        input.setError("请输入数字号码，不要添加空格或符号");
                        return;
                    }

                    saveOverride(context, holder, rowId, value);
                    dialog.dismiss();
                });
            });
            dialog.setOnDismissListener(ignored -> {
                if (refreshAfterDismiss[0]) {
                    refreshRow(holder);
                }
            });
            dialog.show();
        } catch (Throwable error) {
            Log.e(TAG, "Could not open display-number editor", error);
        }
    }

    private void applyDisplayOverride(
            Object holder, Object details, OverrideValue override) throws Exception {
        // Resolve the edited number through the same local special-number database used
        // by the normal call-log display hook. A miss falls back to the formatted number.
        String specialName = resolveSpecialNumberName(holder, override.number);
        String displayNumber = TextUtils.isEmpty(specialName)
                ? formatMobileNumber(override.number) : specialName;
        setField(details, "displayNumber", displayNumber);
        setField(details, "namePrimary", null);
        setField(details, "nameAlternative", null);
        setField(holder, "displayNumber", displayNumber);
        setField(holder, "nameOrNumber", displayNumber);
    }

    private String resolveSpecialNumberName(Object holder, String number) {
        Context context = getHolderContext(holder);
        if (context == null || TextUtils.isEmpty(number)) {
            return null;
        }
        return SpecialNumberDatabase.lookup(context, number, moduleApkPath);
    }

    private static String formatMobileNumber(String number) {
        if (TextUtils.isEmpty(number) || number.length() <= 5) {
            return number;
        }

        // Domestic area-code calls are displayed as area code + one space + local number.
        // The three-digit prefixes are the major-city codes; other domestic area codes
        // use four digits including the leading long-distance prefix '0'.
        int areaCodeLength = getDomesticAreaCodeLength(number);
        if (areaCodeLength > 0 && number.length() - areaCodeLength >= 4) {
            return number.substring(0, areaCodeLength) + " " + number.substring(areaCodeLength);
        }

        int firstGroupLength = (number.length() - 1) % 4 + 1;
        StringBuilder formatted = new StringBuilder(number.length() + 2);
        formatted.append(number, 0, firstGroupLength);
        for (int start = firstGroupLength; start < number.length(); start += 4) {
            formatted.append(' ');
            formatted.append(number, start, Math.min(start + 4, number.length()));
        }
        return formatted.toString();
    }

    private static int getDomesticAreaCodeLength(String number) {
        if (number.length() < 7 || number.charAt(0) != '0') {
            return 0;
        }

        String prefix = number.substring(0, 3);
        switch (prefix) {
            case "010":
            case "020":
            case "021":
            case "022":
            case "023":
            case "024":
            case "025":
            case "027":
            case "028":
            case "029":
                return 3;
            default:
                char secondDigit = number.charAt(1);
                return secondDigit >= '3' && secondDigit <= '9' ? 4 : 0;
        }
    }

    private static boolean isDigitsOnly(String value) {
        if (TextUtils.isEmpty(value)) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String normalizeInitialNumber(String value) {
        if (TextUtils.isEmpty(value)) {
            return "";
        }
        StringBuilder digits = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        String result = digits.toString();
        if (result.startsWith("0086") && result.length() == 15) {
            result = result.substring(4);
        } else if (result.startsWith("86") && result.length() == 13) {
            result = result.substring(2);
        }
        return result;
    }

    private void saveOverride(Context context, Object holder, long rowId, String number) {
        if (!featureEnabled) {
            return;
        }
        // Update the currently visible number synchronously.
        overrides.put(rowId, new OverrideValue(number));
        applyImmediateDisplay(holder, number);

        try {
            installLoadDataHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not activate call-log display override", error);
        }

        // Resolve the new number independently of RecyclerView rebinding.
        resolveGeoAndUpdateVisibleRow(context, holder, rowId, number);
    }

    private void resolveGeoAndUpdateVisibleRow(
            Context context, Object holder, long rowId, String number) {
        final String countryIso;
        final View itemView;
        try {
            Object value = getField(holder, "countryIso");
            String resolvedCountry = value == null ? "" : value.toString();
            if (TextUtils.isEmpty(resolvedCountry)) {
                Class<?> helperClass =
                        Class.forName(
                                "com.android.dialer.phonenumberutil.PhoneNumberHelper",
                                false,
                                appClassLoader);
                Class<?> accountHandleClass = Class.forName("android.telecom.PhoneAccountHandle");
                Method getCurrentCountryIso =
                        helperClass.getDeclaredMethod(
                                "getCurrentCountryIso", Context.class, accountHandleClass);
                getCurrentCountryIso.setAccessible(true);
                Object accountHandle = getField(holder, "accountHandle");
                Object resolved = getCurrentCountryIso.invoke(null, context, accountHandle);
                resolvedCountry = resolved == null ? "" : resolved.toString();
            }
            countryIso = resolvedCountry;
            Object view = getField(holder, "itemView");
            if (!(view instanceof View)) {
                return;
            }
            itemView = (View) view;
        } catch (Throwable error) {
            Log.w(TAG, "Could not prepare edited-number geo lookup", error);
            return;
        }

        Thread lookupThread = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {
            }

            String description;
            String specialName;
            try {
                // Both local lookups run only after an explicit edit, on the existing
                // low-priority worker. The special-number database caches hits and misses.
                specialName = resolveSpecialNumberName(holder, number);
                description = getCachedGeoDescription(context, rowId, number, countryIso);
                if (description == null) {
                    description = "";
                }
            } catch (Throwable error) {
                Log.w(TAG, "Could not resolve edited-number local data for row " + rowId, error);
                specialName = null;
                description = "";
            }

            OverrideValue current = overrides.get(rowId);
            if (current == null || !number.equals(current.number)) {
                return;
            }

            // Publish the number and its completed geo result together. The UI number was
            // already changed synchronously above; subsequent binds now read this pair.
            // getCachedGeoDescription has already committed the geo cache on a miss.
            // Here only persist the display-number override after lookup completion.
            getPreferences(context).edit()
                    .putString(PREF_KEY_PREFIX + rowId, number)
                    .putBoolean(HAS_OVERRIDES_KEY, true)
                    .apply();

            final String finalDescription = description;
            final String finalSpecialName = specialName;
            itemView.post(() -> {
                try {
                    if (getRowId(holder) != rowId) {
                        return;
                    }
                    OverrideValue latest = overrides.get(rowId);
                    if (latest == null || !number.equals(latest.number)) {
                        return;
                    }
                    applyImmediateDisplay(holder, number, finalSpecialName);
                    applyImmediateGeo(holder, finalDescription);
                } catch (Throwable error) {
                    Log.w(TAG, "Could not update visible call-log geo for row " + rowId, error);
                }
            });
        }, "CallLogEditedGeo");
        lookupThread.setPriority(Thread.MIN_PRIORITY);
        lookupThread.start();
    }

    private void applyImmediateGeo(Object holder, String description) throws Exception {
        if (Boolean.TRUE.equals(getField(holder, "isSpam"))
                || Boolean.TRUE.equals(getField(holder, "isBlocked"))) {
            return;
        }

        Object phoneViews = getField(holder, "phoneCallDetailsViews");
        Object locationView = getField(phoneViews, "callLocationAndDate");
        if (!(locationView instanceof TextView)) {
            return;
        }

        TextView textView = (TextView) locationView;
        String currentText = textView.getText() == null ? "" : textView.getText().toString();
        Object oldValue = getField(holder, "callTypeOrLocation");
        String oldLocation = oldValue == null ? "" : oldValue.toString();

        if (!TextUtils.isEmpty(oldLocation)) {
            int index = currentText.indexOf(oldLocation);
            if (index >= 0) {
                if (TextUtils.isEmpty(description)) {
                    int end = index + oldLocation.length();
                    if (currentText.startsWith(", ", end)) {
                        end += 2;
                    } else if (index >= 2 && currentText.substring(index - 2, index).equals(", ")) {
                        index -= 2;
                    }
                    currentText = currentText.substring(0, index) + currentText.substring(end);
                } else {
                    currentText = currentText.substring(0, index)
                            + description
                            + currentText.substring(index + oldLocation.length());
                }
            } else if (!TextUtils.isEmpty(description)
                    && !currentText.contains(description)) {
                currentText = insertGeoBeforeDate(holder, currentText, description);
            }
        } else if (!TextUtils.isEmpty(description) && !currentText.contains(description)) {
            currentText = insertGeoBeforeDate(holder, currentText, description);
        }

        textView.setText(currentText);
        setField(holder, "callTypeOrLocation", description);
    }

    private static String insertGeoBeforeDate(Object holder, String currentText, String description) {
        int insertionPoint = 0;
        try {
            Object callIds = getField(holder, "callIds");
            if (callIds instanceof long[] && ((long[]) callIds).length > 3) {
                int separator = currentText.indexOf(", ");
                if (separator >= 0) {
                    insertionPoint = separator + 2;
                }
            }
        } catch (Throwable ignored) {
        }

        String prefix = currentText.substring(0, insertionPoint);
        String suffix = currentText.substring(insertionPoint);
        return prefix + description + (TextUtils.isEmpty(suffix) ? "" : ", " + suffix);
    }

    private void applyImmediateDisplay(Object holder, String number) {
        applyImmediateDisplay(holder, number, null);
    }

    private void applyImmediateDisplay(Object holder, String number, String specialName) {
        try {
            String displayNumber = TextUtils.isEmpty(specialName)
                    ? formatMobileNumber(number) : specialName;
            setField(holder, "displayNumber", displayNumber);
            setField(holder, "nameOrNumber", displayNumber);
            Object phoneViews = getField(holder, "phoneCallDetailsViews");
            Object nameView = getField(phoneViews, "nameView");
            if (nameView instanceof TextView) {
                TextView textView = (TextView) nameView;
                textView.setText(displayNumber);
                textView.setTextDirection(View.TEXT_DIRECTION_LTR);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not update visible call-log number immediately", error);
        }
    }

    private synchronized void clearOverride(Context context, long rowId) {
        overrides.remove(rowId);
        SharedPreferences preferences = getPreferences(context);
        geoCache.remove(rowId);
        SharedPreferences.Editor editor = preferences.edit()
                .remove(PREF_KEY_PREFIX + rowId)
                .remove(GEO_NUMBER_KEY_PREFIX + rowId)
                .remove(GEO_COUNTRY_KEY_PREFIX + rowId)
                .remove(GEO_VALUE_KEY_PREFIX + rowId);
        if (overrides.isEmpty()) {
            editor.putBoolean(HAS_OVERRIDES_KEY, false);
        }
        editor.commit();

        // Remove the per-row callback immediately when the last override is cleared.
        if (overrides.isEmpty()) {
            uninstallFragmentRestoreHooks();
            if (loadDataHookHandle != null) {
                loadDataHookHandle.unhook();
                loadDataHookHandle = null;
            }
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
            Object adapter = getAdapter.invoke(holder);

            int position = -1;
            for (String methodName :
                    new String[]{"getBindingAdapterPosition", "getAbsoluteAdapterPosition",
                            "getAdapterPosition"}) {
                try {
                    Method getPosition = holder.getClass().getMethod(methodName);
                    position = ((Number) getPosition.invoke(holder)).intValue();
                    if (position >= 0) {
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }

            if (adapter != null) {
                if (position >= 0) {
                    Method notifyChanged =
                            adapter.getClass().getMethod("notifyItemChanged", int.class);
                    notifyChanged.invoke(adapter, position);
                } else {
                    // Fallback only when the row is temporarily missing a valid adapter position.
                    adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
                }
                return;
            }

            // Last-resort fallback: obtain the RecyclerView adapter from the attached view tree.
            Object itemViewObject = getField(holder, "itemView");
            if (itemViewObject instanceof View) {
                View current = (View) itemViewObject;
                android.view.ViewParent parent = current.getParent();
                Class<?> recyclerViewClass =
                        Class.forName("androidx.recyclerview.widget.RecyclerView");
                while (parent != null && !recyclerViewClass.isInstance(parent)) {
                    parent = parent instanceof View
                            ? ((View) parent).getParent() : null;
                }
                if (parent != null) {
                    Object recyclerAdapter =
                            recyclerViewClass.getMethod("getAdapter").invoke(parent);
                    if (recyclerAdapter != null) {
                        recyclerAdapter.getClass()
                                .getMethod("notifyDataSetChanged")
                                .invoke(recyclerAdapter);
                        return;
                    }
                }
            }
            Log.w(TAG, "No adapter available to refresh edited call-log row");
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
