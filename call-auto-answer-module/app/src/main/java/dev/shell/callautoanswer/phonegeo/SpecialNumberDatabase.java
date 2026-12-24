package dev.shell.callautoanswer.phonegeo;

import android.content.Context;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Exact-match local lookup for well-known service and business numbers.
 *
 * The compact index is memory-mapped on first eligible lookup. No SQLite
 * connection, HandlerThread, service, network request or background polling
 * is created. Calls are made on Dialer's existing call-log worker thread.
 */
public final class SpecialNumberDatabase {
    private static final String ASSET_PATH = "call_log_lookup/special_numbers.dat";
    private static final String DIRECTORY = "call_log_special_numbers";
    private static final String FILE_NAME = "special_numbers.dat";
    private static final int HEADER_SIZE = 12;
    private static final int INDEX_RECORD_SIZE = 24;
    private static final int KEY_WIDTH = 20;
    private static final int MAX_LABEL_LENGTH = 256;

    private static final Object LOAD_LOCK = new Object();
    private static final LruCache<String, String> RESULT_CACHE = new LruCache<>(256);
    private static volatile MappedByteBuffer database;
    private static int indexOffset;
    private static int indexCount;
    private static int dataStart;

    private SpecialNumberDatabase() {}

    /**
     * Fast eligibility check for a national number that has already been normalized.
     * Ordinary mobile numbers and area-coded landlines stay out of the special lookup.
     */
    private static boolean mayContainNormalized(String normalized) {
        if (normalized == null) {
            return false;
        }

        int length = normalized.length();

        // Ordinary area-coded landlines are handled by the native geo lookup,
        // with the optional geo database as fallback, not by the special-name database.
        if (length >= 10 && length <= 12 && normalized.charAt(0) == '0') {
            return false;
        }

        return length != 11;
    }

    /** Returns the known service/business label, or null when not indexed. */
    public static String lookup(Context context, String number, String moduleApkPath) {
        String normalized = normalize(number);
        if (normalized == null || context == null) {
            return null;
        }

        String cached = RESULT_CACHE.get(normalized);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }

