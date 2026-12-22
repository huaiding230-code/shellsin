package dev.shell.callautoanswer.hook;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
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
    private static final String GEO_NUMBER_KEY_PREFIX = "geo_number_row_";
    private static final String GEO_COUNTRY_KEY_PREFIX = "geo_country_row_";
    private static final String GEO_VALUE_KEY_PREFIX = "geo_value_row_";

    private final Map<Long, OverrideValue> overrides = new ConcurrentHashMap<>();
    private final Map<Long, GeoCacheValue> geoCache = new ConcurrentHashMap<>();
    private volatile boolean overridesLoaded;
    private XposedInterface.HookHandle loadDataHookHandle;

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
    private final ClassLoader appClassLoader;
    private final Class<?> holderClass;
    private final Class<?> detailsClass;

    private CallLogDisplayNumberHook(
            XposedModule module, ClassLoader appClassLoader,
            Class<?> holderClass, Class<?> detailsClass) {
        this.module = module;
        this.appClassLoader = appClassLoader;
        this.holderClass = holderClass;
        this.detailsClass = detailsClass;
    }

    public static void install(XposedModule module, ClassLoader loader) {
        try {
            Class<?> holder = Class.forName(CALL_LOG_VIEW_HOLDER, false, loader);
            Class<?> details = Class.forName(PHONE_CALL_DETAILS, false, loader);
            CallLogDisplayNumberHook hook =
                    new CallLogDisplayNumberHook(module, loader, holder, details);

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
                            // Keep Dialer's normal contact lookup on the real call-log number.
                            // The edited number is used only for display and its cached geo text.
                            originalNumber = getField(details, "number");
                            applyDisplayOverride(holder, details, override);

                            // Resolve the edited number only on a cache miss. Rebinding this row
                            // afterwards reads the stored result and does not invoke the geocoder.
                            String geoDescription =
                                    getCachedNativeGeoDescription(
                                            holder, details, rowId, override.number);
                            setField(details, "geocode", geoDescription);

                            // Rebuild the visible location/date using the edited number and the
                            // cached geo, then restore the real number for all call actions.
                            setField(details, "number", override.number);
                            updateNativeCallLocationAndDate(adapter, details);
                            postVisibleLocationUpdate(
                                    holder, adapter, details, rowId, override.number);
                        } catch (Throwable error) {
                            Log.e(TAG, "Could not refresh edited call-log geo", error);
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
            return getCachedGeoDescription(context, rowId, number, countryIso);
        } catch (Throwable error) {
            Log.w(TAG, "Could not read cached geo for edited call-log number", error);
            return null;
        }
    }

    private String getCachedGeoDescription(
            Context context, long rowId, String number, String countryIso) {
        String normalizedCountry = countryIso == null ? "" : countryIso;
        GeoCacheValue cached = geoCache.get(rowId);
        if (cached != null && cached.matches(number, normalizedCountry)) {
            return TextUtils.isEmpty(cached.description) ? null : cached.description;
        }

        // Binding is cache-only. A miss never invokes the offline geocoder here.
        SharedPreferences preferences = getPreferences(context);
        String storedNumber = preferences.getString(GEO_NUMBER_KEY_PREFIX + rowId, null);
        String storedCountry = preferences.getString(GEO_COUNTRY_KEY_PREFIX + rowId, "");
        if (!number.equals(storedNumber) || !normalizedCountry.equals(storedCountry)) {
            return null;
        }

        String storedDescription =
                preferences.getString(GEO_VALUE_KEY_PREFIX + rowId, "");
        geoCache.put(
                rowId, new GeoCacheValue(number, normalizedCountry, storedDescription));
        return TextUtils.isEmpty(storedDescription) ? null : storedDescription;
    }

    private boolean hasCachedGeoValue(
            Context context, long rowId, String number, String countryIso) {
        String normalizedCountry = countryIso == null ? "" : countryIso;
        GeoCacheValue cached = geoCache.get(rowId);
        if (cached != null && cached.matches(number, normalizedCountry)) {
            return true;
        }
        SharedPreferences preferences = getPreferences(context);
        return number.equals(
                        preferences.getString(GEO_NUMBER_KEY_PREFIX + rowId, null))
                && normalizedCountry.equals(
                        preferences.getString(GEO_COUNTRY_KEY_PREFIX + rowId, ""));
    }

    private void lookupGeoAndCache(
            Context context, Object holder, long rowId, String number, String countryIso) {
        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            appContext = context;
        }
        final Context lookupContext = appContext;
        final String normalizedCountry = countryIso == null ? "" : countryIso;

        // This one-shot worker is started only by an explicit Save action.
        // The call-log bind path itself never performs a geo lookup.
        Thread worker = new Thread(() -> {
            final String description;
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
                                null, lookupContext, number, normalizedCountry);
                description = result == null ? "" : result.toString();
            } catch (Throwable error) {
                Log.w(TAG, "Could not query edited number geo", error);
                return;
            }

            OverrideValue current = overrides.get(rowId);
            if (current == null || !number.equals(current.number)) {
                return;
            }

            // Publish the complete number/country/geo tuple only after both the display
            // number update and this lookup have completed.
            synchronized (geoCache) {
                current = overrides.get(rowId);
                if (current == null || !number.equals(current.number)) {
                    return;
                }
                GeoCacheValue value =
                        new GeoCacheValue(number, normalizedCountry, description);
                geoCache.put(rowId, value);
                getPreferences(lookupContext).edit()
                        .putString(GEO_NUMBER_KEY_PREFIX + rowId, number)
                        .putString(GEO_COUNTRY_KEY_PREFIX + rowId, normalizedCountry)
                        .putString(GEO_VALUE_KEY_PREFIX + rowId, description)
                        .apply();
            }

            // Only after the complete tuple is cached do we rebind this row.
            Object itemViewObject;
            try {
                itemViewObject = getField(holder, "itemView");
            } catch (Throwable error) {
                Log.w(TAG, "Could not obtain call-log row after geo lookup", error);
                return;
            }
            if (itemViewObject instanceof View) {
                View itemView = (View) itemViewObject;
                itemView.post(() -> {
                    try {
                        if (getRowId(holder) == rowId) {
                            OverrideValue latest = overrides.get(rowId);
                            if (latest != null && number.equals(latest.number)) {
                                refreshRow(holder);
                            }
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "Could not bind completed call-log geo cache", error);
                    }
                });
            }
        }, "CallLogEditedNumberGeo");
        worker.setDaemon(true);
        worker.start();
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

                    overrides.put(rowId, new OverrideValue(number));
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
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(11)});
            input.setHint("输入连续的11位数字");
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
                            refreshRow(holder);
                        });
            }

            AlertDialog dialog = builder.create();
            dialog.setOnShowListener(ignored -> {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    String value = input.getText().toString();
                    if (!isContinuousElevenDigits(value)) {
                        input.setError("请输入连续的11位数字，不要添加空格或符号");
                        return;
                    }

                    saveOverride(context, holder, rowId, value);
                    dialog.dismiss();
                });
            });
            dialog.show();
        } catch (Throwable error) {
            Log.e(TAG, "Could not open display-number editor", error);
        }
    }

    private void applyDisplayOverride(
            Object holder, Object details, OverrideValue override) throws Exception {
        // The row's location text is rebuilt separately from the cached geo result.
        // Editing accepts 11 continuous digits; the call-log display uses Dialer's familiar
        // China mobile 3-4-4 presentation with two spaces.
        String displayNumber = formatMobileNumber(override.number);
        setField(details, "displayNumber", displayNumber);
        setField(details, "namePrimary", null);
        setField(details, "nameAlternative", null);
        setField(holder, "displayNumber", displayNumber);
        setField(holder, "nameOrNumber", displayNumber);
    }

    private static String formatMobileNumber(String number) {
        if (!isContinuousElevenDigits(number)) {
            return number;
        }
        return number.substring(0, 3)
                + " "
                + number.substring(3, 7)
                + " "
                + number.substring(7, 11);
    }

    private static boolean isContinuousElevenDigits(String value) {
        if (value == null || value.length() != 11) {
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
        StringBuilder digits = new StringBuilder(11);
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
        return isContinuousElevenDigits(result) ? result : "";
    }

    private void saveOverride(Context context, Object holder, long rowId, String number) {
        // Publish the chosen override so an older in-flight lookup cannot overwrite it.
        overrides.put(rowId, new OverrideValue(number));

        SharedPreferences preferences = getPreferences(context);
        preferences.edit()
                .putString(PREF_KEY_PREFIX + rowId, number)
                .putBoolean(HAS_OVERRIDES_KEY, true)
                .apply();

        try {
            installLoadDataHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not activate call-log display override", error);
        }

        String countryIso = "";
        try {
            Object value = getField(holder, "countryIso");
            countryIso = value == null ? "" : value.toString();
        } catch (Throwable error) {
            Log.w(TAG, "Could not read call-log country ISO", error);
        }

        // A matching cached tuple needs no second task.
        if (hasCachedGeoValue(context, rowId, number, countryIso)) {
            applyImmediateDisplay(holder, number);
            refreshRow(holder);
            return;
        }

        // Discard the previous tuple. Start the offline lookup first so it can run
        // concurrently with the immediate number TextView update below.
        geoCache.remove(rowId);
        preferences.edit()
                .remove(GEO_NUMBER_KEY_PREFIX + rowId)
                .remove(GEO_COUNTRY_KEY_PREFIX + rowId)
                .remove(GEO_VALUE_KEY_PREFIX + rowId)
                .apply();

        lookupGeoAndCache(context, holder, rowId, number, countryIso);
        applyImmediateDisplay(holder, number);
    }

    private void applyImmediateDisplay(Object holder, String number) {
        try {
            String displayNumber = formatMobileNumber(number);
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
