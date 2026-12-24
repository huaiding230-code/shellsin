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
    private static final LruCache<Integer, String> RESULT_CACHE = new LruCache<>(256);
    private static volatile MappedByteBuffer database;
    private static int indexOffset;
    private static int indexCount;

    private PhoneGeoDatabase() {}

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
        return resolveSupplemental(context, number, nativeValue, moduleApkPath);
    }

    /**
     * Resolves a number after the caller has already confirmed that a supplemental
     * lookup is needed. This avoids repeating the eligibility check in the geo hook.
     */
    public static String resolveEligible(
            Context context,
            String number,
            String countryIso,
            String nativeDescription,
            String moduleApkPath) {
        String nativeValue = nativeDescription == null ? "" : nativeDescription.trim();
        return resolveSupplemental(context, number, nativeValue, moduleApkPath);
    }

    private static String resolveSupplemental(
            Context context,
            String number,
            String nativeValue,
            String moduleApkPath) {
        if (context == null) {
            return nativeValue.isEmpty() ? null : nativeValue;
        }

        // The database index is keyed by the first seven digits, so numbers in the
        // same prefix share one cached result. Empty values cache misses as well.
        int prefix = getSevenDigitPrefix(number);
        if (prefix < 0) {
            return nativeValue.isEmpty() ? null : nativeValue;
        }
        String cached = RESULT_CACHE.get(prefix);
        if (cached != null) {
            return cached.isEmpty()
                    ? (nativeValue.isEmpty() ? null : nativeValue)
                    : cached;
        }

        try {
            String localValue = lookup(context, prefix, moduleApkPath);
            RESULT_CACHE.put(prefix, localValue == null ? "" : localValue);
            return localValue == null || localValue.isEmpty() ?
                    (nativeValue.isEmpty() ? null : nativeValue) : localValue;
        } catch (Throwable error) {
            
            return nativeValue.isEmpty() ? null : nativeValue;
        }
    }

    private static final class CountryNamesHolder {
        static final Set<String> NAMES = buildCountryNames();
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
        return value != null
                && CountryNamesHolder.NAMES.contains(value.trim().toLowerCase(Locale.ROOT));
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

    private static int getSevenDigitPrefix(String number) {
        if (number == null || number.length() < 7) {
            return -1;
        }
        int prefix = 0;
        for (int i = 0; i < 7; i++) {
            char digit = number.charAt(i);
            if (digit < '0' || digit > '9') {
                return -1;
            }
            prefix = prefix * 10 + (digit - '0');
        }
        return prefix;
    }

    private static String lookup(Context context, int prefix, String moduleApkPath)
            throws IOException {
        MappedByteBuffer data = getDatabase(context, moduleApkPath);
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
        return formatNativeLocation(province, city);
    }

    /**
     * Formats the supplemental database result using the same Chinese naming
     * convention as libphonenumber's native zh/86 geocoder data:
     * no separator, province suffixes, municipality names, and full
     * autonomous-prefecture/league names where applicable.
     */
    private static String formatNativeLocation(String province, String city) {
        String key = province + "|" + city;

        // Direct-administered municipalities use the municipality name alone.
        switch (province) {
            case "北京":
                return "北京市";
            case "天津":
                return "天津市";
            case "上海":
                return "上海市";
            case "重庆":
                if ("万州".equals(city)) return "重庆市万州区";
                if ("涪陵".equals(city)) return "重庆市涪陵区";
                if ("黔江".equals(city)) return "重庆市黔江区";
                return "重庆市";
            default:
                break;
        }

        // Native libphonenumber geocoding omits the full "自治区" suffix
        // for these five regions, so preserve its exact prefix convention.
        String provincePrefix;
        switch (province) {
            case "内蒙古":
            case "广西":
            case "宁夏":
            case "新疆":
            case "西藏":
                provincePrefix = province;
                break;
            default:
                provincePrefix = province + "省";
                break;
        }

        // Use the complete administrative names for autonomous prefectures,
        // autonomous leagues, and legacy regional names represented by this dataset.
        switch (key) {
            case "云南|文山": return provincePrefix + "文山壮族苗族自治州";
            case "云南|德宏": return provincePrefix + "德宏傣族景颇族自治州";
            case "云南|怒江": return provincePrefix + "怒江傈僳族自治州";
            case "云南|楚雄": return provincePrefix + "楚雄彝族自治州";
            case "云南|红河": return provincePrefix + "红河哈尼族彝族自治州";
            case "云南|西双版纳": return provincePrefix + "西双版纳傣族自治州";
            case "云南|迪庆": return provincePrefix + "迪庆藏族自治州";

            case "四川|凉山": return provincePrefix + "凉山彝族自治州";
            case "四川|甘孜": return provincePrefix + "甘孜藏族自治州";
            case "四川|阿坝": return provincePrefix + "阿坝藏族羌族自治州";

            case "吉林|延吉":
            case "吉林|延边":
                return provincePrefix + "延边朝鲜族自治州";

            case "甘肃|临夏": return provincePrefix + "临夏回族自治州";
            case "甘肃|甘南": return provincePrefix + "甘南藏族自治州";

            case "贵州|黔东南": return provincePrefix + "黔东南苗族侗族自治州";
            case "贵州|黔南": return provincePrefix + "黔南布依族苗族自治州";
            case "贵州|黔西南": return provincePrefix + "黔西南布依族苗族自治州";

            case "青海|海西": return provincePrefix + "海西蒙古族藏族自治州";
            case "青海|海北": return provincePrefix + "海北藏族自治州";
            case "青海|海南": return provincePrefix + "海南藏族自治州";
            case "青海|黄南": return provincePrefix + "黄南藏族自治州";
            case "青海|果洛": return provincePrefix + "果洛藏族自治州";
            case "青海|玉树": return provincePrefix + "玉树藏族自治州";

            case "新疆|伊犁": return provincePrefix + "伊犁哈萨克自治州";
            case "新疆|克孜勒苏":
            case "新疆|克州":
                return provincePrefix + "克孜勒苏柯尔克孜自治州";
            case "新疆|博尔塔拉":
            case "新疆|博州":
                return provincePrefix + "博尔塔拉蒙古自治州";
            case "新疆|巴音郭楞":
            case "新疆|巴州":
                return provincePrefix + "巴音郭楞蒙古自治州";
            case "新疆|昌吉": return provincePrefix + "昌吉回族自治州";
            case "新疆|吐鲁番": return provincePrefix + "吐鲁番地区";
            case "新疆|和田": return provincePrefix + "和田地区";
            case "新疆|喀什": return provincePrefix + "喀什地区";
            case "新疆|塔城": return provincePrefix + "塔城地区";
            case "新疆|阿勒泰": return provincePrefix + "阿勒泰地区";

            case "内蒙古|兴安":
            case "内蒙古|兴安盟":
                return provincePrefix + "兴安盟";
            case "内蒙古|锡林浩特":
            case "内蒙古|锡林郭勒":
            case "内蒙古|锡林郭勒盟":
                return provincePrefix + "锡林郭勒盟";
            case "内蒙古|阿拉善":
            case "内蒙古|阿拉善盟":
                return provincePrefix + "阿拉善盟";
            case "内蒙古|临河":
                return provincePrefix + "巴彦淖尔市";
            case "内蒙古|海拉尔":
                return provincePrefix + "呼伦贝尔市";
            case "内蒙古|集宁":
                return provincePrefix + "乌兰察布市";

            case "湖北|恩施": return provincePrefix + "恩施土家族苗族自治州";
            case "湖北|神农架": return provincePrefix + "神农架林区";

            case "西藏|日喀则": return provincePrefix + "日喀则地区";
            case "西藏|昌都": return provincePrefix + "昌都地区";
            case "西藏|林芝": return provincePrefix + "林芝地区";
            case "西藏|山南": return provincePrefix + "山南地区";
            case "西藏|那曲": return provincePrefix + "那曲地区";
            case "西藏|阿里": return provincePrefix + "阿里地区";

            case "云南|思茅":
                return provincePrefix + "普洱市";
            default:
                break;
        }

        if (city.isEmpty()) {
            return provincePrefix;
        }
        if (city.endsWith("市")
                || city.endsWith("州")
                || city.endsWith("盟")
                || city.endsWith("地区")
                || city.endsWith("林区")
                || city.endsWith("自治州")
                || city.endsWith("自治")) {
            return provincePrefix + city;
        }
        return provincePrefix + city + "市";
    }
}
