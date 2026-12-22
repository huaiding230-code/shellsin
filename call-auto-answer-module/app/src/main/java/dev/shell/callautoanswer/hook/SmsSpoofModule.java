package dev.shell.callautoanswer.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Local-only SMS record presentation spoofing for LineageOS Messaging.
 *
 * Message body, message time and sender/conversation number are overridden only in views.
 * This module never writes to Messaging's database, Telephony Provider or send pipeline.
 */
public final class SmsSpoofModule extends XposedModule {
    private static final String TAG = "SmsSpoof";
    private static final String TARGET_PACKAGE = "com.android.messaging";
    private static final String CONVERSATION_FRAGMENT =
            "com.android.messaging.ui.conversation.ConversationFragment";
    private static final String MESSAGE_VIEW =
            "com.android.messaging.ui.conversation.ConversationMessageView";
    private static final String CONVERSATION_LIST_ITEM =
            "com.android.messaging.ui.conversationlist.ConversationListItemView";

    private static final String PREFERENCES_NAME = "sms_spoof_display_overrides";
    private static final String BODY_PREFIX = "message_body_";
    private static final String TIME_PREFIX = "message_time_";
    private static final String SENDER_PREFIX = "message_sender_";
    private static final String CONVERSATION_NUMBER_PREFIX = "conversation_number_";
    private static final int MENU_SPOOF_MESSAGE = 0x06A1B003;

    private final Map<String, String> bodyOverrides = new ConcurrentHashMap<>();
    private final Map<String, Long> timeOverrides = new ConcurrentHashMap<>();
    private final Map<String, String> senderNumberOverrides = new ConcurrentHashMap<>();
    private final Map<String, String> conversationNumberOverrides = new ConcurrentHashMap<>();
    private final Set<Class<?>> hookedActionModeCallbacks = ConcurrentHashMap.newKeySet();
    // Conversation-list rows show only the latest message; retain that row's message ID
    // so setSnippet() can reapply the matching local override after layout changes.
    private final Map<Object, String> listItemMessageIds =
            Collections.synchronizedMap(new WeakHashMap<>());
    private volatile boolean overridesLoaded;

    private Class<?> conversationFragmentClass;
    private Class<?> messageViewClass;
    private Class<?> conversationListItemClass;
    private int conversationTitleId;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        ClassLoader loader = param.getClassLoader();
        try {
            messageViewClass = Class.forName(MESSAGE_VIEW, false, loader);
            installMessageBindHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not install SMS message-view hook", error);
        }

        try {
            conversationListItemClass = Class.forName(CONVERSATION_LIST_ITEM, false, loader);
            installConversationListHook();
        } catch (Throwable error) {
            Log.e(TAG, "Could not install SMS conversation-list hook", error);
        }

