package dev.shell.launchericons;

import android.app.Activity;

import android.graphics.ImageDecoder;
import android.util.Size;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.UserHandle;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.service.XposedService;

/** Single-app editor launched only from the target launcher's long-press menu. */
public final class MainActivity extends Activity {
    private static final int REQUEST_PICK_ICON = 7102;
    private static final String PREFS_GROUP = "trebuchet_icon_overrides";
    private static final String TARGET_PACKAGE = "com.android.launcher3";
    private static final int URI_GRANT_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private static final String EXTRA_EDIT_COMPONENT =
            "dev.shell.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER =
            "dev.shell.launchericons.EDIT_USER";
    private static final String EXTRA_EDIT_ICON =
            "dev.shell.launchericons.EDIT_ICON";
    private static final String EXTRA_EDIT_LABEL =
            "dev.shell.launchericons.EDIT_LABEL";
    private static final String EXTRA_EDITOR_RESULT_RECEIVER =
            "dev.shell.launchericons.EDITOR_RESULT_RECEIVER";
    private static final int RESULT_EDITOR_CHANGED = 1;
    private static final int RESULT_EDITOR_URI_GRANTS = 2;
    private static final String EXTRA_EDITOR_URI_GRANTS =
            "dev.shell.launchericons.EDITOR_URI_GRANTS";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mIoExecutor = Executors.newSingleThreadExecutor();
    private String mPendingEditComponent;
    private String mPendingEditLabel;
    private UserHandle mPendingEditUser;
    private Bitmap mPendingEditDefaultIcon;
    private boolean mImportingIcon;
    private volatile boolean mDestroyed;
    private boolean mStoreReady;
    private volatile boolean mSaveInProgress;
    private volatile Bundle mOverrideSnapshot;
    private ResultReceiver mEditorResultReceiver;
    private final java.util.Set<String> mSentEditorUriGrants = new java.util.HashSet<>();

