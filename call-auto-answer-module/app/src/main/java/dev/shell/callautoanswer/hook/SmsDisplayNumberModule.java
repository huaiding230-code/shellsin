package dev.shell.callautoanswer.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.DigitsKeyListener;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Local-only display-number editor for LineageOS Messaging.
 *
 * Only conversation-list and conversation-title TextViews are changed.
 * Participant data, the SMS/MMS provider database and send destinations remain untouched.
 */
public final class SmsDisplayNumberModule extends XposedModule {
    private static final String TAG = "SmsDisplayNumber";
    private static final String TARGET_PACKAGE = "com.android.messaging";
    private static final String LIST_ITEM_VIEW =
            "com.android.messaging.ui.conversationlist.ConversationListItemView";
    private static final String CONVERSATION_FRAGMENT =
            "com.android.messaging.ui.conversation.ConversationFragment";
    private static final String PREFERENCES_NAME = "sms_display_number_overrides";
    private static final String KEY_PREFIX = "conversation_";
    private static final int MENU_EDIT_DISPLAY_NUMBER = 0x06A1B002;

    private final Map<String, String> overrides = new ConcurrentHashMap<>();
    private volatile boolean overridesLoaded;
    private Method setConversationNameMethod;
    private Method updateActionBarMethod;
    private int conversationTitleId;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        ClassLoader loader = param.getClassLoader();
        try {
            installConversationListHook(loader);
        } catch (Throwable error) {
            Log.e(TAG, "Could not install conversation-list display hook", error);
        }
        try {
            installConversationTitleHook(loader);
        } catch (Throwable error) {
            Log.e(TAG, "Could not install conversation-title display hook", error);
        }
    }

    private void installConversationListHook(ClassLoader loader) throws Exception {
        Class<?> itemViewClass = Class.forName(LIST_ITEM_VIEW, false, loader);
        setConversationNameMethod = itemViewClass.getDeclaredMethod("setConversationName");
        setConversationNameMethod.setAccessible(true);

        hook(setConversationNameMethod)
                .setId("sms-display-number-list-title")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationListItem(chain.getThisObject());
                    return result;
                });
    }

    private void installConversationTitleHook(ClassLoader loader) throws Exception {
        Class<?> fragmentClass = Class.forName(CONVERSATION_FRAGMENT, false, loader);
        for (Method method : fragmentClass.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("updateActionBar".equals(method.getName())
                    && parameters.length == 1
                    && method.getReturnType() == void.class) {
                updateActionBarMethod = method;
                break;
            }
        }
        if (updateActionBarMethod == null) {
            throw new NoSuchMethodException(CONVERSATION_FRAGMENT + ".updateActionBar");
        }
        updateActionBarMethod.setAccessible(true);

        hook(updateActionBarMethod)
                .setId("sms-display-number-conversation-title")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationTitle(chain.getThisObject(), chain.getArg(0));
                    return result;
                });
    }

    private void applyConversationListItem(Object itemView) {
        try {
            Object data = getField(itemView, "mData");
            String conversationId = asString(invokeNoArgs(data, "getConversationId"));
            boolean isGroup = Boolean.TRUE.equals(invokeNoArgs(data, "getIsGroup"));
            String realNumber = normalizeInitialNumber(
                    asString(invokeNoArgs(data, "getOtherParticipantNormalizedDestination")));
            Object titleObject = getField(itemView, "mConversationNameView");
            if (!(titleObject instanceof TextView)) {
                return;
            }

            TextView title = (TextView) titleObject;
            if (TextUtils.isEmpty(conversationId) || isGroup || !isSupportedNumber(realNumber)) {
                title.setOnLongClickListener(null);
                title.setLongClickable(false);
                return;
            }

            ensureOverridesLoaded(title.getContext());
            String override = overrides.get(conversationId);
            if (override != null) {
                title.setText(formatNumber(override));
            }

            // Long-pressing the number title is separate from the app's row long-press,
            // which remains available for its normal conversation-selection behavior.
            title.setLongClickable(true);
            title.setOnLongClickListener(view -> {
                showEditMenu(view, () -> showEditor(
                        view.getContext(),
                        conversationId,
                        realNumber,
                        () -> refreshConversationListItem(itemView)));
                return true;
            });
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation-list display override", error);
        }
    }

    private void applyConversationTitle(Object fragment, Object actionBar) {
        try {
            Object customView = actionBar.getClass().getMethod("getCustomView").invoke(actionBar);
            if (!(customView instanceof View)) {
                return;
            }

            View root = (View) customView;
            if (conversationTitleId == 0) {
                conversationTitleId = root.getResources().getIdentifier(
                        "conversation_title", "id", TARGET_PACKAGE);
            }
            if (conversationTitleId == 0) {
                return;
            }

            View titleObject = root.findViewById(conversationTitleId);
            if (!(titleObject instanceof TextView)) {
                return;
            }

            String conversationId = asString(getField(fragment, "mConversationId"));
            Object binding = getField(fragment, "mBinding");
            Object data = invokeNoArgs(binding, "getData");
            String realNumber = normalizeInitialNumber(
                    asString(invokeNoArgs(data, "getParticipantPhoneNumber")));
            TextView title = (TextView) titleObject;

            if (TextUtils.isEmpty(conversationId) || !isSupportedNumber(realNumber)) {
                title.setOnLongClickListener(null);
                title.setLongClickable(false);
                return;
            }

            ensureOverridesLoaded(title.getContext());
            String override = overrides.get(conversationId);
            if (override != null) {
                setConversationTitle(fragment, title, formatNumber(override));
            }

            title.setLongClickable(true);
            title.setOnLongClickListener(view -> {
                showEditMenu(view, () -> showEditor(
                        view.getContext(),
                        conversationId,
                        realNumber,
                        () -> refreshConversationTitle(fragment, actionBar)));
                return true;
            });
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation-title display override", error);
        }
    }

    private void showEditMenu(View anchor, Runnable editAction) {
        PopupMenu popup = new PopupMenu(anchor.getContext(), anchor);
        Menu menu = popup.getMenu();
        menu.add(Menu.NONE, MENU_EDIT_DISPLAY_NUMBER, Menu.NONE, "修改显示号码")
                .setOnMenuItemClickListener((MenuItem item) -> {
                    editAction.run();
                    return true;
                });
        popup.show();
    }

    private void showEditor(
            Context context, String conversationId, String realNumber, Runnable refreshDisplay) {
        ensureOverridesLoaded(context);
        String savedOverride = overrides.get(conversationId);

        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(11)});
        input.setHint("输入连续的11位数字");
        input.setText(savedOverride == null ? realNumber : savedOverride);
        input.setSelection(input.length());

        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle("修改短信显示号码")
                .setMessage("仅修改本机短信会话中的号码显示，不修改短信记录和实际发送号码。")
                .setView(input)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);

        if (savedOverride != null) {
            builder.setNeutralButton("恢复原号码", (dialog, which) -> {
                clearOverride(context, conversationId);
                refreshDisplay.run();
            });
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    String value = input.getText().toString();
                    if (!isContinuousElevenDigits(value)) {
                        input.setError("请输入连续的11位数字，不要添加空格或符号");
                        return;
                    }

                    saveOverride(context, conversationId, value);
                    refreshDisplay.run();
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private void refreshConversationListItem(Object itemView) {
        try {
            if (setConversationNameMethod != null) {
                setConversationNameMethod.invoke(itemView);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not refresh SMS conversation-list title", error);
        }
    }

    private void refreshConversationTitle(Object fragment, Object actionBar) {
        try {
            if (updateActionBarMethod != null) {
                updateActionBarMethod.invoke(fragment, actionBar);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not refresh SMS conversation title", error);
        }
    }

    private static void setConversationTitle(Object fragment, TextView title, String displayNumber)
            throws Exception {
        title.setText(displayNumber);
        title.setContentDescription(displayNumber);
        Object activity = invokeNoArgs(fragment, "getActivity");
        if (activity instanceof Activity) {
            ((Activity) activity).setTitle(displayNumber);
        }
    }

    private void saveOverride(Context context, String conversationId, String number) {
        overrides.put(conversationId, number);
        getPreferences(context).edit()
                .putString(KEY_PREFIX + conversationId, number)
                .apply();
    }

    private void clearOverride(Context context, String conversationId) {
        overrides.remove(conversationId);
        getPreferences(context).edit()
                .remove(KEY_PREFIX + conversationId)
                .apply();
    }

    private void ensureOverridesLoaded(Context context) {
        if (overridesLoaded) {
            return;
        }
        synchronized (this) {
            if (overridesLoaded) {
                return;
            }
            Map<String, ?> stored = getPreferences(context).getAll();
            for (Map.Entry<String, ?> entry : stored.entrySet()) {
                if (!entry.getKey().startsWith(KEY_PREFIX) || !(entry.getValue() instanceof String)) {
                    continue;
                }
                String conversationId = entry.getKey().substring(KEY_PREFIX.length());
                String number = (String) entry.getValue();
                if (!TextUtils.isEmpty(conversationId) && isContinuousElevenDigits(number)) {
                    overrides.put(conversationId, number);
                }
            }
            overridesLoaded = true;
        }
    }

    private static SharedPreferences getPreferences(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static Object invokeNoArgs(Object target, String methodName) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("Null target for " + methodName);
        }
        Method method = target.getClass().getMethod(methodName);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object getField(Object target, String name) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("Null target for field " + name);
        }
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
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

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static String normalizeInitialNumber(String value) {
        if (TextUtils.isEmpty(value)) {
            return "";
        }

        StringBuilder digits = new StringBuilder(16);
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

    private static String formatNumber(String number) {
        if (!isContinuousElevenDigits(number)) {
            return number;
        }
        return number.substring(0, 3)
                + " "
                + number.substring(3, 7)
                + " "
                + number.substring(7, 11);
    }

    private static boolean isSupportedNumber(String value) {
        return isContinuousElevenDigits(value);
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
}
