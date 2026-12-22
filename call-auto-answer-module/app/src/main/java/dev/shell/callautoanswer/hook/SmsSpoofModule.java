package dev.shell.callautoanswer.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Process;
import android.provider.Telephony;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

/**
 * One-shot SMS record editing for LineageOS Messaging.
 *
 * No polling, timers, services or persistent workers.
 * The main-list overflow hook exposes the SMS Spoof switch. Conversation lifecycle and
 * message action-mode hooks are installed only while that switch is enabled.
 * A save performs one targeted provider update and one Messaging database transaction.
 */
public final class SmsSpoofModule extends XposedModule {
    private static final String TAG = "SmsSpoof";
    private static final String TARGET_PACKAGE = "com.android.messaging";
    private static final String MAIN_LIST_ACTIVITY =
            "com.android.messaging.ui.conversationlist.ConversationListActivity";
    private static final String CONVERSATION_FRAGMENT =
            "com.android.messaging.ui.conversation.ConversationFragment";
    private static final int MENU_TOGGLE_SMS_SPOOF = 0x06A1B004;
    private static final int MENU_SPOOF_MESSAGE = 0x06A1B003;

    private static final String PREFERENCES_NAME = "sms_spoof_original_records";
    private static final String SPOOF_ENABLED = "sms_spoof_enabled";
    private static final String BACKUP_EXISTS = "backup_exists_";
    private static final String BACKUP_BODY = "backup_body_";
    private static final String BACKUP_ADDRESS = "backup_address_";
    private static final String BACKUP_DATE = "backup_date_";
    private static final String BACKUP_DATE_SENT = "backup_date_sent_";
    private static final String BACKUP_LOCAL_SENT = "backup_local_sent_";
    private static final String BACKUP_LOCAL_RECEIVED = "backup_local_received_";
    private static final String BACKUP_SENDER_ID = "backup_sender_id_";
    private static final String BACKUP_CONVERSATION_ID = "backup_conversation_id_";
    private static final String BACKUP_CONVERSATION_ADDRESS = "backup_conversation_address_";
    private static final String BACKUP_CONVERSATION_SENDER_ID = "backup_conversation_sender_id_";
    private static final String BACKUP_CONVERSATION_NAME = "backup_conversation_name_";
    private static final String BACKUP_CONVERSATION_DESTINATION =
            "backup_conversation_destination_";
    private static final String BACKUP_CONVERSATION_CONTACT_ID =
            "backup_conversation_contact_id_";
    private static final String BACKUP_CONVERSATION_LOOKUP_KEY =
            "backup_conversation_lookup_key_";

