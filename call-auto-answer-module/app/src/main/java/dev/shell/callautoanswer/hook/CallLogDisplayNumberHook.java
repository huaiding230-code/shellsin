package dev.shell.callautoanswer.hook;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.ContextMenu;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;

import dev.shell.callautoanswer.data.PhoneGeoDatabase;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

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
    private static final String CALL_LOG_ITEM_HELPER =
            "com.android.dialer.app.calllog.CallLogListItemHelper";
    private static final String PHONE_CALL_DETAILS =
            "com.android.dialer.calllogutils.PhoneCallDetails";

    private static final String PREFS_NAME = "call_log_display_number_overrides";
    private static final String PREF_KEY_PREFIX = "row_";
    private static final int MENU_EDIT_DISPLAY_NUMBER = 0x06A1B001;
    private static final int MENU_RESET_DISPLAY_NUMBER = 0x06A1B002;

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
            hook.installLoadDataHook();
            hook.installContextMenuHook();
            hook.installLongPressHook();
        } catch (Throwable error) {
            Log.e(TAG, "Failed to initialize call-log display-number feature", error);
        }
    }

    private void installLoadDataHook() throws Exception {
        Class<?> adapterClass = Class.forName(CALL_LOG_ADAPTER, false, appClassLoader);
        Method loadData =
                adapterClass.getDeclaredMethod("loadData", holderClass, long.class, detailsClass);
        loadData.setAccessible(true);

        module.hook(loadData)
                .setId("call-log-display-number-load-data")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!Boolean.TRUE.equals(result)) {
                        return result;
                    }

                    Object holder = chain.getArg(0);
                    long rowId = ((Number) chain.getArg(1)).longValue();
                    Object details = chain.getArg(2);
                    Context context = getHolderContext(holder);
                    if (context == null) {
                        return result;
                    }

                    String override = getOverride(context, rowId);
                    if (TextUtils.isEmpty(override)) {
                        return result;
                    }

                    try {
                        applyDisplayOverride(context, holder, details, override);

                        // The original loadData() already calculated this string using the
                        // real number. Re-run the existing formatter after changing only the
                        // display fields, on the same worker thread.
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

                        // displayNumber is the view-only value. number remains the original
                        // CallLog number used by call, copy, SMS and block/report actions.
                        setField(holder, "displayNumber", override);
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

                    Context context = getHolderContext(holder);
                    if (context != null && !TextUtils.isEmpty(getOverride(context, rowId))) {
                        menu.add(
                                        Menu.NONE,
                                        MENU_RESET_DISPLAY_NUMBER,
                                        Menu.NONE,
                                        "恢复原号码")
                                .setOnMenuItemClickListener(
                                        item -> {
                                            clearOverride(context, rowId);
                                            refreshRow(holder);
                                            return true;
                                        });
                    }
                    return result;
                });
    }

    private void installLongPressHook() throws Exception {
        Class<?> helperClass = Class.forName(CALL_LOG_ITEM_HELPER, false, appClassLoader);
        Method setPhoneCallDetails =
                helperClass.getDeclaredMethod("setPhoneCallDetails", holderClass, detailsClass);
        setPhoneCallDetails.setAccessible(true);

        module.hook(setPhoneCallDetails)
                .setId("call-log-display-number-long-press")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object holder = chain.getArg(0);
                    try {
                        Object phoneViews = getField(holder, "phoneCallDetailsViews");
                        Object nameView = getField(phoneViews, "nameView");
                        if (nameView instanceof View) {
                            ((View) nameView).setOnLongClickListener(
                                    view -> {
                                        showEditor(holder);
                                        return true;
                                    });
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "Could not attach number-editor gesture", error);
                    }
                    return result;
                });
    }

    private void showEditor(Object holder) {
        try {
            Context context = getHolderContext(holder);
            long rowId = getRowId(holder);
            if (context == null || rowId <= 0) {
                return;
            }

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
                                            saveOverride(context, rowId, value);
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
            Context context, Object holder, Object details, String override) throws Exception {
        String countryIso = (String) getField(details, "countryIso");

        String location = PhoneGeoDatabase.lookup(moduleApkPath, override);
        if (TextUtils.isEmpty(location)) {
            location = lookupWithDialerGeocoder(context, override, countryIso);
        }

        setField(details, "displayNumber", override);
        setField(details, "geocode", location);

        // When a custom display number is selected, show that number instead of a matched
        // contact name in this one call-log row. Contact data and the real number remain intact.
        setField(details, "namePrimary", null);
        setField(details, "nameAlternative", null);
        setField(holder, "displayNumber", override);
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

    private static void saveOverride(Context context, long rowId, String number) {
        getPreferences(context)
                .edit()
                .putString(PREF_KEY_PREFIX + rowId, number)
                .commit();
    }

    private static void clearOverride(Context context, long rowId) {
        getPreferences(context).edit().remove(PREF_KEY_PREFIX + rowId).commit();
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
