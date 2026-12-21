package dev.shell.launchericons;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Local, on-device storage bridge shared by the editor and the hooked Trebuchet process.
 *
 * The provider process is started on demand. The editor is the only writer of override
 * settings; Trebuchet can read settings and icon files. Older Remote Files are migrated
 * once by the hook when a local icon file is missing.
 */
public final class LocalIconProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.shell.launchericons.icons";
    public static final Uri OVERRIDES_URI = Uri.parse(
            "content://" + AUTHORITY + "/overrides");

    public static final String METHOD_GET_OVERRIDES = "get_overrides";
    public static final String METHOD_UPDATE_OVERRIDES = "update_overrides";
    public static final String EXTRA_INITIALIZED = "initialized";
    public static final String EXTRA_KEYS = "keys";
    public static final String EXTRA_VALUES = "values";
    public static final String EXTRA_REMOVE_KEYS = "remove_keys";
    public static final String EXTRA_SUCCESS = "success";

    private static final String TARGET_PACKAGE = "com.android.launcher3";
    private static final String INITIALIZED_KEY = "__local_overrides_initialized";
    private static final Pattern ICON_FILE_NAME =
            Pattern.compile("icon_[0-9a-f]{32}\\.png");

    private AtomicFile mOverridesFile;

    @Override
    public boolean onCreate() {
        Context context = getContext();
        if (context == null) return false;
        mOverridesFile = new AtomicFile(new File(context.getFilesDir(), "overrides.properties"));
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        if (context == null || mOverridesFile == null) return null;

        if (METHOD_GET_OVERRIDES.equals(method)) {
            enforceLauncherOrModuleCaller(context);
            return createSnapshot(readOverrides());
        }

        if (METHOD_UPDATE_OVERRIDES.equals(method)) {
            enforceModuleCaller(context);
            if (extras == null) return failure();

            Properties properties = readOverrides();
            ArrayList<String> removeKeys = extras.getStringArrayList(EXTRA_REMOVE_KEYS);
            if (removeKeys != null) {
                for (String key : removeKeys) {
                    if (isOverrideKey(key)) properties.remove(key);
                }
            }

            ArrayList<String> keys = extras.getStringArrayList(EXTRA_KEYS);
            ArrayList<String> values = extras.getStringArrayList(EXTRA_VALUES);
            if (keys != null && values != null && keys.size() == values.size()) {
                for (int i = 0; i < keys.size(); i++) {
                    String key = keys.get(i);
                    String value = values.get(i);
                    if (isOverrideKey(key) && value != null) {
                        properties.setProperty(key, value);
                    }
                }
            }

            properties.setProperty(INITIALIZED_KEY, "1");
            if (!writeOverrides(properties)) return failure();

            Bundle result = createSnapshot(properties);
            result.putBoolean(EXTRA_SUCCESS, true);
            return result;
        }

        return super.call(method, arg, extras);
    }

    private Properties readOverrides() {
        Properties properties = new Properties();
        try (FileInputStream input = mOverridesFile.openRead()) {
            properties.load(input);
        } catch (FileNotFoundException ignored) {
            // The local store has not been initialized yet.
        } catch (IOException ignored) {
            // Do not replace a possibly recoverable store with a partial read.
        }
        return properties;
    }

    private static Bundle createSnapshot(Properties properties) {
        ArrayList<String> keys = new ArrayList<>();
        ArrayList<String> values = new ArrayList<>();

        for (String key : properties.stringPropertyNames()) {
            if (INITIALIZED_KEY.equals(key)) continue;

            String value = properties.getProperty(key);
            if (isOverrideKey(key) && value != null) {
                keys.add(key);
                values.add(value);
            }
        }

        Bundle result = new Bundle();
        result.putBoolean(EXTRA_INITIALIZED,
                "1".equals(properties.getProperty(INITIALIZED_KEY)));
        result.putStringArrayList(EXTRA_KEYS, keys);
        result.putStringArrayList(EXTRA_VALUES, values);
        return result;
    }

    private boolean writeOverrides(Properties properties) {
        FileOutputStream output = null;
        try {
            output = mOverridesFile.startWrite();
            properties.store(output, "Trebuchet icon override settings");
            mOverridesFile.finishWrite(output);
            return true;
        } catch (IOException error) {
            if (output != null) mOverridesFile.failWrite(output);
            return false;
        }
    }

    private static boolean isOverrideKey(String key) {
        return key != null && (key.startsWith("label:") || key.startsWith("icon:"))
                && key.length() > 6;
    }

    private static Bundle failure() {
        Bundle result = new Bundle();
        result.putBoolean(EXTRA_SUCCESS, false);
        return result;
    }

    private static void enforceModuleCaller(Context context) {
        if (Binder.getCallingUid() != context.getApplicationInfo().uid) {
            throw new SecurityException("Only the icon editor may update local settings");
        }
    }

    private static void enforceLauncherOrModuleCaller(Context context) {
        int callingUid = Binder.getCallingUid();
        if (callingUid == Process.myUid()) return;

        String[] packages = context.getPackageManager().getPackagesForUid(callingUid);
        if (packages == null || !Arrays.asList(packages).contains(TARGET_PACKAGE)) {
            throw new SecurityException("Only the icon editor or Trebuchet may read local settings");
        }
    }

    private static void enforceLauncherCaller(Context context) {
        int callingUid = Binder.getCallingUid();
        String[] packages = context.getPackageManager().getPackagesForUid(callingUid);
        if (packages == null || !Arrays.asList(packages).contains(TARGET_PACKAGE)) {
            throw new SecurityException("Only Trebuchet may access local icon files");
        }
    }

    private static String resolveFileName(Uri uri) throws FileNotFoundException {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority())) {
            throw new FileNotFoundException("Invalid icon URI");
        }

        List<String> segments = uri.getPathSegments();
        if (segments.size() != 2 || !"icons".equals(segments.get(0))) {
            throw new FileNotFoundException("Invalid icon path");
        }

        String fileName = segments.get(1);
        if (!ICON_FILE_NAME.matcher(fileName).matches()) {
            throw new FileNotFoundException("Invalid icon file name");
        }
        return fileName;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        Context context = getContext();
        if (context == null) throw new FileNotFoundException("Provider context is unavailable");

        enforceLauncherCaller(context);
        String fileName = resolveFileName(uri);
        File directory = new File(context.getFilesDir(), "icons");
        File file = new File(directory, fileName);

        if ("r".equals(mode)) {
            if (!file.isFile()) throw new FileNotFoundException("Icon does not exist");
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }

        // Used only to copy a legacy Remote File into local private storage.
        if ("w".equals(mode) || "wt".equals(mode)) {
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new FileNotFoundException("Unable to create icon storage directory");
            }
            return ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE
                            | ParcelFileDescriptor.MODE_WRITE_ONLY);
        }

        throw new FileNotFoundException("Unsupported icon access mode");
    }

    @Override
    public String getType(Uri uri) {
        try {
            resolveFileName(uri);
            return "image/png";
        } catch (FileNotFoundException ignored) {
            return null;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Icon provider does not support insert");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Icon provider does not support delete");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Icon provider does not support update");
    }
}