        try {
            MappedByteBuffer data = getDatabase(context, moduleApkPath);
            int low = 0;
            int high = indexCount - 1;
            while (low <= high) {
                int middle = low + ((high - low) >>> 1);
                int position = indexOffset + middle * INDEX_RECORD_SIZE;
                int comparison = compareKey(data, position, normalized);
                // The index is ascending; compareKey returns query versus stored key.
                if (comparison < 0) {
                    high = middle - 1;
                } else if (comparison > 0) {
                    low = middle + 1;
                } else {
                    String label = readLabel(data, data.getInt(position + KEY_WIDTH));
                    RESULT_CACHE.put(normalized, label == null ? "" : label);
                    return label;
                }
            }

            RESULT_CACHE.put(normalized, "");
            return null;
        } catch (Throwable error) {
            
            return null;
        }
    }

    private static String normalize(String number) {
        if (number == null || number.isEmpty()) {
            return null;
        }

        // Short service numbers may be stored by Android in E.164 form
        // (for example +8610086). Strip China's country prefix before
        // checking the local short-code digits; the 11-digit-only rule
        // below cannot handle these short numbers.
        String input = number.trim();
        if (input.startsWith("+86")) {
            input = input.substring(3);
        } else if (input.startsWith("0086")) {
            input = input.substring(4);
        }

        // The common case is already plain digits. Filter it directly so normal
        // mobile and area-coded landline numbers avoid a temporary StringBuilder.
        if (isAsciiDigits(input)) {
            // Preserve support for unformatted numbers with an 86 country prefix.
            if (input.startsWith("86") && input.length() > 11) {
                input = input.substring(2);
            }
            return input.length() <= KEY_WIDTH && mayContainNormalized(input)
                    ? input : null;
        }

        StringBuilder digits = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == '+' || c == '-' || c == '(' || c == ')'
                    || c == ' ' || c == '\t' || c == '.' || c == '/') {
                // Ignore common presentation characters only.
            } else {
                return null;
            }
        }

        if (digits.length() == 0) {
            return null;
        }

        String value = digits.toString();
        if (value.startsWith("0086") && value.length() > 12) {
            value = value.substring(4);
        } else if (value.startsWith("86") && value.length() > 11) {
            value = value.substring(2);
        }
        return value.length() <= KEY_WIDTH && mayContainNormalized(value)
                ? value : null;
    }

    private static boolean isAsciiDigits(String value) {
        if (value.isEmpty()) {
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

    private static int compareKey(ByteBuffer data, int position, String key) {
        for (int i = 0; i < KEY_WIDTH; i++) {
            int stored = data.get(position + i) & 0xff;
            int queried = i < key.length() ? key.charAt(i) : 0;
            if (queried < stored) return -1;
            if (queried > stored) return 1;
            if (queried == 0) return 0;
        }
        return 0;
    }

    private static String readLabel(MappedByteBuffer data, int offset) {
        if (offset < dataStart || offset >= data.limit()) {
            return null;
        }

        int end = offset;
        int limit = Math.min(data.limit(), offset + MAX_LABEL_LENGTH);
        while (end < limit && data.get(end) != 0) {
            end++;
        }
        if (end == limit || end == offset) {
            return null;
        }

        byte[] bytes = new byte[end - offset];
        ByteBuffer duplicate = data.duplicate();
        duplicate.position(offset);
        duplicate.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static MappedByteBuffer getDatabase(Context context, String moduleApkPath)
            throws IOException {
        MappedByteBuffer current = database;
        if (current != null) return current;

        synchronized (LOAD_LOCK) {
            current = database;
            if (current != null) return current;

            File file = ensureDatabaseFile(context, moduleApkPath);
            try (RandomAccessFile input = new RandomAccessFile(file, "r");
                 FileChannel channel = input.getChannel()) {
                long size = channel.size();
                if (size < HEADER_SIZE) {
                    throw new IOException("Special-number database is truncated");
                }

                MappedByteBuffer mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, size);
                mapped.order(ByteOrder.LITTLE_ENDIAN);

                byte[] magic = new byte[4];
                for (int i = 0; i < magic.length; i++) magic[i] = mapped.get(i);
                int mappedOffset = mapped.getInt(4);
                int mappedCount = mapped.getInt(8);
                long mappedDataStart = (long) mappedOffset
                        + (long) mappedCount * INDEX_RECORD_SIZE;

                if (!"SN01".equals(new String(magic, StandardCharsets.US_ASCII))
                        || mappedOffset != HEADER_SIZE
                        || mappedCount <= 0 || mappedCount > 100_000
                        || mappedDataStart >= size) {
                    throw new IOException("Invalid special-number database header");
                }

                indexOffset = mappedOffset;
                indexCount = mappedCount;
                dataStart = (int) mappedDataStart;
                database = mapped;
                return mapped;
            }
        }
    }

    private static File ensureDatabaseFile(Context context, String moduleApkPath)
            throws IOException {
        File directory = new File(context.getFilesDir(), DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create special-number database directory");
        }

        File destination = new File(directory, FILE_NAME);
        if (isValidFile(destination)) return destination;

        File temporary = new File(directory, FILE_NAME + ".tmp");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Could not remove stale special-number database");
        }
        if (moduleApkPath == null || moduleApkPath.isEmpty()) {
            throw new IOException("LSPosed did not provide the module APK path");
        }

        try (ZipFile moduleApk = new ZipFile(moduleApkPath)) {
            ZipEntry entry = moduleApk.getEntry("assets/" + ASSET_PATH);
            if (entry == null || entry.getSize() <= HEADER_SIZE) {
                throw new IOException("Bundled special-number asset is missing");
            }

            try (InputStream input = moduleApk.getInputStream(entry);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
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

        if (!isValidFile(temporary)) {
            temporary.delete();
            throw new IOException("Bundled special-number asset failed validation");
        }
        if (destination.exists() && !destination.delete()) {
            temporary.delete();
            throw new IOException("Could not replace special-number database");
        }
        if (!temporary.renameTo(destination)) {
            temporary.delete();
            throw new IOException("Could not install special-number database");
        }
        return destination;
    }

    private static boolean isValidFile(File file) {
        if (!file.isFile() || file.length() <= HEADER_SIZE) return false;
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[HEADER_SIZE];
            input.readFully(header);
            String magic = new String(header, 0, 4, StandardCharsets.US_ASCII);
            int offset = (header[4] & 0xff)
                    | ((header[5] & 0xff) << 8)
                    | ((header[6] & 0xff) << 16)
                    | ((header[7] & 0xff) << 24);
            int count = (header[8] & 0xff)
                    | ((header[9] & 0xff) << 8)
                    | ((header[10] & 0xff) << 16)
                    | ((header[11] & 0xff) << 24);
            long dataOffset = (long) offset + (long) count * INDEX_RECORD_SIZE;
            return "SN01".equals(magic) && offset == HEADER_SIZE
                    && count > 0 && count <= 100_000
                    && dataOffset < file.length();
        } catch (IOException ignored) {
            return false;
        }
    }
}