    private Object activeConversationFragment;
    private HookHandle mainMenuCreateHook;
    private HookHandle mainMenuSelectHook;
    private HookHandle conversationResumeHook;
    private HookHandle conversationPauseHook;
    private HookHandle actionModeCallbackHook;
    private boolean conversationLifecycleHooksInstalled;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }

        try {
            installMainMenuHooks(param.getClassLoader());
        } catch (Throwable error) {
            Log.e(TAG, "Could not install SMS Spoof overflow-menu hook", error);
        }
    }

    /**
     * This small hook remains available so the user can turn the feature back on.
     * The message/conversation hooks themselves remain absent while SMS Spoof is off.
     */
    private void installMainMenuHooks(ClassLoader loader) throws Exception {
        Class<?> activityClass = Class.forName(MAIN_LIST_ACTIVITY, false, loader);

        Method createMenu = activityClass.getDeclaredMethod(
                "onCreateOptionsMenu", Menu.class);
        createMenu.setAccessible(true);
        mainMenuCreateHook = hook(createMenu)
                .setId("sms-spoof-main-overflow-menu")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(result)) {
                        Activity activity = (Activity) chain.getThisObject();
                        boolean enabled = getPreferences(activity)
                                .getBoolean(SPOOF_ENABLED, false);
                        updateConversationHooks(enabled, activity.getClassLoader());
                        addSmsSpoofToggleItem((Menu) chain.getArg(0), enabled);
                    }
                    return result;
                });

        Method selectMenuItem = activityClass.getDeclaredMethod(
                "onOptionsItemSelected", MenuItem.class);
        selectMenuItem.setAccessible(true);
        mainMenuSelectHook = hook(selectMenuItem)
                .setId("sms-spoof-main-overflow-menu-select")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    MenuItem item = (MenuItem) chain.getArg(0);
                    if (item != null && item.getItemId() == MENU_TOGGLE_SMS_SPOOF) {
                        Activity activity = (Activity) chain.getThisObject();
                        SharedPreferences preferences = getPreferences(activity);
                        boolean enabled = !preferences.getBoolean(SPOOF_ENABLED, false);
                        preferences.edit().putBoolean(SPOOF_ENABLED, enabled).apply();
                        item.setChecked(enabled);
                        updateConversationHooks(enabled, activity.getClassLoader());
                        activity.invalidateOptionsMenu();
                        return true;
                    }
                    return chain.proceed();
                });
    }

    private void addSmsSpoofToggleItem(Menu menu, boolean enabled) {
        MenuItem item = menu.findItem(MENU_TOGGLE_SMS_SPOOF);
        if (item == null) {
            // Existing menu order: Archived (200), Blocked contacts (300), Settings (400).
            item = menu.add(Menu.NONE, MENU_TOGGLE_SMS_SPOOF, 350, "SMS Spoof");
        }
        item.setCheckable(true);
        item.setChecked(enabled);
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
    }

    /**
     * Register the conversation hooks only when the menu switch is enabled.
     * Turning the switch off removes the callback hook and both lifecycle hooks.
     */
    private synchronized void updateConversationHooks(boolean enabled, ClassLoader loader) {
        if (!enabled) {
            uninstallConversationHooks();
            return;
        }
        if (conversationLifecycleHooksInstalled) {
            return;
        }

        HookHandle resumeHandle = null;
        HookHandle pauseHandle = null;
        try {
            Class<?> fragmentClass = Class.forName(
                    CONVERSATION_FRAGMENT, false, loader);

            Method onResume = fragmentClass.getDeclaredMethod("onResume");
            onResume.setAccessible(true);
            resumeHandle = hook(onResume)
                    .setId("sms-spoof-conversation-resume")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        activateConversation(chain.getThisObject());
                        return result;
                    });

            Method onPause = fragmentClass.getDeclaredMethod("onPause");
            onPause.setAccessible(true);
            pauseHandle = hook(onPause)
                    .setId("sms-spoof-conversation-pause")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        deactivateConversation(chain.getThisObject());
                        return chain.proceed();
                    });

            conversationResumeHook = resumeHandle;
            conversationPauseHook = pauseHandle;
            conversationLifecycleHooksInstalled = true;
        } catch (Throwable error) {
            if (resumeHandle != null) {
                resumeHandle.unhook();
            }
            if (pauseHandle != null) {
                pauseHandle.unhook();
            }
            Log.e(TAG, "Could not enable SMS Spoof conversation hooks", error);
        }
    }

    private synchronized void uninstallConversationHooks() {
        activeConversationFragment = null;

        if (actionModeCallbackHook != null) {
            actionModeCallbackHook.unhook();
            actionModeCallbackHook = null;
        }
        if (conversationPauseHook != null) {
            conversationPauseHook.unhook();
            conversationPauseHook = null;
        }
        if (conversationResumeHook != null) {
            conversationResumeHook.unhook();
            conversationResumeHook = null;
        }
        conversationLifecycleHooksInstalled = false;
    }

    private synchronized void activateConversation(Object fragment) {
        activeConversationFragment = fragment;
        if (actionModeCallbackHook != null) {
            return;
        }

        try {
            Object callback = getField(fragment, "mMessageActionModeCallback");
            Class<?> callbackClass = callback.getClass();
            Method onCreate = callbackClass.getDeclaredMethod(
                    "onCreateActionMode", ActionMode.class, Menu.class);
            onCreate.setAccessible(true);

            actionModeCallbackHook = hook(onCreate)
                    .setId("sms-spoof-message-action-item")
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (Boolean.TRUE.equals(result)) {
                            Object owner = getEnclosingFragment(chain.getThisObject());
                            if (owner == activeConversationFragment) {
                                addSpoofMenuItem(owner, (Menu) chain.getArg(1));
                            }
                        }
                        return result;
                    });
        } catch (Throwable error) {
            activeConversationFragment = null;
            Log.w(TAG, "Could not add SMS spoof action to message menu", error);
        }
    }

    private synchronized void deactivateConversation(Object fragment) {
        if (activeConversationFragment != fragment) {
            return;
        }

        activeConversationFragment = null;
        HookHandle handle = actionModeCallbackHook;
        actionModeCallbackHook = null;
        if (handle != null) {
            handle.unhook();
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
            String smsUri = asString(invokeNoArgs(messageData, "getSmsMessageUri"));
            boolean isSms = Boolean.TRUE.equals(invokeNoArgs(messageData, "getIsSms"));
            if (TextUtils.isEmpty(messageId) || TextUtils.isEmpty(conversationId)
                    || TextUtils.isEmpty(smsUri) || !isSms) {
                Toast.makeText(fragmentContext(fragment),
                        "只支持已存储的 SMS 短信", Toast.LENGTH_SHORT).show();
                return;
            }

            Object binding = getField(fragment, "mBinding");
            Object conversationData = invokeNoArgs(binding, "getData");
            boolean oneOnOne = Boolean.TRUE.equals(getField(selectedMessageView, "mOneOnOne"));

            String number;
            if (oneOnOne) {
                number = asString(invokeNoArgs(conversationData, "getParticipantPhoneNumber"));
            } else {
                number = asString(
                        invokeNoArgs(messageData, "getSenderNormalizedDestination"));
            }

            String body = asString(invokeNoArgs(messageData, "getText"));
            long timestamp = ((Number) invokeNoArgs(
                    messageData, "getReceivedTimeStamp")).longValue();

            showEditor(fragment, messageId, conversationId, smsUri, oneOnOne,
                    body == null ? "" : body, number == null ? "" : number, timestamp);
        } catch (Throwable error) {
            Log.e(TAG, "Could not open SMS spoof editor", error);
        }
    }

    private void showEditor(
            Object fragment,
            String messageId,
            String conversationId,
            String smsUri,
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
        boolean hasBackup = preferences.getBoolean(BACKUP_EXISTS + messageId, false);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("短信伪装")
                .setMessage("保存后直接修改本机短信记录，不改变实际发送功能。")
                .setView(scrollView)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null);

        if (hasBackup) {
            builder.setNeutralButton("恢复原始短信", null);
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                Long timestamp = parseEditableTime(timeInput.getText().toString().trim());
                if (timestamp == null) {
                    timeInput.setError("时间格式应为 yyyy-MM-dd HH:mm:ss");
                    return;
                }
                String number = numberInput.getText().toString().trim();
                if (number.isEmpty()) {
                    numberInput.setError("号码不能为空");
                    return;
                }
                runOneShotWrite(activity, dialog, fragment, messageId, conversationId, smsUri,
                        oneOnOne, bodyInput.getText().toString(), number, timestamp, false);
            });

            if (hasBackup) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view ->
                        runOneShotWrite(activity, dialog, fragment, messageId, conversationId,
                                smsUri, oneOnOne, null, null, 0L, true));
            }
        });
        dialog.show();

        Object host = getField(fragment, "mHost");
        if (host != null) {
            invokeNoArgs(host, "dismissActionMode");
        }
    }

    /**
     * A single low-priority worker is created only after the user taps Save/Restore.
     * It exits immediately after the two database writes; there is no idle worker.
     */
    private void runOneShotWrite(
            Activity activity,
            AlertDialog dialog,
            Object fragment,
            String messageId,
            String conversationId,
            String smsUri,
            boolean oneOnOne,
            String body,
            String number,
            long timestamp,
            boolean restore) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        if (restore && dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
        }

        Thread worker = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                ClassLoader loader = fragment.getClass().getClassLoader();
                if (restore) {
                    restoreOriginalRecord(activity, messageId, conversationId, smsUri,
                            oneOnOne, loader);
                } else {
                    saveEditedRecord(activity, messageId, conversationId, smsUri,
                            oneOnOne, body, number, timestamp, loader);
                }
                activity.runOnUiThread(() -> {
                    notifyConversationChanged(fragment, conversationId, oneOnOne);
                    dialog.dismiss();
                    Toast.makeText(activity,
                            restore ? "已恢复原始短信" : "已保存到短信记录",
                            Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable error) {
                Log.e(TAG, restore ? "Could not restore SMS record" : "Could not save SMS record",
                        error);
                activity.runOnUiThread(() -> {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                    if (restore && dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
                        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
                    }
                    Toast.makeText(activity,
                            (restore ? "恢复失败：" : "保存失败：") + errorMessage(error),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "SmsSpoofWrite");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private void saveEditedRecord(
            Context context,
            String messageId,
            String conversationId,
            String smsUriString,
            boolean oneOnOne,
            String body,
            String number,
            long timestamp,
            ClassLoader loader) throws Exception {
        Uri smsUri = Uri.parse(smsUriString);
        SmsSnapshot sms = readSmsSnapshot(context.getContentResolver(), smsUri);
        LocalSnapshot local = readLocalSnapshot(messageId, conversationId, loader);

        SharedPreferences preferences = getPreferences(context);
        if (!preferences.getBoolean(BACKUP_EXISTS + messageId, false)) {
            saveOriginalSnapshot(preferences, messageId, conversationId, oneOnOne, sms, local);
        }

        boolean providerChanged = false;
        try {
            updateTelephonyRecord(context.getContentResolver(), smsUri, sms, oneOnOne,
                    number, body, timestamp, timestamp);
            providerChanged = true;

            updateMessagingDatabase(messageId, conversationId, oneOnOne, body, timestamp,
                    number, null, local, false, loader);
        } catch (Throwable error) {
            if (providerChanged) {
                try {
                    SmsSnapshot changedSms = readSmsSnapshot(
                            context.getContentResolver(), smsUri);
                    updateTelephonyRecord(context.getContentResolver(), smsUri, changedSms,
                            oneOnOne, sms.address, sms.body, sms.date, sms.dateSent);
                } catch (Throwable rollbackError) {
                    Log.e(TAG, "Could not roll back Telephony SMS update", rollbackError);
                }
            }
            throw error;
        }
    }

    private void restoreOriginalRecord(
            Context context,
            String messageId,
            String conversationId,
            String smsUriString,
            boolean oneOnOne,
            ClassLoader loader) throws Exception {
        SharedPreferences preferences = getPreferences(context);
        if (!preferences.getBoolean(BACKUP_EXISTS + messageId, false)) {
            throw new IllegalStateException("没有可恢复的原始记录");
        }

        Uri smsUri = Uri.parse(smsUriString);
        SmsSnapshot currentSms = readSmsSnapshot(context.getContentResolver(), smsUri);
        LocalSnapshot currentLocal = readLocalSnapshot(messageId, conversationId, loader);

        String oldBody = preferences.getString(BACKUP_BODY + messageId, "");
        String oldAddress = oneOnOne
                ? preferences.getString(BACKUP_CONVERSATION_ADDRESS + conversationId,
                        preferences.getString(BACKUP_ADDRESS + messageId, ""))
                : preferences.getString(BACKUP_ADDRESS + messageId, "");
        long oldDate = preferences.getLong(BACKUP_DATE + messageId, currentSms.date);
        long oldDateSent = preferences.getLong(
                BACKUP_DATE_SENT + messageId, currentSms.dateSent);
        long oldLocalSent = preferences.getLong(
                BACKUP_LOCAL_SENT + messageId, currentLocal.sentTimestamp);
        long oldLocalReceived = preferences.getLong(
                BACKUP_LOCAL_RECEIVED + messageId, currentLocal.receivedTimestamp);
        String oldSenderId = preferences.getString(BACKUP_SENDER_ID + messageId, "");
        String oldConversationSenderId = preferences.getString(
                BACKUP_CONVERSATION_SENDER_ID + conversationId, "");
        String oldConversationName = preferences.getString(
                BACKUP_CONVERSATION_NAME + conversationId, "");
        String oldConversationDestination = preferences.getString(
                BACKUP_CONVERSATION_DESTINATION + conversationId, "");
        long oldContactId = preferences.getLong(
                BACKUP_CONVERSATION_CONTACT_ID + conversationId, -2L);
        String oldLookupKey = preferences.getString(
                BACKUP_CONVERSATION_LOOKUP_KEY + conversationId, "");

        updateTelephonyRecord(context.getContentResolver(), smsUri, currentSms, oneOnOne,
                oldAddress, oldBody, oldDate, oldDateSent);

        try {
            updateMessagingDatabase(messageId, conversationId, oneOnOne, oldBody,
                    oldLocalReceived, oldAddress, oldSenderId, currentLocal, true, loader,
                    oldLocalSent, oldConversationSenderId, oldConversationName,
                    oldConversationDestination, oldContactId, oldLookupKey);
        } catch (Throwable error) {
            try {
                SmsSnapshot changedSms = readSmsSnapshot(
                        context.getContentResolver(), smsUri);
                updateTelephonyRecord(context.getContentResolver(), smsUri, changedSms,
                        oneOnOne, currentSms.address, currentSms.body,
                        currentSms.date, currentSms.dateSent);
            } catch (Throwable rollbackError) {
                Log.e(TAG, "Could not roll back Telephony SMS restore", rollbackError);
            }
            throw error;
        }

        SharedPreferences.Editor editor = preferences.edit()
                .remove(BACKUP_EXISTS + messageId)
                .remove(BACKUP_BODY + messageId)
                .remove(BACKUP_ADDRESS + messageId)
                .remove(BACKUP_DATE + messageId)
                .remove(BACKUP_DATE_SENT + messageId)
                .remove(BACKUP_LOCAL_SENT + messageId)
                .remove(BACKUP_LOCAL_RECEIVED + messageId)
                .remove(BACKUP_SENDER_ID + messageId)
                .remove(BACKUP_CONVERSATION_ID + messageId);
        if (oneOnOne && !hasOtherConversationBackups(preferences, messageId, conversationId)) {
            editor.remove(BACKUP_CONVERSATION_ADDRESS + conversationId)
                    .remove(BACKUP_CONVERSATION_SENDER_ID + conversationId)
                    .remove(BACKUP_CONVERSATION_NAME + conversationId)
                    .remove(BACKUP_CONVERSATION_DESTINATION + conversationId)
                    .remove(BACKUP_CONVERSATION_CONTACT_ID + conversationId)
                    .remove(BACKUP_CONVERSATION_LOOKUP_KEY + conversationId);
        }
        editor.apply();
    }

    private boolean hasOtherConversationBackups(
            SharedPreferences preferences, String currentMessageId, String conversationId) {
        String prefix = BACKUP_CONVERSATION_ID;
        for (String key : preferences.getAll().keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String otherMessageId = key.substring(prefix.length());
            if (!currentMessageId.equals(otherMessageId)
                    && conversationId.equals(preferences.getString(key, null))
                    && preferences.getBoolean(BACKUP_EXISTS + otherMessageId, false)) {
                return true;
            }
        }
        return false;
    }

    private void saveOriginalSnapshot(
            SharedPreferences preferences,
            String messageId,
            String conversationId,
            boolean oneOnOne,
            SmsSnapshot sms,
            LocalSnapshot local) {
        SharedPreferences.Editor editor = preferences.edit()
                .putString(BACKUP_BODY + messageId, sms.body == null ? "" : sms.body)
                .putString(BACKUP_ADDRESS + messageId, sms.address == null ? "" : sms.address)
                .putLong(BACKUP_DATE + messageId, sms.date)
                .putLong(BACKUP_DATE_SENT + messageId, sms.dateSent)
                .putLong(BACKUP_LOCAL_SENT + messageId, local.sentTimestamp)
                .putLong(BACKUP_LOCAL_RECEIVED + messageId, local.receivedTimestamp)
                .putString(BACKUP_SENDER_ID + messageId,
                        local.senderId == null ? "" : local.senderId);

        if (oneOnOne) {
            editor.putString(BACKUP_CONVERSATION_ID + messageId, conversationId);
        }
        if (oneOnOne
                && !preferences.contains(BACKUP_CONVERSATION_SENDER_ID + conversationId)) {
            editor.putString(BACKUP_CONVERSATION_ADDRESS + conversationId,
                            sms.address == null ? "" : sms.address)
                    .putString(BACKUP_CONVERSATION_SENDER_ID + conversationId,
                            local.conversationSenderId == null ? "" : local.conversationSenderId)
                    .putString(BACKUP_CONVERSATION_NAME + conversationId,
                            local.conversationName == null ? "" : local.conversationName)
                    .putString(BACKUP_CONVERSATION_DESTINATION + conversationId,
                            local.conversationDestination == null
                                    ? "" : local.conversationDestination)
                    .putLong(BACKUP_CONVERSATION_CONTACT_ID + conversationId,
                            local.contactId)
                    .putString(BACKUP_CONVERSATION_LOOKUP_KEY + conversationId,
                            local.lookupKey == null ? "" : local.lookupKey);
        }

        editor.putBoolean(BACKUP_EXISTS + messageId, true);
        if (!editor.commit()) {
            throw new IllegalStateException("无法保存原始短信备份");
        }
    }

    private void updateTelephonyRecord(
            ContentResolver resolver,
            Uri smsUri,
            SmsSnapshot current,
            boolean oneOnOne,
            String address,
            String body,
            long date,
            long dateSent) {
        String safeAddress = address == null ? "" : address;
        Uri threadUri = Uri.withAppendedPath(
                Telephony.Sms.Conversations.CONTENT_URI,
                Long.toString(current.threadId));
        boolean threadAddressChanged = false;
        if (oneOnOne && !TextUtils.equals(current.address, safeAddress)) {
            ContentValues addressValues = new ContentValues();
            addressValues.put(Telephony.Sms.ADDRESS, safeAddress);
            int threadCount = resolver.update(threadUri, addressValues, null, null);
            if (threadCount <= 0) {
                throw new IllegalStateException("系统短信库没有更新会话号码");
            }
            threadAddressChanged = true;
        }

        ContentValues values = new ContentValues();
        values.put(Telephony.Sms.BODY, body == null ? "" : body);
        values.put(Telephony.Sms.DATE, date);
        values.put(Telephony.Sms.DATE_SENT, dateSent);
        if (!oneOnOne && !TextUtils.equals(current.address, safeAddress)) {
            values.put(Telephony.Sms.ADDRESS, safeAddress);
        }
        try {
            int messageCount = resolver.update(smsUri, values, null, null);
            if (messageCount <= 0) {
                throw new IllegalStateException("系统短信库没有更新选中的短信");
            }
        } catch (RuntimeException error) {
            // A one-to-one address update touches the whole thread. Undo it if the
            // selected message update fails, so a failed save leaves no partial edit.
            if (threadAddressChanged) {
                try {
                    ContentValues rollback = new ContentValues();
                    rollback.put(Telephony.Sms.ADDRESS,
                            current.address == null ? "" : current.address);
                    resolver.update(threadUri, rollback, null, null);
                } catch (Throwable rollbackError) {
                    Log.e(TAG, "Could not roll back conversation address", rollbackError);
                }
            }
            throw error;
        }
    }

    private void updateMessagingDatabase(
            String messageId,
            String conversationId,
            boolean oneOnOne,
            String body,
            long timestamp,
            String number,
            String restoreSenderId,
            LocalSnapshot local,
            boolean restoring,
            ClassLoader loader) throws Exception {
        updateMessagingDatabase(messageId, conversationId, oneOnOne, body, timestamp,
                number, restoreSenderId, local, restoring, loader,
                local.sentTimestamp, local.conversationSenderId, local.conversationName,
                local.conversationDestination, local.contactId, local.lookupKey);
    }

    private void updateMessagingDatabase(
            String messageId,
            String conversationId,
            boolean oneOnOne,
            String body,
            long timestamp,
            String number,
            String restoreSenderId,
            LocalSnapshot local,
            boolean restoring,
            ClassLoader loader,
            long restoreSentTimestamp,
            String restoreConversationSenderId,
            String restoreConversationName,
            String restoreConversationDestination,
            long restoreContactId,
            String restoreLookupKey) throws Exception {
        Object db = getMessagingDatabase(loader);
        Class<?> dbClass = db.getClass();
        Method begin = dbClass.getMethod("beginTransaction");
        Method successful = dbClass.getMethod("setTransactionSuccessful");
        Method end = dbClass.getMethod("endTransaction");
        begin.invoke(db);

        try {
            ContentValues partValues = new ContentValues();
            partValues.put("text", body == null ? "" : body);
            int partCount = ((Number) invokeDb(db, "update",
                    new Class<?>[]{String.class, ContentValues.class, String.class, String[].class},
                    "parts", partValues, "message_id=?", new String[]{messageId})).intValue();
            if (partCount <= 0) {
                throw new IllegalStateException("Messaging 本地短信正文不存在");
            }

            ContentValues messageValues = new ContentValues();
            messageValues.put("sent_timestamp",
                    restoring ? restoreSentTimestamp : timestamp);
            messageValues.put("received_timestamp", timestamp);
            int messageCount = ((Number) invokeDb(db, "update",
                    new Class<?>[]{String.class, ContentValues.class, String.class, String[].class},
                    "messages", messageValues, "_id=?", new String[]{messageId})).intValue();
            if (messageCount <= 0) {
                throw new IllegalStateException("Messaging 本地短信记录不存在");
            }

            if (oneOnOne) {
                String participantId;
                if (restoring) {
                    participantId = restoreConversationSenderId;
                } else {
                    participantId = getOrCreateSpoofParticipant(db, number, local.referenceSubId);
                }
                if (TextUtils.isEmpty(participantId)) {
                    throw new IllegalStateException("无法恢复会话号码关联");
                }

                ContentValues senderValues = new ContentValues();
                senderValues.put("sender_id", participantId);
                invokeDb(db, "update",
                        new Class<?>[]{String.class, ContentValues.class, String.class,
                                String[].class},
                        "messages", senderValues,
                        "conversation_id=? AND message_protocol=0 AND message_status>=100",
                        new String[]{conversationId});

                replaceConversationParticipant(db, conversationId, participantId);

                ContentValues conversationValues = new ContentValues();
                conversationValues.put("name",
                        restoring ? nullToEmpty(restoreConversationName) : number);
                conversationValues.put("participant_normalized_destination",
                        restoring ? nullToEmpty(restoreConversationDestination)
                                : getParticipantNormalizedDestination(db, participantId));
                conversationValues.put("participant_contact_id",
                        restoring ? restoreContactId : -2L);
                String lookup = restoring ? restoreLookupKey : null;
                if (lookup == null || lookup.isEmpty()) {
                    conversationValues.putNull("participant_lookup_key");
                } else {
                    conversationValues.put("participant_lookup_key", lookup);
                }
                invokeDb(db, "update",
                        new Class<?>[]{String.class, ContentValues.class, String.class,
                                String[].class},
                        "conversations", conversationValues, "_id=?",
                        new String[]{conversationId});
            } else {
                String senderId = restoring ? restoreSenderId
                        : getOrCreateSpoofParticipant(db, number, local.referenceSubId);
                if (!TextUtils.isEmpty(senderId)) {
                    ContentValues senderValues = new ContentValues();
                    senderValues.put("sender_id", senderId);
                    invokeDb(db, "update",
                            new Class<?>[]{String.class, ContentValues.class, String.class,
                                    String[].class},
                            "messages", senderValues, "_id=?", new String[]{messageId});
                }
            }

            // Recompute the current latest message instead of assuming the edited
            // message remains latest after its timestamp has changed.
            updateConversationMetadata(db, conversationId);

            successful.invoke(db);
        } finally {
            end.invoke(db);
        }
    }

    private String getOrCreateSpoofParticipant(Object db, String number, int referenceSubId)
            throws Exception {
        ClassLoader loader = db.getClass().getClassLoader();
        Class<?> participantClass = Class.forName(
                "com.android.messaging.datamodel.data.ParticipantData", false, loader);
        Object participant = participantClass.getMethod(
                "getFromRawPhoneBySimLocale", String.class, int.class)
                .invoke(null, number, referenceSubId);
        // Mark the local participant as resolved so the Messaging helper does not perform
        // a contact-provider lookup just to create this one-off display participant.
        setField(participant, "mContactId", -2L);
        setField(participant, "mFullName", number);
        setField(participant, "mFirstName", number);

        Class<?> operations = Class.forName(
                "com.android.messaging.datamodel.BugleDatabaseOperations", false, loader);
        Class<?> wrapperClass = Class.forName(
                "com.android.messaging.datamodel.DatabaseWrapper", false, loader);
        Method getOrCreate = operations.getDeclaredMethod(
                "getOrCreateParticipantInTransaction", wrapperClass, participantClass);
        getOrCreate.setAccessible(true);
        return (String) getOrCreate.invoke(null, db, participant);
    }

    private String getParticipantNormalizedDestination(Object db, String participantId)
            throws Exception {
        try (Cursor cursor = (Cursor) invokeDb(db, "query",
                new Class<?>[]{String.class, String[].class, String.class, String[].class,
                        String.class, String.class, String.class},
                "participants", new String[]{"normalized_destination"}, "_id=?",
                new String[]{participantId}, null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    private void replaceConversationParticipant(Object db, String conversationId,
            String participantId) throws Exception {
        invokeDb(db, "delete",
                new Class<?>[]{String.class, String.class, String[].class},
                "conversation_participants", "conversation_id=?", new String[]{conversationId});
        ContentValues values = new ContentValues();
        values.put("conversation_id", conversationId);
        values.put("participant_id", participantId);
        invokeDb(db, "insert",
                new Class<?>[]{String.class, String.class, ContentValues.class},
                "conversation_participants", null, values);
    }

    private void updateConversationMetadata(Object db, String conversationId)
            throws Exception {
        ClassLoader loader = db.getClass().getClassLoader();
        Class<?> operations = Class.forName(
                "com.android.messaging.datamodel.BugleDatabaseOperations", false, loader);
        Class<?> wrapperClass = Class.forName(
                "com.android.messaging.datamodel.DatabaseWrapper", false, loader);
        Method refresh = operations.getDeclaredMethod(
                "refreshConversationMetadataInTransaction",
                wrapperClass, String.class, boolean.class, boolean.class);
        refresh.setAccessible(true);
        // The helper uses the indexed latest-message query and preserves archive state.
        refresh.invoke(null, db, conversationId, false, true);
    }

    private Object getMessagingDatabase(ClassLoader loader) throws Exception {
        // Resolve host-app classes with Messaging's own loader, not the module loader.
        Class<?> dataModel = Class.forName(
                "com.android.messaging.datamodel.DataModel", false, loader);
        Object model = dataModel.getMethod("get").invoke(null);
        return dataModel.getMethod("getDatabase").invoke(model);
    }

    private SmsSnapshot readSmsSnapshot(ContentResolver resolver, Uri smsUri) {
        String[] projection = new String[]{
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.DATE_SENT
        };
        try (Cursor cursor = resolver.query(smsUri, projection, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                throw new IllegalStateException("找不到系统短信记录");
            }
            SmsSnapshot snapshot = new SmsSnapshot();
            snapshot.threadId = cursor.getLong(0);
            snapshot.address = cursor.getString(1);
            snapshot.body = cursor.getString(2);
            snapshot.date = cursor.getLong(3);
            snapshot.dateSent = cursor.getLong(4);
            return snapshot;
        }
    }

    private LocalSnapshot readLocalSnapshot(
            String messageId, String conversationId, ClassLoader loader) throws Exception {
        Object db = getMessagingDatabase(loader);
        LocalSnapshot snapshot = new LocalSnapshot();

        try (Cursor cursor = (Cursor) invokeDb(db, "query",
                new Class<?>[]{String.class, String[].class, String.class, String[].class,
                        String.class, String.class, String.class},
                "messages",
                new String[]{"sender_id", "self_id", "sent_timestamp",
                        "received_timestamp"},
                "_id=?", new String[]{messageId}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                throw new IllegalStateException("找不到 Messaging 本地短信记录");
            }
            snapshot.senderId = cursor.getString(0);
            snapshot.selfId = cursor.getString(1);
            snapshot.sentTimestamp = cursor.getLong(2);
            snapshot.receivedTimestamp = cursor.getLong(3);
        }

        try (Cursor cursor = (Cursor) invokeDb(db, "query",
                new Class<?>[]{String.class, String[].class, String.class, String[].class,
                        String.class, String.class, String.class},
                "conversations",
                new String[]{"name", "participant_normalized_destination",
                        "participant_contact_id", "participant_lookup_key"},
                "_id=?", new String[]{conversationId}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) {
                throw new IllegalStateException("找不到短信会话记录");
            }
            snapshot.conversationName = cursor.getString(0);
            snapshot.conversationDestination = cursor.getString(1);
            snapshot.contactId = cursor.getLong(2);
            snapshot.lookupKey = cursor.getString(3);
        }

        try (Cursor cursor = (Cursor) invokeDb(db, "query",
                new Class<?>[]{String.class, String[].class, String.class, String[].class,
                        String.class, String.class, String.class},
                "conversation_participants", new String[]{"participant_id"},
                "conversation_id=?", new String[]{conversationId}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                snapshot.conversationSenderId = cursor.getString(0);
            }
        }

        if (!TextUtils.isEmpty(snapshot.selfId)) {
            try (Cursor cursor = (Cursor) invokeDb(db, "query",
                    new Class<?>[]{String.class, String[].class, String.class, String[].class,
                            String.class, String.class, String.class},
                    "participants", new String[]{"sub_id"}, "_id=?",
                    new String[]{snapshot.selfId}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    snapshot.referenceSubId = cursor.getInt(0);
                }
            }
        }
        return snapshot;
    }

    private void notifyConversationChanged(
            Object fragment, String conversationId, boolean oneOnOne) {
        try {
            Class<?> provider = Class.forName(
                    "com.android.messaging.datamodel.MessagingContentProvider",
                    false, fragment.getClass().getClassLoader());
            if (oneOnOne) {
                Method participantsChanged = provider.getDeclaredMethod(
                        "notifyParticipantsChanged", String.class);
                participantsChanged.setAccessible(true);
                participantsChanged.invoke(null, conversationId);
            }

            Method messagesChanged = provider.getDeclaredMethod(
                    "notifyMessagesChanged", String.class);
            messagesChanged.setAccessible(true);
            messagesChanged.invoke(null, conversationId);

            // notifyMessagesChanged already refreshes the conversation list and its widget.
            // Notify only the detail URI here to avoid a second list/widget refresh.
            Method buildMetadataUri = provider.getDeclaredMethod(
                    "buildConversationMetadataUri", String.class);
            buildMetadataUri.setAccessible(true);
            Uri metadataUri = (Uri) buildMetadataUri.invoke(null, conversationId);
            fragmentContext(fragment).getContentResolver().notifyChange(metadataUri, null);
        } catch (Throwable error) {
            Log.w(TAG, "Could not notify Messaging after SMS update", error);
        }
    }

    private static Object invokeDb(Object db, String name, Class<?>[] parameterTypes,
            Object... args) throws Exception {
        Method method = db.getClass().getMethod(name, parameterTypes);
        return method.invoke(db, args);
    }

    private static String errorMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return TextUtils.isEmpty(message) ? cause.getClass().getSimpleName() : message;
    }

    private static SharedPreferences getPreferences(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static Context fragmentContext(Object fragment) throws Exception {
        return (Context) invokeNoArgs(fragment, "getActivity");
    }

    private static void addField(
            LinearLayout parent, Context context, String label, EditText input) {
        TextView title = new TextView(context);
        title.setText(label);
        parent.addView(title);
        parent.addView(input);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static String formatEditableTime(long timestamp) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date(timestamp));
    }

    private static Long parseEditableTime(String value) {
        SimpleDateFormat format = new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.getDefault());
        format.setLenient(false);
        try {
            Date date = format.parse(value);
            return date == null ? null : date.getTime();
        } catch (ParseException error) {
            return null;
        }
    }

    private static Object invokeNoArgs(Object target, String name) throws Exception {
        Method method = target.getClass().getMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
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
        throw new NoSuchFieldException(name);
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static final class SmsSnapshot {
        long threadId;
        String address;
        String body;
        long date;
        long dateSent;
    }

    private static final class LocalSnapshot {
        String senderId;
        String selfId;
        String conversationSenderId;
        String conversationName;
        String conversationDestination;
        String lookupKey;
        long sentTimestamp;
        long receivedTimestamp;
        long contactId = -2L;
        int referenceSubId = -1;
    }
}
