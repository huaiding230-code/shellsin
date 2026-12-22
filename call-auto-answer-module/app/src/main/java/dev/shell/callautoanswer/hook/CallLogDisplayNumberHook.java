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

    private final Map<Long, OverrideValue> overrides = new ConcurrentHashMap<>();
    private volatile boolean overridesLoaded;
    private XposedInterface.HookHandle loadDataHookHandle;

    private static final class OverrideValue {
        final String number;
        OverrideValue(String number) {
            this.number = number;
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
                    Object originalNumber = null;
                    Object result;
                    try {
                        // Let Dialer's own contact pipeline process the edited number.
                        // The holder's real number remains untouched for call/SMS actions.
                        originalNumber = getField(details, "number");
                        setField(details, "number", override.number);
                        result = chain.proceed();

                        if (Boolean.TRUE.equals(result)) {
                            try {
                                // Apply the edited number after native contact matching so
                                // stale contact names cannot suppress the edited number's geo.
                                applyDisplayOverride(holder, details, override);
                                // Resolve geo after native loadData: its cached contact result
                                // may have overwritten an earlier geo lookup for this row.
                                updateNativeGeoDescription(holder, details, override.number);
                                // Rebuild the row's native geo + date text before render()
                                // posts the completed result back to the main thread.
                                updateNativeCallLocationAndDate(adapter, details);
                            } catch (Throwable error) {
                                Log.e(TAG, "Could not refresh edited call-log geo", error);
                            }
                        }
                    } finally {
                        if (originalNumber != null) {
                            setField(details, "number", originalNumber);
                        }
                    }
                    return result;
                });
    }

    private void updateNativeGeoDescription(
            Object holder, Object details, String number) {
        try {
            Context context = getHolderContext(holder);
            if (context == null) {
                return;
            }
            String countryIso = (String) getField(details, "countryIso");
            Class<?> helperClass =
                    Class.forName(
                            "com.android.dialer.phonenumberutil.PhoneNumberHelper",
                            false,
                            appClassLoader);
            Method getGeoDescription =
                    helperClass.getDeclaredMethod(
                            "getGeoDescription", Context.class, String.class, String.class);
            Object geoDescription =
                    getGeoDescription.invoke(null, context, number, countryIso);
            // Clear the original number's geo when the edited number has no geo result.
            setField(details, "geocode", geoDescription);
        } catch (Throwable error) {
            Log.w(TAG, "Could not resolve geo for edited call-log number", error);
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
        // Keep the native geocode/date calculated while Dialer processed override.number.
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
        // Publish to the in-memory cache and update the visible row before disk or hook work.
        overrides.put(rowId, new OverrideValue(number));
        applyImmediateDisplay(holder, number);

        // apply() updates SharedPreferences memory immediately and writes to disk asynchronously.
        getPreferences(context)
                .edit()
                .putString(PREF_KEY_PREFIX + rowId, number)
                .putBoolean(HAS_OVERRIDES_KEY, true)
                .apply();

        try {
            installLoadDataHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not activate call-log display override", error);
        }

        // Rebind asynchronously so Dialer recalculates its own geo for the edited number.
        // The displayed 3-4-4 number has already been changed synchronously above.
        refreshRow(holder);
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
        SharedPreferences.Editor editor = preferences.edit()
                .remove(PREF_KEY_PREFIX + rowId);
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
