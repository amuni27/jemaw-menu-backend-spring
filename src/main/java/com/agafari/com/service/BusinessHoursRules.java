package com.agafari.com.service;

import com.agafari.com.dto.request.BusinessHourDto;
import com.agafari.com.enums.DayOfWeekEnum;
import com.agafari.com.exception.FieldValidationException;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * AGF-S2-39: the weekly business-hours rules, shared by registration and account settings. A closing time earlier than
 * the opening time means the next day (D1), and the whole shift belongs to the day it starts. Equal times are refused
 * (D2), and a shift may touch the next day's opening but not run past it (D3), also from Sunday into Monday.
 * Errors name the request field, e.g. {@code businessHours[4].endTime}. The registration and settings forms apply the
 * same rules and messages (frontend {@code utils/businessHours.ts}): change both together.
 */
public final class BusinessHoursRules {

    private static final String FIELD = "businessHours";
    private static final Pattern TIME = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
    private static final int DAYS_IN_WEEK = DayOfWeekEnum.values().length;

    private BusinessHoursRules() {
    }

    /** Refuses invalid hours with every problem found; the days are ignored when the restaurant is open 24/7. */
    public static void check(boolean open24_7, List<BusinessHourDto> hours) {
        if (open24_7) return;
        if (hours == null || hours.size() != DAYS_IN_WEEK || hours.stream().anyMatch(Objects::isNull)) {
            throw new FieldValidationException(Map.of(FIELD, "Send each day from Monday to Sunday once."));
        }

        Map<DayOfWeekEnum, BusinessHourDto> byDay = new EnumMap<>(DayOfWeekEnum.class);
        hours.forEach(h -> byDay.putIfAbsent(h.getDayOfWeek(), h));

        Map<String, String> errors = new LinkedHashMap<>();
        for (int i = 0; i < hours.size(); i++) {
            checkDay(FIELD + "[" + i + "]", hours.get(i), byDay, errors);
        }
        if (errors.isEmpty() && hours.stream().noneMatch(BusinessHourDto::isOpen)) {
            errors.put(FIELD, "Choose at least one open day, or select Open 24/7.");
        }
        if (!errors.isEmpty()) throw new FieldValidationException(errors);
    }

    private static void checkDay(String field, BusinessHourDto h, Map<DayOfWeekEnum, BusinessHourDto> byDay, Map<String, String> errors) {
        String day = name(h.getDayOfWeek());
        String start = h.getStartTime();
        String end = h.getEndTime();

        if (byDay.get(h.getDayOfWeek()) != h) {
            errors.put(field + ".dayOfWeek", day + " is listed more than once.");
            return;
        }
        if (!h.isOpen()) {
            if (start != null || end != null) {
                errors.put(field + (start != null ? ".startTime" : ".endTime"), day + " is closed, so it can't have times.");
            }
            return;
        }
        if (start == null || start.isBlank()) errors.put(field + ".startTime", "Enter an opening time for " + day + ".");
        else if (!isTime(start)) errors.put(field + ".startTime", "Use a time like 18:00.");
        if (end == null || end.isBlank()) errors.put(field + ".endTime", "Enter a closing time for " + day + ".");
        else if (!isTime(end)) errors.put(field + ".endTime", "Use a time like 18:00.");
        if (!isTime(start) || !isTime(end)) return;

        if (start.equals(end)) {
            errors.put(field + ".endTime", "Opening and closing times can't be the same.");
        } else if (end.compareTo(start) < 0) { // "HH:mm" sorts by time: closes the next day
            DayOfWeekEnum nextDay = DayOfWeekEnum.values()[(h.getDayOfWeek().ordinal() + 1) % DAYS_IN_WEEK];
            BusinessHourDto next = byDay.get(nextDay);
            if (next != null && next.isOpen() && isTime(next.getStartTime()) && end.compareTo(next.getStartTime()) > 0) {
                errors.put(field + ".endTime", day + "'s hours end at " + end + " on " + name(nextDay)
                        + ", after " + name(nextDay) + " opens at " + next.getStartTime() + ".");
            }
        }
    }

    private static boolean isTime(String value) {
        return value != null && TIME.matcher(value).matches();
    }

    /** "FRIDAY" → "Friday" */
    private static String name(DayOfWeekEnum day) {
        return day.name().charAt(0) + day.name().substring(1).toLowerCase();
    }
}