    private AppEntry mEditingEntry;
    private EditText mNameInput;
    private ImageView mIconPreview;
    private Button mChooseButton;
    private Button mResetButton;
    private Button mConfirmButton;
    private Bitmap mPreviewBitmap;
    private String mNewIconFile;
    private volatile boolean mIconCommitted;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!TARGET_PACKAGE.equals(getLaunchedFromPackage())) {
            finish();
            return;
        }
        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }

        mEditorResultReceiver = intent.getParcelableExtra(
                EXTRA_EDITOR_RESULT_RECEIVER, ResultReceiver.class);
        mPendingEditComponent = intent.getStringExtra(EXTRA_EDIT_COMPONENT);
        mPendingEditLabel = intent.getStringExtra(EXTRA_EDIT_LABEL);
        mPendingEditUser = intent.getParcelableExtra(EXTRA_EDIT_USER, UserHandle.class);
        mPendingEditDefaultIcon = intent.getParcelableExtra(EXTRA_EDIT_ICON, Bitmap.class);
        if (mPendingEditComponent == null || mPendingEditComponent.isEmpty()
                || mPendingEditUser == null) {
            finish();
            return;
        }

        AppEntry entry = new AppEntry(
                ComponentName.unflattenFromString(mPendingEditComponent), mPendingEditUser);
        if (entry.component == null) { finish(); return; }
        mEditingEntry = entry;

        // Trebuchet already resolved the current label and cached icon before opening this
        // editor. Use those exact values for the first and only UI render. Connect to LSPosed
        // only when the old Remote Preferences need one-time migration.
        setTitle(R.string.app_name);
        buildEditorUi(safeLabel(mPendingEditLabel), defaultEditorIcon());
        mIoExecutor.execute(() -> {
            try {
                mOverrideSnapshot = ensureLocalOverrideStore();
                mMainHandler.post(() -> {
                    if (!mDestroyed) {
                        mStoreReady = true;
                        mResetButton.setEnabled(true);
                        mConfirmButton.setEnabled(true);
                    }
                });
            } catch (Throwable error) {
                mMainHandler.post(() -> {
                    if (!mDestroyed) {
                        Toast.makeText(
                                this, "配置读取失败，请重新打开编辑界面",
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mEditorResultReceiver = null;
        if (mPreviewBitmap != null && !mPreviewBitmap.isRecycled()) {
            mPreviewBitmap.recycle();
            mPreviewBitmap = null;
        }
        if (mNewIconFile != null && !mIconCommitted && !mSaveInProgress) {
            deleteLocalIconFile(mNewIconFile);
        }
        mIoExecutor.shutdown();
        super.onDestroy();
    }

    private void buildEditorUi(String initialLabel, Drawable initialIcon) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        mNameInput = new EditText(this);
        mNameInput.setSingleLine(true);
        mNameInput.setTextSize(16);
        mNameInput.setHint(R.string.editor_name_hint);
        mNameInput.setText(initialLabel == null ? "" : initialLabel);
        root.addView(mNameInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        LinearLayout iconRow = new LinearLayout(this);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams iconRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        iconRowParams.topMargin = dp(5);
        root.addView(iconRow, iconRowParams);

        mIconPreview = new ImageView(this);
        mIconPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mIconPreview.setImageDrawable(initialIcon != null
                ? initialIcon : getDrawable(android.R.drawable.sym_def_app_icon));
        iconRow.addView(mIconPreview, new LinearLayout.LayoutParams(dp(36), dp(36)));

        mChooseButton = new Button(this);
        mChooseButton.setText(R.string.choose_icon);
        mChooseButton.setTextSize(13);
        mChooseButton.setMinWidth(0);
        mChooseButton.setPadding(dp(6), 0, dp(6), 0);
        mChooseButton.setOnClickListener(view -> openIconPicker());
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        chooseParams.leftMargin = dp(8);
        iconRow.addView(mChooseButton, chooseParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        actionsParams.topMargin = dp(6);
        root.addView(actions, actionsParams);

        mResetButton = new Button(this);
        mResetButton.setText(R.string.reset);
        mResetButton.setEnabled(false);
        mResetButton.setTextSize(12);
        mResetButton.setMinWidth(0);
        mResetButton.setPadding(dp(3), 0, dp(3), 0);
        mResetButton.setOnClickListener(view -> resetOverride());
        actions.addView(mResetButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Button cancel = new Button(this);
        cancel.setText(R.string.cancel);
        cancel.setTextSize(12);
        cancel.setMinWidth(0);
        cancel.setPadding(dp(3), 0, dp(3), 0);
        cancel.setOnClickListener(view -> finish());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        cancelParams.leftMargin = dp(4);
        actions.addView(cancel, cancelParams);

        mConfirmButton = new Button(this);
        mConfirmButton.setText(R.string.confirm);
        mConfirmButton.setEnabled(false);
        mConfirmButton.setTextSize(12);
        mConfirmButton.setMinWidth(0);
        mConfirmButton.setPadding(dp(3), 0, dp(3), 0);
        mConfirmButton.setOnClickListener(view -> saveOverride());
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        confirmParams.leftMargin = dp(4);
        actions.addView(mConfirmButton, confirmParams);

        setContentView(root);
        resizeEditorWindow();
    }

    private static String safeLabel(String label) {
        return label == null ? "" : label;
    }

    private Drawable defaultEditorIcon() {
        if (mPendingEditDefaultIcon != null && !mPendingEditDefaultIcon.isRecycled()) {
            return new BitmapDrawable(getResources(), mPendingEditDefaultIcon);
        }
        return getDrawable(android.R.drawable.sym_def_app_icon);
    }



    private void resizeEditorWindow() {
        if (getWindow() == null) return;

        int availableWidth = getResources().getDisplayMetrics().widthPixels - dp(48);
        int windowWidth = Math.min(dp(320), availableWidth);
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.width = Math.max(dp(280), windowWidth);
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.gravity = Gravity.CENTER;
        params.alpha = 1f;
        params.dimAmount = 0.32f;
        params.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        getWindow().setAttributes(params);
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    private void openIconPicker() {
        if (mImportingIcon) return;

        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // Open the device's internal shared-storage root directly, not the photo-picker home.
        Uri storageRoot = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:");
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, storageRoot);
        startActivityForResult(intent, REQUEST_PICK_ICON);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_ICON || resultCode != RESULT_OK
                || data == null || data.getData() == null || mDestroyed) {
            return;
        }

        importPickedIcon(data.getData());
    }

    private void importPickedIcon(Uri uri) {
        if (mImportingIcon || uri == null || mDestroyed) return;

        mImportingIcon = true;
        mChooseButton.setEnabled(false);
        String previousTempFile = mNewIconFile;

        mIoExecutor.execute(() -> {
            String fileName = null;
            Bitmap icon = null;
            try {
                icon = readSquareIcon(uri);
                if (icon == null) throw new IllegalArgumentException("Unsupported image");

                fileName = "icon_" + UUID.randomUUID().toString().replace("-", "") + ".png";
                File outputFile = getLocalIconFile(fileName);
                if (outputFile == null) throw new IOException("Invalid icon file name");
                File directory = outputFile.getParentFile();
                if (directory == null
                        || (!directory.isDirectory() && !directory.mkdirs()
                                && !directory.isDirectory())) {
                    throw new IOException("Unable to create local icon directory");
                }

                try (FileOutputStream output = new FileOutputStream(outputFile)) {
                    if (!icon.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw new IOException("Unable to encode selected icon");
                    }
                    output.flush();
                }
                grantLauncherUri(localIconUri(fileName));
                if (previousTempFile != null && !mIconCommitted) {
                    deleteLocalIconFile(previousTempFile);
                }

                Bitmap imported = icon;
                String importedFile = fileName;
                mMainHandler.post(() -> {
                    if (mDestroyed || isFinishing()) {
                        deleteLocalIconFile(importedFile);
                        if (!imported.isRecycled()) imported.recycle();
                        return;
                    }
                    Bitmap oldPreview = mPreviewBitmap;
                    mPreviewBitmap = imported;
                    mNewIconFile = importedFile;
                    mIconPreview.setImageDrawable(new BitmapDrawable(getResources(), imported));
                    mImportingIcon = false;
                    mChooseButton.setEnabled(true);
                    if (oldPreview != null && oldPreview != imported && !oldPreview.isRecycled()) {
                        oldPreview.recycle();
                    }
                });
            } catch (Throwable error) {
                if (fileName != null) deleteLocalIconFile(fileName);
                if (icon != null && !icon.isRecycled()) icon.recycle();
                mMainHandler.post(() -> {
                    if (!mDestroyed) {
                        mImportingIcon = false;
                        mChooseButton.setEnabled(true);
                        Toast.makeText(this, "导入图标失败", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private Uri localIconUri(String fileName) {
        if (!isValidIconFileName(fileName)) return null;
        return new Uri.Builder()
                .scheme("content")
                .authority(LocalIconProvider.AUTHORITY)
                .appendPath("icons")
                .appendPath(fileName)
                .build();
    }

    private synchronized void sendEditorUriGrants(List<Uri> uris) {
        ResultReceiver receiver = mEditorResultReceiver;
        if (receiver == null || uris == null || uris.isEmpty()) return;

        ArrayList<String> pending = new ArrayList<>();
        for (Uri uri : uris) {
            if (uri == null) continue;
            String value = uri.toString();
            if (mSentEditorUriGrants.contains(value)) continue;
            grantLauncherUri(uri);
            pending.add(value);
        }
        if (pending.isEmpty()) return;

        mSentEditorUriGrants.addAll(pending);
        Bundle grants = new Bundle();
        grants.putStringArrayList(EXTRA_EDITOR_URI_GRANTS, pending);
        receiver.send(RESULT_EDITOR_URI_GRANTS, grants);
    }

    private void grantLauncherUri(Uri uri) {
        if (uri != null) grantUriPermission(TARGET_PACKAGE, uri, URI_GRANT_FLAGS);
    }

    private File getLocalIconFile(String fileName) {
        if (!isValidIconFileName(fileName)) return null;
        return new File(new File(getFilesDir(), "icons"), fileName);
    }

    private void deleteLocalIconFile(String fileName) {
        Uri uri = localIconUri(fileName);
        if (uri != null) revokeUriPermission(TARGET_PACKAGE, uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        File file = getLocalIconFile(fileName);
        if (file != null && file.isFile()) file.delete();
    }

    private static boolean isValidIconFileName(String fileName) {
        return fileName != null && fileName.matches("icon_[0-9a-f]{32}\\.png");
    }

    private static void deleteLegacyRemoteIcon(XposedService service, String fileName) {
        if (service == null || !isValidIconFileName(fileName)) return;
        try {
            service.deleteRemoteFile(fileName);
        } catch (Throwable ignored) {
            // New versions keep icon bytes locally; this only cleans up old remote copies.
        }
    }

    private boolean isIconFileStillReferenced(Bundle snapshot, String fileName) {
        // Keep the file when the configuration snapshot cannot be read safely.
        if (snapshot == null) return true;

        List<String> keys = snapshot.getStringArrayList(LocalIconProvider.EXTRA_KEYS);
        List<String> values = snapshot.getStringArrayList(LocalIconProvider.EXTRA_VALUES);
        if (keys == null || values == null) return true;

        int count = Math.min(keys.size(), values.size());
        for (int i = 0; i < count; i++) {
            String key = keys.get(i);
            if (key != null && key.startsWith("icon:")
                    && fileName.equals(values.get(i))) {
                return true;
            }
        }
        return false;
    }

    private void deleteReplacedIcon(Bundle snapshot, String fileName) {
        // A single imported image can be referenced by more than one app configuration.
        // Deleting it for one component would silently reset every other component that uses it.
        if (isIconFileStillReferenced(snapshot, fileName)) return;

        File file = getLocalIconFile(fileName);
        boolean hasLocalCopy = file != null && file.isFile();
        deleteLocalIconFile(fileName);
        // New versions never upload image bytes to LSPosed. Only ask LSPosed to remove a
        // matching blob when this mapping still points to a legacy remote-only image.
        if (!hasLocalCopy) {
            deleteLegacyRemoteIcon(LauncherIconApplication.getService(), fileName);
        }
    }


    /**
     * Decode once at a bounded size, then center-crop and scale. The old path opened the
     * selected document twice (bounds pass + pixel pass) and later reopened the uploaded
     * remote file a third time just to refresh the preview.
     */
    private Bitmap readSquareIcon(Uri uri) throws IOException {
        ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), uri);
        Bitmap decoded = ImageDecoder.decodeBitmap(source, (decoder, info, imageSource) -> {
            Size size = info.getSize();
            int width = size.getWidth();
            int height = size.getHeight();
            int largest = Math.max(width, height);
            float scale = Math.min(1f, 1024f / Math.max(1, largest));
            int targetWidth = Math.max(1, Math.round(width * scale));
            int targetHeight = Math.max(1, Math.round(height * scale));
            decoder.setTargetSize(targetWidth, targetHeight);
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });

        int side = Math.min(decoded.getWidth(), decoded.getHeight());
        int left = (decoded.getWidth() - side) / 2;
        int top = (decoded.getHeight() - side) / 2;
        Bitmap cropped = Bitmap.createBitmap(decoded, left, top, side, side);
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, 192, 192, true);

        if (cropped != decoded && !decoded.isRecycled()) decoded.recycle();
        if (scaled != cropped && !cropped.isRecycled()) cropped.recycle();
        return scaled;
    }



    private Bundle getLocalOverrideSnapshot() {
        return getContentResolver().call(
                LocalIconProvider.OVERRIDES_URI,
                LocalIconProvider.METHOD_GET_OVERRIDES, null, null);
    }

    private synchronized Bundle ensureLocalOverrideStore() throws Exception {
        Bundle snapshot = getLocalOverrideSnapshot();
        if (snapshot == null) throw new IllegalStateException("本地配置存储不可用");

        List<String> keys = snapshot.getStringArrayList(LocalIconProvider.EXTRA_KEYS);
        List<String> values = snapshot.getStringArrayList(LocalIconProvider.EXTRA_VALUES);
        if (!snapshot.getBoolean(LocalIconProvider.EXTRA_INITIALIZED, false)) {
            // Only legacy migration needs the LSPosed service. Normal local-store
            // reads and writes do not establish a persistent service connection.
            XposedService service = ((LauncherIconApplication) getApplication())
                    .awaitServiceForLegacyMigration(10000L);
            if (service == null
                    || (service.getFrameworkProperties() & XposedService.PROP_CAP_REMOTE) == 0) {
                throw new IllegalStateException("旧配置迁移需要 LSPosed 服务连接");
            }

            SharedPreferences legacy = service.getRemotePreferences(PREFS_GROUP);
            ArrayList<String> legacyKeys = new ArrayList<>();
            ArrayList<String> legacyValues = new ArrayList<>();
            for (java.util.Map.Entry<String, ?> entry : legacy.getAll().entrySet()) {
                String oldKey = entry.getKey();
                Object value = entry.getValue();
                if ((oldKey.startsWith("label:") || oldKey.startsWith("icon:"))
                        && value instanceof String) {
                    legacyKeys.add(oldKey);
                    legacyValues.add((String) value);
                }
            }

            // The write response contains the committed snapshot; avoid a second GET.
            snapshot = updateLocalOverrides(
                    legacyKeys, legacyValues, java.util.Collections.emptyList());
            keys = snapshot.getStringArrayList(LocalIconProvider.EXTRA_KEYS);
            values = snapshot.getStringArrayList(LocalIconProvider.EXTRA_VALUES);
        }

        ArrayList<Uri> grantUris = new ArrayList<>();
        grantUris.add(LocalIconProvider.OVERRIDES_URI);
        if (keys != null && values != null) {
            for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
                if (keys.get(i) != null && keys.get(i).startsWith("icon:")) {
                    Uri iconUri = localIconUri(values.get(i));
                    if (iconUri != null) grantUris.add(iconUri);
                }
            }
        }
        sendEditorUriGrants(grantUris);
        return snapshot;
    }

    private Bundle getReadyOverrideSnapshot() {
        Bundle snapshot = mOverrideSnapshot;
        if (!mStoreReady || snapshot == null) {
            throw new IllegalStateException("配置尚未加载完成");
        }
        return snapshot;
    }

    private static String getLocalOverrideValue(Bundle snapshot, String key) {
        if (snapshot == null) return null;

        List<String> keys = snapshot.getStringArrayList(LocalIconProvider.EXTRA_KEYS);
        List<String> values = snapshot.getStringArrayList(LocalIconProvider.EXTRA_VALUES);
        if (keys == null || values == null) return null;

        for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
            if (key.equals(keys.get(i))) return values.get(i);
        }
        return null;
    }

    private Bundle updateLocalOverrides(
            List<String> keys, List<String> values, List<String> removeKeys) {
        Bundle changes = new Bundle();
        changes.putStringArrayList(
                LocalIconProvider.EXTRA_KEYS, new ArrayList<>(keys));
        changes.putStringArrayList(
                LocalIconProvider.EXTRA_VALUES, new ArrayList<>(values));
        changes.putStringArrayList(
                LocalIconProvider.EXTRA_REMOVE_KEYS, new ArrayList<>(removeKeys));
        Bundle result = getContentResolver().call(
                LocalIconProvider.OVERRIDES_URI,
                LocalIconProvider.METHOD_UPDATE_OVERRIDES, null, changes);
        if (result == null || !result.getBoolean(LocalIconProvider.EXTRA_SUCCESS, false)) {
            throw new IllegalStateException("Unable to save local icon settings");
        }
        return result;
    }

    private void notifyLauncherOverrideChanged(
            List<String> keys, List<String> values, List<String> removeKeys) {
        ResultReceiver receiver = mEditorResultReceiver;
        AppEntry entry = mEditingEntry;
        if (receiver == null || entry == null) return;

        ArrayList<Uri> changedIconUris = new ArrayList<>();
        for (int i = 0; i < Math.min(keys.size(), values.size()); i++) {
            if (keys.get(i) != null && keys.get(i).startsWith("icon:")) {
                Uri iconUri = localIconUri(values.get(i));
                if (iconUri != null) changedIconUris.add(iconUri);
            }
        }
        sendEditorUriGrants(changedIconUris);
        mEditorResultReceiver = null;

        Bundle changed = new Bundle();
        changed.putString(EXTRA_EDIT_COMPONENT, entry.component.flattenToString());
        changed.putParcelable(EXTRA_EDIT_USER, entry.user);
        changed.putStringArrayList(
                LocalIconProvider.EXTRA_KEYS, new ArrayList<>(keys));
        changed.putStringArrayList(
                LocalIconProvider.EXTRA_VALUES, new ArrayList<>(values));
        changed.putStringArrayList(
                LocalIconProvider.EXTRA_REMOVE_KEYS, new ArrayList<>(removeKeys));
        receiver.send(RESULT_EDITOR_CHANGED, changed);
    }

    private void setActionButtonsEnabled(boolean enabled) {
        if (mChooseButton != null) mChooseButton.setEnabled(enabled && !mImportingIcon);
        if (mResetButton != null) mResetButton.setEnabled(enabled && mStoreReady);
        if (mConfirmButton != null) mConfirmButton.setEnabled(enabled && mStoreReady);
    }

    private void saveOverride() {
        if (!mStoreReady || mSaveInProgress || mImportingIcon) return;
        AppEntry entry = mEditingEntry;
        if (entry == null) return;

        final Bundle snapshot;
        final String oldIcon;
        final String oldLabel;
        final String name;
        final String newIconFile = mNewIconFile;
        final String base = configBase(entry);
        final ArrayList<String> keys = new ArrayList<>();
        final ArrayList<String> values = new ArrayList<>();
        final ArrayList<String> removeKeys = new ArrayList<>();
        try {
            snapshot = getReadyOverrideSnapshot();
            oldIcon = getLocalOverrideValue(snapshot, "icon:" + base);
            oldLabel = getLocalOverrideValue(snapshot, "label:" + base);
            name = mNameInput.getText().toString().trim();
            String originalName = safeLabel(mPendingEditLabel).trim();

            if (!name.equals(originalName)) {
                String labelKey = "label:" + base;
                if (name.isEmpty()) {
                    if (oldLabel != null) removeKeys.add(labelKey);
                } else if (!name.equals(oldLabel)) {
                    keys.add(labelKey);
                    values.add(name);
                }
            }
            if (newIconFile != null && !newIconFile.equals(oldIcon)) {
                keys.add("icon:" + base);
                values.add(newIconFile);
            }
        } catch (Throwable error) {
            Toast.makeText(this, "保存失败", Toast.LENGTH_LONG).show();
            return;
        }

        mSaveInProgress = true;
        setActionButtonsEnabled(false);
        mIoExecutor.execute(() -> {
            try {
                Bundle updatedSnapshot = snapshot;
                if (!keys.isEmpty() || !removeKeys.isEmpty()) {
                    updatedSnapshot = updateLocalOverrides(keys, values, removeKeys);
                    mOverrideSnapshot = updatedSnapshot;
                    mIconCommitted = true;
                    notifyLauncherOverrideChanged(keys, values, removeKeys);
                } else {
                    mIconCommitted = true;
                }

                if (oldIcon != null && newIconFile != null && !oldIcon.equals(newIconFile)) {
                    deleteReplacedIcon(updatedSnapshot, oldIcon);
                }
                mMainHandler.post(() -> {
                    mSaveInProgress = false;
                    if (!mDestroyed) finish();
                });
            } catch (Throwable error) {
                if (newIconFile != null && !mIconCommitted) {
                    deleteLocalIconFile(newIconFile);
                }
                mMainHandler.post(() -> {
                    mSaveInProgress = false;
                    if (!mDestroyed) {
                        setActionButtonsEnabled(true);
                        Toast.makeText(this, "保存失败", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void resetOverride() {
        if (!mStoreReady || mSaveInProgress || mImportingIcon) return;
        AppEntry entry = mEditingEntry;
        if (entry == null) return;

        final Bundle snapshot;
        final String oldLabel;
        final String oldIcon;
        final String newIconFile = mNewIconFile;
        final String base = configBase(entry);
        final ArrayList<String> removeKeys = new ArrayList<>();
        try {
            snapshot = getReadyOverrideSnapshot();
            oldLabel = getLocalOverrideValue(snapshot, "label:" + base);
            oldIcon = getLocalOverrideValue(snapshot, "icon:" + base);
            if (oldLabel != null) removeKeys.add("label:" + base);
            if (oldIcon != null) removeKeys.add("icon:" + base);
        } catch (Throwable error) {
            Toast.makeText(this, "恢复失败", Toast.LENGTH_LONG).show();
            return;
        }

        mSaveInProgress = true;
        setActionButtonsEnabled(false);
        mIoExecutor.execute(() -> {
            try {
                Bundle updatedSnapshot = snapshot;
                if (!removeKeys.isEmpty()) {
                    updatedSnapshot = updateLocalOverrides(
                            java.util.Collections.emptyList(),
                            java.util.Collections.emptyList(),
                            removeKeys);
                    mOverrideSnapshot = updatedSnapshot;
                    notifyLauncherOverrideChanged(
                            java.util.Collections.emptyList(),
                            java.util.Collections.emptyList(),
                            removeKeys);
                }

                if (oldIcon != null) deleteReplacedIcon(updatedSnapshot, oldIcon);
                if (newIconFile != null && !mIconCommitted) deleteLocalIconFile(newIconFile);
                mIconCommitted = true;
                mMainHandler.post(() -> {
                    mSaveInProgress = false;
                    if (!mDestroyed) finish();
                });
            } catch (Throwable error) {
                if (mDestroyed && newIconFile != null && !mIconCommitted) {
                    deleteLocalIconFile(newIconFile);
                }
                mMainHandler.post(() -> {
                    mSaveInProgress = false;
                    if (!mDestroyed) {
                        setActionButtonsEnabled(true);
                        Toast.makeText(this, "恢复失败", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private static String configBase(AppEntry entry) {
        return entry.user.hashCode() + ":" + entry.component.flattenToString();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static final class AppEntry {
        final UserHandle user;
        final ComponentName component;

        AppEntry(ComponentName component, UserHandle user) {
            this.user = user;
            this.component = component;
        }
    }
}
