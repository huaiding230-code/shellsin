package dev.shell.callautoanswer.data;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lazy reader for jieeit/phone's local phone.dat database.
 *
 * The data is opened from this module's APK only when a custom call-log
 * display number needs a location lookup.
 */
public final class PhoneGeoDatabase {
    private static final Object LOCK = new Object();
    private static volatile PhoneGeoDatabase instance;
    private static volatile boolean loadAttempted;

    private final byte[] data;
    private final int recordCount;
    private final int indexOffset;
    private final int entrySize;
    private final String[] provinces;
    private final String[] cities;

    private PhoneGeoDatabase(
            byte[] data,
            int recordCount,
            int indexOffset,
            int entrySize,
            String[] provinces,
            String[] cities) {
        this.data = data;
        this.recordCount = recordCount;
        this.indexOffset = indexOffset;
        this.entrySize = entrySize;
        this.provinces = provinces;
        this.cities = cities;
    }

    public static String lookup(String moduleApkPath, String number) {
        String prefix = phonePrefix(number);
        if (prefix == null) {
            return null;
        }

        PhoneGeoDatabase database = getInstance(moduleApkPath);
        return database == null ? null : database.find(Integer.parseInt(prefix));
    }

    private static PhoneGeoDatabase getInstance(String moduleApkPath) {
        PhoneGeoDatabase current = instance;
        if (current != null || loadAttempted) {
            return current;
        }

        synchronized (LOCK) {
            if (instance != null || loadAttempted) {
                return instance;
            }
            loadAttempted = true;
            try {
                instance = loadFromApk(moduleApkPath);
            } catch (Throwable ignored) {
                instance = null;
            }
            return instance;
        }
    }

    private static PhoneGeoDatabase loadFromApk(String moduleApkPath) throws IOException {
        if (moduleApkPath == null || moduleApkPath.isEmpty()) {
            throw new IOException("Module APK path is empty");
        }

        byte[] bytes;
        try (ZipFile apk = new ZipFile(moduleApkPath)) {
            ZipEntry entry = apk.getEntry("assets/phone.dat");
            if (entry == null) {
                throw new IOException("phone.dat is missing from module APK");
            }
            try (InputStream input = apk.getInputStream(entry);
                    ByteArrayOutputStream output = new ByteArrayOutputStream(
                            (int) Math.min(entry.getSize(), 8L * 1024L * 1024L))) {
                byte[] buffer = new byte[32 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                }
                bytes = output.toByteArray();
            }
        }

        if (bytes.length < 36
                || bytes[0] != 'J'
                || bytes[1] != 'P'
                || bytes[2] != 'H'
                || bytes[3] != 'N') {
            throw new IOException("Invalid phone.dat header");
        }

        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int version = Short.toUnsignedInt(buffer.getShort(4));
        if (version != 2 && version != 3) {
            throw new IOException("Unsupported phone.dat version: " + version);
        }

        long recordCountLong = Integer.toUnsignedLong(buffer.getInt(8));
        long indexOffsetLong = Integer.toUnsignedLong(buffer.getInt(12));
        long indexLengthLong = Integer.toUnsignedLong(buffer.getInt(16));
        long dictionaryOffsetLong = Integer.toUnsignedLong(buffer.getInt(20));
        long dictionaryLengthLong = Integer.toUnsignedLong(buffer.getInt(24));
        long cityCountLong = Integer.toUnsignedLong(buffer.getInt(28));

        int entrySize = version == 2 ? 10 : 12;
        if (recordCountLong <= 0 || recordCountLong > Integer.MAX_VALUE
                || cityCountLong <= 0 || cityCountLong > Integer.MAX_VALUE
                || indexOffsetLong > bytes.length
                || dictionaryOffsetLong > bytes.length
                || dictionaryLengthLong > bytes.length
                || indexLengthLong != recordCountLong * entrySize
                || indexOffsetLong + indexLengthLong > bytes.length
                || dictionaryOffsetLong + dictionaryLengthLong > bytes.length) {
            throw new IOException("Invalid phone.dat section bounds");
        }

        int cityCount = (int) cityCountLong;
        String[] provinces = new String[cityCount];
        String[] cities = new String[cityCount];

        int cursor = (int) dictionaryOffsetLong;
        int dictionaryEnd = cursor + (int) dictionaryLengthLong;
        for (int i = 0; i < cityCount; i++) {
            int provinceLength = readUnsignedShort(bytes, cursor, dictionaryEnd);
            cursor += 2;
            provinces[i] = readUtf8(bytes, cursor, provinceLength, dictionaryEnd);
            cursor += provinceLength;

            int cityLength = readUnsignedShort(bytes, cursor, dictionaryEnd);
            cursor += 2;
            cities[i] = readUtf8(bytes, cursor, cityLength, dictionaryEnd);
            cursor += cityLength;
        }
        if (cursor != dictionaryEnd) {
            throw new IOException("Unexpected bytes after phone.dat city dictionary");
        }

        return new PhoneGeoDatabase(
                bytes,
                (int) recordCountLong,
                (int) indexOffsetLong,
                entrySize,
                provinces,
                cities);
    }

    private String find(int prefix) {
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int low = 0;
        int high = recordCount - 1;

        while (low <= high) {
            int middle = (low + high) >>> 1;
            int offset = indexOffset + middle * entrySize;
            long storedPrefix = Integer.toUnsignedLong(buffer.getInt(offset));

            if (storedPrefix == prefix) {
                long cityIdLong = Integer.toUnsignedLong(buffer.getInt(offset + 4));
                if (cityIdLong >= provinces.length) {
                    return null;
                }
                int cityId = (int) cityIdLong;
                String province = provinces[cityId];
                String city = cities[cityId];

                if (province == null || province.isEmpty()) {
                    return city;
                }
                if (city == null || city.isEmpty() || province.equals(city)) {
                    return province;
                }
                return province + " · " + city;
            }

            if (storedPrefix < prefix) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return null;
    }

    private static String phonePrefix(String number) {
        if (number == null || number.isEmpty()) {
            return null;
        }

        StringBuilder digits = new StringBuilder(number.length());
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }

        String value = digits.toString();
        if (value.startsWith("0086") && value.length() == 15) {
            value = value.substring(4);
        } else if (value.startsWith("86") && value.length() == 13) {
            value = value.substring(2);
        }

        if (value.length() != 11 || value.charAt(0) != '1') {
            return null;
        }

        return value.substring(0, 7);
    }

    private static int readUnsignedShort(byte[] bytes, int offset, int limit)
            throws IOException {
        if (offset < 0 || offset + 2 > limit) {
            throw new IOException("Corrupt phone.dat dictionary length");
        }
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
    }

    private static String readUtf8(byte[] bytes, int offset, int length, int limit)
            throws IOException {
        if (length < 0 || offset < 0 || offset + length > limit) {
            throw new IOException("Corrupt phone.dat dictionary text");
        }
        return new String(bytes, offset, length, StandardCharsets.UTF_8);
    }
}
