package dev.shell.callautoanswer.phonegeo;

import android.content.Context;
import android.util.Log;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * On-demand, read-only China mobile-number location fallback.
 * The database is copied from this module's APK only after Dialer's native
 * geocoder has missed, then memory-mapped and binary-searched for this process.
 */
public final class PhoneGeoDatabase {
    private static final String TAG = "CallLogGeoDatabase";
    private static final String ASSET_PATH = "phone_geo/phone.dat";
    private static final String DATABASE_DIRECTORY = "call_log_geo";
    private static final String DATABASE_FILE_NAME = "phone.dat";
    private static final String DATABASE_VERSION = "2502";

    // These constants describe the bundled 2025-02 MIT dataset.
    private static final long DATABASE_LENGTH = 4_665_431L;
    private static final int INDEX_OFFSET = 10_100;
    private static final int INDEX_COUNT = 517_259;
    private static final int INDEX_RECORD_SIZE = 9;
    private static final int MAX_RECORD_LENGTH = 128;

    private static final Object LOAD_LOCK = new Object();
    private static final LruCache<String, String> RESULT_CACHE = new LruCache<>(256);
    private static final Set<String> COUNTRY_NAMES = buildCountryNames();
    private static volatile MappedByteBuffer database;
    private static int indexOffset;
    private static int indexCount;

    private PhoneGeoDatabase() {}

    /**
     * Returns the native result when it already contains a region. The local
     * database is consulted only for an empty/country-only result.
     */
    /** Returns true only when a mainland mobile number needs the supplemental lookup. */
    public static boolean needsSupplementalLookup(String number, String nativeDescription) {
        String nativeValue = nativeDescription == null ? "" : nativeDescription.trim();
        return isMainlandMobileNumber(number)
                && (nativeValue.isEmpty() || isCountryOnly(nativeValue));
    }

    public static String resolve(
            Context context,
            String number,
            String countryIso,
            String nativeDescription,
            String moduleApkPath) {
        String nativeValue = nativeDescription == null ? "" : nativeDescription.trim();
        if (!needsSupplementalLookup(number, nativeValue)) {
            return nativeValue.isEmpty() ? null : nativeValue;
        }
        if (context == null) {
            return nativeValue.isEmpty() ? null : nativeValue;
        }

        // Reuse prior supplemental results for this number within the Dialer process.
        // Empty strings are cached too, so repeated row binds do not repeat failed searches.
        String cached = RESULT_CACHE.get(number);
        if (cached != null) {
            return cached.isEmpty()
                    ? (nativeValue.isEmpty() ? null : nativeValue)
                    : cached;
        }

        try {
            String localValue = lookup(context, number, moduleApkPath);
            RESULT_CACHE.put(number, localValue == null ? "" : localValue);
            return localValue == null || localValue.isEmpty() ?
                    (nativeValue.isEmpty() ? null : nativeValue) : localValue;
        } catch (Throwable error) {
            Log.w(TAG, "Local phone-number database lookup failed", error);
            return nativeValue.isEmpty() ? null : nativeValue;
        }
    }

    private static Set<String> buildCountryNames() {
        Set<String> names = new HashSet<>();
        names.add("中国");
        names.add("中国大陆");
        names.add("china");
        names.add("people's republic of china");
        names.add("prc");
        Locale displayLocale = Locale.getDefault();
        for (String region : Locale.getISOCountries()) {
            String name = new Locale.Builder()
                    .setRegion(region)
                    .build()
                    .getDisplayCountry(displayLocale);
            if (!name.isEmpty()) {
                names.add(name.toLowerCase(Locale.ROOT));
            }
        }
        return Collections.unmodifiableSet(names);
    }