        try {
            conversationFragmentClass = Class.forName(CONVERSATION_FRAGMENT, false, loader);
            installConversationFragmentHooks();
        } catch (Throwable error) {
            Log.e(TAG, "Could not install SMS conversation-fragment hooks", error);
        }
    }

    private void installMessageBindHook() throws Exception {
        Method bind = messageViewClass.getDeclaredMethod(
                "bind", android.database.Cursor.class, boolean.class, String.class);
        bind.setAccessible(true);

        hook(bind)
                .setId("sms-spoof-message-bind")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyMessageOverrides(chain.getThisObject());
                    return result;
                });
    }

    private void installConversationListHook() throws Exception {
        Method setConversationName =
                conversationListItemClass.getDeclaredMethod("setConversationName");
        setConversationName.setAccessible(true);

        hook(setConversationName)
                .setId("sms-spoof-conversation-list-number")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationListNumber(chain.getThisObject());
                    return result;
                });

        Class<?> hostInterfaceClass = Class.forName(
                CONVERSATION_LIST_ITEM + "$HostInterface",
                false,
                conversationListItemClass.getClassLoader());
        Method bind = conversationListItemClass.getDeclaredMethod(
                "bind", android.database.Cursor.class, hostInterfaceClass);
        bind.setAccessible(true);
        hook(bind)
                .setId("sms-spoof-conversation-list-bind")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationListItem(
                            chain.getThisObject(),
                            (android.database.Cursor) chain.getArg(0));
                    return result;
                });

        Method setSnippet = conversationListItemClass.getDeclaredMethod("setSnippet");
        setSnippet.setAccessible(true);
        hook(setSnippet)
                .setId("sms-spoof-conversation-list-snippet")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationListSnippet(chain.getThisObject());
                    return result;
                });
    }

    private void installConversationFragmentHooks() throws Exception {
        Method onCreate =
                conversationFragmentClass.getDeclaredMethod("onCreate", android.os.Bundle.class);
        onCreate.setAccessible(true);

        hook(onCreate)
                .setId("sms-spoof-action-mode-entry")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    installMessageActionModeItem(chain.getThisObject());
                    return result;
                });

        Method updateActionBar = null;
        for (Method method : conversationFragmentClass.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if ("updateActionBar".equals(method.getName())
                    && method.getReturnType() == void.class
                    && parameters.length == 1) {
                updateActionBar = method;
                break;
            }
        }
        if (updateActionBar == null) {
            throw new NoSuchMethodException(CONVERSATION_FRAGMENT + ".updateActionBar");
        }
        updateActionBar.setAccessible(true);

        hook(updateActionBar)
                .setId("sms-spoof-conversation-title-number")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    applyConversationTitleNumber(chain.getThisObject(), chain.getArg(0));
                    return result;
                });
    }

    private void installMessageActionModeItem(Object fragment) {
        try {
            Object callback = getField(fragment, "mMessageActionModeCallback");
            Class<?> callbackClass = callback.getClass();
            if (!hookedActionModeCallbacks.add(callbackClass)) {
                return;
            }

            Method onCreate = callbackClass.getDeclaredMethod(
                    "onCreateActionMode", ActionMode.class, Menu.class);
            onCreate.setAccessible(true);
            hook(onCreate)
                    .setId("sms-spoof-message-action-item")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (Boolean.TRUE.equals(result)) {
                            Object owner = getEnclosingFragment(chain.getThisObject());
                            addSpoofMenuItem(owner, (Menu) chain.getArg(1));
                        }
                        return result;
                    });
        } catch (Throwable error) {
            Log.w(TAG, "Could not add SMS spoof action to message menu", error);
        }
    }

    private static Object getEnclosingFragment(Object callback) throws Exception {
        Field field = findField(callback.getClass(), "this$0");
        field.setAccessible(true);
        return field.get(callback);
    }

    private void addSpoofMenuItem(Object fragment, Menu menu) {
        MenuItem item = menu.add(Menu.NONE, MENU_SPOOF_MESSAGE, Menu.NONE, "伪装短信");
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        item.setOnMenuItemClickListener(clicked -> {
            openEditor(fragment);
            return true;
        });
    }

    private void openEditor(Object fragment) {
        try {
            Object selectedMessageView = getField(fragment, "mSelectedMessage");
            if (selectedMessageView == null) {
                return;
            }

            Object messageData = invokeNoArgs(selectedMessageView, "getData");
            String messageId = asString(invokeNoArgs(messageData, "getMessageId"));
            String conversationId = asString(invokeNoArgs(messageData, "getConversationId"));
            if (TextUtils.isEmpty(messageId) || TextUtils.isEmpty(conversationId)) {
                return;
            }

            Object binding = getField(fragment, "mBinding");
            Object conversationData = invokeNoArgs(binding, "getData");
            boolean oneOnOne = Boolean.TRUE.equals(getField(selectedMessageView, "mOneOnOne"));

            String body = asString(invokeNoArgs(messageData, "getText"));
            if (body == null) {
                body = "";
            }

            String currentNumber;
            String numberKey;
            if (oneOnOne) {
                currentNumber = asString(
                        invokeNoArgs(conversationData, "getParticipantPhoneNumber"));
                numberKey = CONVERSATION_NUMBER_PREFIX + conversationId;
            } else {
                currentNumber = asString(
                        invokeNoArgs(messageData, "getSenderNormalizedDestination"));
                numberKey = SENDER_PREFIX + messageId;
            }

            ensureOverridesLoaded(fragmentContext(fragment));
            String savedNumber = getPreferences(fragmentContext(fragment))
                    .getString(numberKey, null);
            if (savedNumber != null) {
                currentNumber = savedNumber;
            }

            Long savedTime = timeOverrides.get(messageId);
            // The Messaging bubble displays getFormattedReceivedTimeStamp(), so use
            // that exact timestamp as the editor's initial displayed time.
            long originalTime = ((Number) invokeNoArgs(messageData, "getReceivedTimeStamp"))
                    .longValue();
            long currentTime = savedTime == null ? originalTime : savedTime;

            showEditor(
                    fragment,
                    messageId,
                    conversationId,
                    oneOnOne,
                    bodyOverrides.containsKey(messageId) ? bodyOverrides.get(messageId) : body,
                    currentNumber == null ? "" : currentNumber,
                    currentTime);
        } catch (Throwable error) {
            Log.e(TAG, "Could not open SMS spoof editor", error);
        }
    }

    private void showEditor(
            Object fragment,
            String messageId,
            String conversationId,
            boolean oneOnOne,
            String initialBody,
            String initialNumber,
            long initialTime) throws Exception {
        Activity activity = (Activity) invokeNoArgs(fragment, "getActivity");
        if (activity == null || activity.isFinishing()) {
            return;
        }

        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int horizontal = dp(activity, 22);
        int vertical = dp(activity, 8);
        form.setPadding(horizontal, vertical, horizontal, vertical);

        EditText bodyInput = new EditText(activity);
        bodyInput.setHint("短信内容");
        bodyInput.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bodyInput.setMinLines(3);
        bodyInput.setMaxLines(6);
        bodyInput.setText(initialBody);
        addField(form, activity, "短信内容", bodyInput);

        EditText numberInput = new EditText(activity);
        numberInput.setHint("手机号或发送方号码");
        numberInput.setSingleLine(true);
        numberInput.setInputType(InputType.TYPE_CLASS_PHONE);
        numberInput.setText(initialNumber);
        addField(form, activity, oneOnOne ? "会话号码" : "该条短信的发送方号码", numberInput);

        EditText timeInput = new EditText(activity);
        timeInput.setHint("yyyy-MM-dd HH:mm:ss");
        timeInput.setSingleLine(true);
        timeInput.setInputType(InputType.TYPE_CLASS_DATETIME);
        timeInput.setText(formatEditableTime(initialTime));
        addField(form, activity, "发送时间", timeInput);

        ScrollView scrollView = new ScrollView(activity);
        scrollView.addView(form);

        SharedPreferences preferences = getPreferences(activity);
        String numberKey = (oneOnOne ? CONVERSATION_NUMBER_PREFIX : SENDER_PREFIX)
                + (oneOnOne ? conversationId : messageId);
        boolean hasExistingOverride = bodyOverrides.containsKey(messageId)
                || timeOverrides.containsKey(messageId)
                || preferences.contains(numberKey);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("短信伪装")
                .setMessage("只修改本机短信界面的显示，不写入短信数据库，也不改变实际发送号码。")
                .setView(scrollView)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);

        if (hasExistingOverride) {
            builder.setNeutralButton("恢复原始短信", (dialog, which) -> {
                clearMessageOverride(activity, messageId, conversationId, oneOnOne);
                refreshConversation(fragment);
            });
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    String timeText = timeInput.getText().toString().trim();
                    Long timestamp = parseEditableTime(timeText);
                    if (timestamp == null) {
                        timeInput.setError("时间格式应为 yyyy-MM-dd HH:mm:ss");
                        return;
                    }

                    saveMessageOverride(
                            activity,
                            messageId,
                            conversationId,
                            oneOnOne,
                            bodyInput.getText().toString(),
                            numberInput.getText().toString().trim(),
                            timestamp);
                    refreshConversation(fragment);
                    dialog.dismiss();
                }));
        dialog.show();

        Object host = getField(fragment, "mHost");
        if (host != null) {
            invokeNoArgs(host, "dismissActionMode");
        }
    }

    private void applyMessageOverrides(Object messageView) {
        try {
            Object data = getField(messageView, "mData");
            String messageId = asString(invokeNoArgs(data, "getMessageId"));
            String conversationId = asString(invokeNoArgs(data, "getConversationId"));
            if (TextUtils.isEmpty(messageId) || TextUtils.isEmpty(conversationId)) {
                return;
            }

            Context context = ((View) messageView).getContext();
            ensureOverridesLoaded(context);

            String body = bodyOverrides.get(messageId);
            if (body != null) {
                TextView textView = (TextView) getField(messageView, "mMessageTextView");
                textView.setText(body);
                textView.setVisibility(TextUtils.isEmpty(body) ? View.GONE : View.VISIBLE);
                setField(messageView, "mMessageTextHasLinks", false);
                setField(messageView, "mMessageHasYouTubeLink", false);
                try {
                    Class<?> linkify = Class.forName(
                            "com.android.messaging.util.LinkifyHelper",
                            false,
                            messageView.getClass().getClassLoader());
                    Method addLinks = linkify.getDeclaredMethod("addLinks", TextView.class);
                    Object linked = addLinks.invoke(null, textView);
                    setField(messageView, "mMessageTextHasLinks", Boolean.TRUE.equals(linked));
                } catch (Throwable ignored) {
                }

                // A formerly empty SMS can become visible, and clearing its body must not
                // leave an empty bubble unless it still contains status/time metadata.
                View textAndInfo = (View) getField(messageView, "mMessageTextAndInfoView");
                View status = (View) getField(messageView, "mStatusTextView");
                View subject = (View) getField(messageView, "mSubjectView");
                View title = (View) getField(messageView, "mMessageTitleLayout");
                boolean visible = !TextUtils.isEmpty(body)
                        || status.getVisibility() == View.VISIBLE
                        || subject.getVisibility() == View.VISIBLE
                        || title.getVisibility() == View.VISIBLE;
                textAndInfo.setVisibility(visible ? View.VISIBLE : View.GONE);

                Method updateDescription = messageView.getClass()
                        .getDeclaredMethod("updateContentDescription");
                updateDescription.setAccessible(true);
                updateDescription.invoke(messageView);
                ((View) messageView).requestLayout();
            }

            Long timestamp = timeOverrides.get(messageId);
            if (timestamp != null) {
                TextView statusView = (TextView) getField(messageView, "mStatusTextView");
                statusView.setText(formatNativeTime(messageView, timestamp));
                statusView.setVisibility(View.VISIBLE);
                Object metadata = getField(messageView, "mMessageMetadataView");
                if (metadata instanceof View) {
                    ((View) metadata).setVisibility(View.VISIBLE);
                }
                Object textAndInfo = getField(messageView, "mMessageTextAndInfoView");
                if (textAndInfo instanceof View) {
                    ((View) textAndInfo).setVisibility(View.VISIBLE);
                }
            }

            String senderNumber = senderNumberOverrides.get(messageId);
            if (senderNumber != null && !senderNumber.isEmpty()) {
                TextView senderView = (TextView) getField(messageView, "mSenderNameTextView");
                senderView.setText(senderNumber);
                senderView.setVisibility(View.VISIBLE);
                Object metadata = getField(messageView, "mMessageMetadataView");
                if (metadata instanceof View) {
                    ((View) metadata).setVisibility(View.VISIBLE);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS display override", error);
        }
    }

    private void applyConversationListItem(Object itemView, android.database.Cursor cursor) {
        try {
            int messageIdColumn = cursor.getColumnIndex("message_id");
            String messageId = messageIdColumn >= 0 ? cursor.getString(messageIdColumn) : null;
            if (TextUtils.isEmpty(messageId)) {
                listItemMessageIds.remove(itemView);
            } else {
                listItemMessageIds.put(itemView, messageId);
            }

            applyConversationListNumber(itemView);
            if (!TextUtils.isEmpty(messageId)) {
                applyConversationListSnippet(itemView);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation-list item override", error);
        }
    }

    private void applyConversationListSnippet(Object itemView) {
        try {
            String messageId = listItemMessageIds.get(itemView);
            if (TextUtils.isEmpty(messageId)) {
                return;
            }

            Context context = ((View) itemView).getContext();
            ensureOverridesLoaded(context);
            Object data = getField(itemView, "mData");

            // A visible draft takes precedence over the last sent/received SMS preview.
            boolean showDraft = Boolean.TRUE.equals(invokeNoArgs(data, "getShowDraft"));
            if (!showDraft) {
                String body = bodyOverrides.get(messageId);
                if (body != null) {
                    TextView snippet = (TextView) getField(itemView, "mSnippetTextView");
                    snippet.setText(body);
                    boolean isRead = Boolean.TRUE.equals(invokeNoArgs(data, "getIsRead"));
                    snippet.setMaxLines(TextUtils.isEmpty(body) ? 0 : (isRead ? 1 : 3));
                }
            }

            Long timestamp = timeOverrides.get(messageId);
            if (timestamp != null) {
                TextView timestampView = (TextView) getField(itemView, "mTimestampTextView");
                timestampView.setText(formatConversationListTime(itemView, timestamp));
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation-list preview override", error);
        }
    }

    private void applyConversationListNumber(Object itemView) {
        try {
            Object data = getField(itemView, "mData");
            String conversationId = asString(invokeNoArgs(data, "getConversationId"));
            if (TextUtils.isEmpty(conversationId)) {
                return;
            }

            Context context = ((View) itemView).getContext();
            ensureOverridesLoaded(context);
            String number = conversationNumberOverrides.get(conversationId);
            if (number == null) {
                return;
            }

            TextView title = (TextView) getField(itemView, "mConversationNameView");
            title.setText(number);
            title.setContentDescription(number);
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation-list number", error);
        }
    }

    private void applyConversationTitleNumber(Object fragment, Object actionBar) {
        try {
            String conversationId = asString(getField(fragment, "mConversationId"));
            if (TextUtils.isEmpty(conversationId)) {
                return;
            }

            Context context = fragmentContext(fragment);
            ensureOverridesLoaded(context);
            String number = conversationNumberOverrides.get(conversationId);
            if (number == null) {
                return;
            }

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
            if (titleObject instanceof TextView) {
                ((TextView) titleObject).setText(number);
                ((TextView) titleObject).setContentDescription(number);
                Activity activity = (Activity) invokeNoArgs(fragment, "getActivity");
                if (activity != null) {
                    activity.setTitle(number);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not apply SMS conversation title number", error);
        }
    }

    private void saveMessageOverride(
            Context context,
            String messageId,
            String conversationId,
            boolean oneOnOne,
            String body,
            String number,
            long timestamp) {
        SharedPreferences.Editor editor = getPreferences(context).edit()
                .putString(BODY_PREFIX + messageId, body)
                .putLong(TIME_PREFIX + messageId, timestamp);

        bodyOverrides.put(messageId, body);
        timeOverrides.put(messageId, timestamp);

        if (oneOnOne) {
            if (number.isEmpty()) {
                editor.remove(CONVERSATION_NUMBER_PREFIX + conversationId);
                conversationNumberOverrides.remove(conversationId);
            } else {
                editor.putString(CONVERSATION_NUMBER_PREFIX + conversationId, number);
                conversationNumberOverrides.put(conversationId, number);
            }
        } else {
            if (number.isEmpty()) {
                editor.remove(SENDER_PREFIX + messageId);
                senderNumberOverrides.remove(messageId);
            } else {
                editor.putString(SENDER_PREFIX + messageId, number);
                senderNumberOverrides.put(messageId, number);
            }
        }
        editor.apply();
    }

    private void clearMessageOverride(
            Context context, String messageId, String conversationId, boolean oneOnOne) {
        SharedPreferences.Editor editor = getPreferences(context).edit()
                .remove(BODY_PREFIX + messageId)
                .remove(TIME_PREFIX + messageId);
        bodyOverrides.remove(messageId);
        timeOverrides.remove(messageId);

        if (oneOnOne) {
            editor.remove(CONVERSATION_NUMBER_PREFIX + conversationId);
            conversationNumberOverrides.remove(conversationId);
        } else {
            editor.remove(SENDER_PREFIX + messageId);
            senderNumberOverrides.remove(messageId);
        }
        editor.apply();
    }

    private void refreshConversation(Object fragment) {
        try {
            Object adapter = getField(fragment, "mAdapter");
            if (adapter != null) {
                adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
            }
            Object host = getField(fragment, "mHost");
            if (host != null) {
                Method invalidate = host.getClass().getMethod("invalidateActionBar");
                invalidate.invoke(host);
            }

            // The conversation list can remain bound while this fragment is open.
            // Notify its loader after saving so the list row is rebound and the same
            // message-ID-based body/time overrides are applied to its preview.
            String conversationId = asString(getField(fragment, "mConversationId"));
            if (!TextUtils.isEmpty(conversationId)) {
                Class<?> provider = Class.forName(
                        "com.android.messaging.datamodel.MessagingContentProvider",
                        false,
                        fragment.getClass().getClassLoader());
                Method notifyMessagesChanged = provider.getDeclaredMethod(
                        "notifyMessagesChanged", String.class);
                notifyMessagesChanged.setAccessible(true);
                notifyMessagesChanged.invoke(null, conversationId);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not refresh SMS spoofed views", error);
        }
    }

    private void ensureOverridesLoaded(Context context) {
        if (overridesLoaded) {
            return;
        }
        synchronized (this) {
            if (overridesLoaded) {
                return;
            }
            for (Map.Entry<String, ?> entry : getPreferences(context).getAll().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (key.startsWith(BODY_PREFIX) && value instanceof String) {
                    bodyOverrides.put(key.substring(BODY_PREFIX.length()), (String) value);
                } else if (key.startsWith(TIME_PREFIX) && value instanceof Long) {
                    timeOverrides.put(key.substring(TIME_PREFIX.length()), (Long) value);
                } else if (key.startsWith(SENDER_PREFIX) && value instanceof String) {
                    senderNumberOverrides.put(key.substring(SENDER_PREFIX.length()), (String) value);
                } else if (key.startsWith(CONVERSATION_NUMBER_PREFIX) && value instanceof String) {
                    conversationNumberOverrides.put(
                            key.substring(CONVERSATION_NUMBER_PREFIX.length()), (String) value);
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

    private static Context fragmentContext(Object fragment) throws Exception {
        Object activity = invokeNoArgs(fragment, "getActivity");
        return activity instanceof Context ? (Context) activity : null;
    }

    private static CharSequence formatNativeTime(Object messageView, long timestamp)
            throws Exception {
        Class<?> dates = Class.forName(
                "com.android.messaging.util.Dates",
                false,
                messageView.getClass().getClassLoader());
        Method method = dates.getDeclaredMethod("getMessageTimeString", long.class);
        return (CharSequence) method.invoke(null, timestamp);
    }

    private static CharSequence formatConversationListTime(Object itemView, long timestamp)
            throws Exception {
        Class<?> dates = Class.forName(
                "com.android.messaging.util.Dates",
                false,
                itemView.getClass().getClassLoader());
        Method method = dates.getDeclaredMethod("getConversationTimeString", long.class);
        return (CharSequence) method.invoke(null, timestamp);
    }

    private static String formatEditableTime(long timestamp) {
        if (timestamp <= 0) {
            timestamp = System.currentTimeMillis();
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date(timestamp));
    }

    private static Long parseEditableTime(String value) {
        SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
        format.setLenient(false);
        try {
            Date date = format.parse(value);
            return date == null ? null : date.getTime();
        } catch (ParseException error) {
            return null;
        }
    }

    private static void addField(
            LinearLayout form, Context context, String labelText, EditText input) {
        TextView label = new TextView(context);
        label.setText(labelText);
        form.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(context, 8);
        form.addView(input, params);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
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

    private static void setField(Object target, String name, Object value) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("Null target for field " + name);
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

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }
}
