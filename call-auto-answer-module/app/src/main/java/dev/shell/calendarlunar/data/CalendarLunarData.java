package dev.shell.calendarlunar.data;

import com.nlf.calendar.Holiday;
import com.nlf.calendar.Lunar;
import com.nlf.calendar.Solar;
import com.nlf.calendar.util.HolidayUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Offline calendar text provider. No Android services, I/O, or network access. */
public final class CalendarLunarData {
    private static final int FORMAT_LUNAR_LONG = 0x00001;
    private static final int FORMAT_LUNAR_SHORT = 0x00002;
    private static final int FORMAT_ONE_FESTIVAL = 0x00004;
    private static final int FORMAT_MULTI_FESTIVAL = 0x00008;
    private static final int FORMAT_ANIMAL = 0x00010;

    private static final int MONTH_GRID_FESTIVAL_LINE_CODE_POINTS = 5;
    private static final int MAX_INFO_CACHE = 512;
    private static final int MAX_HOLIDAY_YEAR_CACHE = 6;

    private static final LinkedHashMap<Long, DayInfo> INFO_CACHE =
            new LinkedHashMap<Long, DayInfo>(MAX_INFO_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, DayInfo> eldest) {
                    return size() > MAX_INFO_CACHE;
                }
            };

    private static final LinkedHashMap<Integer, Map<Integer, Holiday>> HOLIDAY_CACHE =
            new LinkedHashMap<Integer, Map<Integer, Holiday>>(
                    MAX_HOLIDAY_YEAR_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<Integer, Map<Integer, Holiday>> eldest) {
                    return size() > MAX_HOLIDAY_YEAR_CACHE;
                }
            };

    private CalendarLunarData() {
    }

    public static String get(int year, int zeroBasedMonth, int day, int format,
            boolean showLunarBeforeFestival, ArrayList<String> output) {
        if (year < 1 || zeroBasedMonth < 0 || zeroBasedMonth > 11
                || day < 1 || day > 31 || format < FORMAT_LUNAR_LONG) {
            return null;
        }

        DayInfo info = getCachedInfo(year, zeroBasedMonth, day, format,
                showLunarBeforeFestival);
        if (output != null) {
            output.clear();
            for (String line : info.displayLines) {
                output.add(line);
            }
        }
        return info.text.isEmpty() ? null : info.text;
    }

    private static synchronized DayInfo getCachedInfo(int year, int month, int day,
            int format, boolean showLunarBeforeFestival) {
        long key = (((long) year * 10000L + (long) (month + 1) * 100L + day) << 32)
                | (((long) format << 1) | (showLunarBeforeFestival ? 1L : 0L));
        DayInfo cached = INFO_CACHE.get(key);
        if (cached != null) {
            return cached;
        }

        DayInfo generated = createInfo(year, month + 1, day, format,
                showLunarBeforeFestival);
        INFO_CACHE.put(key, generated);
        return generated;
    }

    private static DayInfo createInfo(int year, int month, int day, int format,
            boolean showLunarBeforeFestival) {
        Solar solar = Solar.fromYmd(year, month, day);
        Lunar lunar = solar.getLunar();

        List<String> festivals = new ArrayList<>(5);
        if ((format & (FORMAT_ONE_FESTIVAL | FORMAT_MULTI_FESTIVAL)) != 0) {
            addUnique(festivals, solar.getFestivals());
            addUnique(festivals, lunar.getFestivals());

            String jieQi = lunar.getJieQi();
            if (jieQi != null && !jieQi.isEmpty() && !festivals.contains(jieQi)) {
                festivals.add(jieQi);
            }
        }

        List<String> lines = new ArrayList<>(5);
        List<String> displayLines = new ArrayList<>(5);
        boolean hasFestival = !festivals.isEmpty();
        boolean wrapMonthGridFestivals =
                (format & FORMAT_LUNAR_SHORT) != 0
                        && (format & FORMAT_MULTI_FESTIVAL) != 0;

        if (showLunarBeforeFestival || !hasFestival || wrapMonthGridFestivals) {
            if ((format & FORMAT_LUNAR_LONG) != 0
                    || (format & FORMAT_LUNAR_SHORT) != 0) {
                // Etar's month grid requests SHORT, but still needs the lunar month.
                String lunarLabel = lunar.getMonthInChinese() + "月" + lunar.getDayInChinese();
                lines.add(lunarLabel);
                displayLines.add(lunarLabel);
            }
        }

        if ((format & FORMAT_ONE_FESTIVAL) != 0) {
            if (!festivals.isEmpty()) {
                addFestivalLine(lines, displayLines, festivals.get(0),
                        wrapMonthGridFestivals);
            }
        } else if ((format & FORMAT_MULTI_FESTIVAL) != 0) {
            for (String festival : festivals) {
                addFestivalLine(lines, displayLines, festival, wrapMonthGridFestivals);
            }
        }

        if ((format & FORMAT_ANIMAL) != 0) {
            String animal = lunar.getYearShengXiao();
            lines.add(animal);
            displayLines.add(animal);
        }

        Holiday holiday = getHoliday(year, month, day);
        if (holiday != null && holiday.isWork()) {
            lines.add("班");
            displayLines.add("班");
        } else if (holiday != null || solar.getWeek() == 0 || solar.getWeek() == 6) {
            lines.add("休");
            displayLines.add("休");
        }

        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            if (line == null || line.isEmpty()) {
                continue;
            }
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(line);
        }
        return new DayInfo(displayLines.toArray(new String[0]), text.toString());
    }

    private static void addFestivalLine(List<String> lines, List<String> displayLines,
            String festival, boolean wrapForMonthGrid) {
        if (festival == null || festival.isEmpty() || lines.contains(festival)) {
            return;
        }
        lines.add(festival);
        if (wrapForMonthGrid) {
            addWrappedDisplayLine(displayLines, festival);
        } else {
            displayLines.add(festival);
        }
    }

    private static void addWrappedDisplayLine(List<String> target, String value) {
        int codePointCount = value.codePointCount(0, value.length());
        if (codePointCount <= MONTH_GRID_FESTIVAL_LINE_CODE_POINTS) {
            target.add(value);
            return;
        }

        int lineCount = (codePointCount + MONTH_GRID_FESTIVAL_LINE_CODE_POINTS - 1)
                / MONTH_GRID_FESTIVAL_LINE_CODE_POINTS;
        int baseLength = codePointCount / lineCount;
        int extraCharacters = codePointCount % lineCount;
        int offset = 0;
        for (int line = 0; line < lineCount; line++) {
            int lineLength = baseLength + (line < extraCharacters ? 1 : 0);
            int end = value.offsetByCodePoints(offset, lineLength);
            target.add(value.substring(offset, end));
            offset = end;
        }
    }

    private static void addUnique(List<String> target, List<String> source) {
        for (String value : source) {
            if (value != null && !value.isEmpty() && !target.contains(value)) {
                target.add(value);
            }
        }
    }

    private static synchronized Holiday getHoliday(int year, int month, int day) {
        Map<Integer, Holiday> days = HOLIDAY_CACHE.get(year);
        if (days == null) {
            days = new HashMap<>();
            for (Holiday holiday : HolidayUtil.getHolidays(year)) {
                String date = holiday.getDay();
                if (date != null && date.length() == 10) {
                    int monthDay = Integer.parseInt(date.substring(5, 7)) * 100
                            + Integer.parseInt(date.substring(8, 10));
                    days.put(monthDay, holiday);
                }
            }
            HOLIDAY_CACHE.put(year, days);
        }
        return days.get(month * 100 + day);
    }

    private static final class DayInfo {
        final String[] displayLines;
        final String text;

        DayInfo(String[] displayLines, String text) {
            this.displayLines = displayLines;
            this.text = text;
        }
    }
}