    private static boolean isCountryOnly(String value) {
        return value != null && COUNTRY_NAMES.contains(value.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isMainlandMobileNumber(String number) {
        if (number == null || number.length() != 11 || number.charAt(0) != '1') {
            return false;
        }
        for (int i = 0; i < number.length(); i++) {
            char digit = number.charAt(i);
            if (digit < '0' || digit > '9') {
                return false;
            }
        }
        return true;
    }

    private static String lookup(Context context, String number, String moduleApkPath) throws IOException {
        MappedByteBuffer data = getDatabase(context, moduleApkPath);
        int prefix = Integer.parseInt(number.substring(0, 7));
        int low = 0;
        int high = indexCount - 1;

        while (low <= high) {
            int middle = low + ((high - low) >>> 1);
            int position = indexOffset + middle * INDEX_RECORD_SIZE;
            int indexedPrefix = data.getInt(position);

            if (indexedPrefix < prefix) {
                low = middle + 1;
            } else if (indexedPrefix > prefix) {
                high = middle - 1;
            } else {
                int recordOffset = data.getInt(position + 4);
                return readRegion(data, recordOffset);
            }
        }
        return null;
    }

    private static MappedByteBuffer getDatabase(Context context, String moduleApkPath) throws IOException {
        MappedByteBuffer current = database;
        if (current != null) {
            return current;
        }

        synchronized (LOAD_LOCK) {
            current = database;
            if (current != null) {
                return current;
            }

            File file = ensureDatabaseFile(context, moduleApkPath);
            try (RandomAccessFile randomAccessFile = new RandomAccessFile(file, "r");
                 FileChannel channel = randomAccessFile.getChannel()) {
                if (channel.size() != DATABASE_LENGTH) {
                    throw new IOException("Unexpected phone database size");
                }
                MappedByteBuffer mapped = channel.map(
                        FileChannel.MapMode.READ_ONLY, 0, DATABASE_LENGTH);
                mapped.order(ByteOrder.LITTLE_ENDIAN);

                int mappedIndexOffset = mapped.getInt(4);
                int mappedIndexCount = (mapped.limit() - mappedIndexOffset)
                        / INDEX_RECORD_SIZE;
                if (!hasExpectedHeader(mapped, mapped.limit())
                        || mappedIndexOffset != INDEX_OFFSET
                        || mappedIndexCount != INDEX_COUNT
                        || (mapped.limit() - mappedIndexOffset) % INDEX_RECORD_SIZE != 0) {
                    throw new IOException("Invalid phone database header or index");
                }

                indexOffset = mappedIndexOffset;
                indexCount = mappedIndexCount;
                database = mapped;
                return mapped;
            }
        }
    }

    private static File ensureDatabaseFile(Context context, String moduleApkPath) throws IOException {
        File directory = new File(context.getFilesDir(), DATABASE_DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create phone database directory");
        }

        File destination = new File(directory, DATABASE_FILE_NAME);
        if (isCurrentDatabaseFile(destination)) {
            return destination;
        }

        File temporary = new File(directory, DATABASE_FILE_NAME + ".tmp");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Could not remove stale phone database temporary file");
        }

        if (moduleApkPath == null || moduleApkPath.isEmpty()) {
            throw new IOException("LSPosed did not provide the module APK path");
        }

        try (ZipFile moduleApk = new ZipFile(moduleApkPath)) {
            ZipEntry databaseEntry = moduleApk.getEntry("assets/" + ASSET_PATH);
            if (databaseEntry == null || databaseEntry.getSize() != DATABASE_LENGTH) {
                throw new IOException("Bundled phone database asset is missing or has an invalid size");
            }

            try (InputStream input = moduleApk.getInputStream(databaseEntry);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                }
                output.flush();
                output.getFD().sync();
            }
        } catch (IOException error) {
            temporary.delete();
            throw error;
        }

        if (!isCurrentDatabaseFile(temporary)) {
            temporary.delete();
            throw new IOException("Bundled phone database failed validation");
        }

        if (destination.exists() && !destination.delete()) {
            temporary.delete();
            throw new IOException("Could not replace outdated phone database");
        }
        if (!temporary.renameTo(destination)) {
            temporary.delete();
            throw new IOException("Could not install phone database");
        }
        return destination;
    }

    private static boolean isCurrentDatabaseFile(File file) {
        if (!file.isFile() || file.length() != DATABASE_LENGTH) {
            return false;
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[8];
            input.readFully(header);
            String version = new String(header, 0, 4, StandardCharsets.US_ASCII);
            int offset = (header[4] & 0xff)
                    | ((header[5] & 0xff) << 8)
                    | ((header[6] & 0xff) << 16)
                    | ((header[7] & 0xff) << 24);
            return DATABASE_VERSION.equals(version)
                    && offset == INDEX_OFFSET
                    && (file.length() - offset) / INDEX_RECORD_SIZE == INDEX_COUNT
                    && (file.length() - offset) % INDEX_RECORD_SIZE == 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean hasExpectedHeader(ByteBuffer data, int size) {
        byte[] version = new byte[4];
        for (int i = 0; i < version.length; i++) {
            version[i] = data.get(i);
        }
        return size == DATABASE_LENGTH
                && DATABASE_VERSION.equals(new String(version, StandardCharsets.US_ASCII));
    }

    private static String readRegion(MappedByteBuffer data, int recordOffset) {
        if (recordOffset < 8 || recordOffset >= indexOffset) {
            return null;
        }

        int end = recordOffset;
        int limit = Math.min(indexOffset, recordOffset + MAX_RECORD_LENGTH);
        while (end < limit && data.get(end) != 0) {
            end++;
        }
        if (end == limit) {
            return null;
        }

        byte[] recordBytes = new byte[end - recordOffset];
        ByteBuffer duplicate = data.duplicate();
        duplicate.position(recordOffset);
        duplicate.get(recordBytes);
        String[] fields = new String(recordBytes, StandardCharsets.UTF_8).split("\\|", 4);
        if (fields.length != 4) {
            return null;
        }

        String province = fields[0].trim();
        String city = fields[1].trim();
        if (province.isEmpty()) {
            return null;
        }
        if (city.isEmpty() || city.equals(province)) {
            return province;
        }
        return province + " " + city;
    }
}
