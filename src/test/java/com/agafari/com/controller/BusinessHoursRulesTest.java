package com.agafari.com.controller;

import com.agafari.com.jpa.repository.BusinessHoursRepository;
import com.agafari.com.jpa.repository.BusinessRepository;
import com.agafari.com.support.AbstractIntegrationTest;
import com.agafari.com.support.TestDataFactory.Tenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AGF-S2-39: registration and account settings follow one set of business-hours rules. A closing time earlier than the
 * opening time means the next day (D1); equal times (D2) and shifts that overlap the next day's opening (D3) are refused
 * with an error on the field concerned. Every rule runs against both APIs.
 */
class BusinessHoursRulesTest extends AbstractIntegrationTest {

    private static final List<String> DAYS = List.of("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY");
    private static final String NO_OPEN_DAY = "Choose at least one open day, or select Open 24/7.";
    private static final String SAME_TIMES = "Opening and closing times can't be the same.";

    @Autowired private BusinessHoursRepository hoursRepo;
    @Autowired private BusinessRepository businessRepo;

    enum Api { REGISTRATION, SETTINGS }

    // ---------- requests ----------

    /** One day as JSON: null = closed, otherwise start and end (null inside = JSON null). */
    private static String day(String day, String[] times) {
        return "{\"dayOfWeek\":\"" + day + "\",\"isOpen\":" + (times != null) + ",\"startTime\":" + text(times, 0)
                + ",\"endTime\":" + text(times, 1) + "}";
    }

    private static String text(String[] times, int i) {
        return times == null || times[i] == null ? "null" : "\"" + times[i] + "\"";
    }

    /** "FRIDAY 18:00-02:00, SATURDAY 10:00-22:00"; "-" alone leaves both times out, "18:00-" the closing time. */
    private static List<String> week(String spec) {
        Map<String, String[]> open = new LinkedHashMap<>();
        for (String part : spec.isBlank() ? new String[0] : spec.split(", ")) {
            String[] words = part.split(" ");
            open.put(words[0], Arrays.stream(words[1].split("-", -1)).map(t -> t.isEmpty() ? null : t).toArray(String[]::new));
        }
        return DAYS.stream().map(d -> day(d, open.get(d))).collect(Collectors.toCollection(ArrayList::new));
    }

    private ResultActions send(Api api, Tenant owner, List<String> days) throws Exception {
        String hours = "\"open24_7\":false,\"businessHours\":[" + String.join(",", days) + "]";
        if (api == Api.SETTINGS) {
            return mockMvc.perform(patch("/api/business/{id}/hours", owner.businessId()).header("Authorization", data.bearer(owner))
                    .contentType(MediaType.APPLICATION_JSON).content("{" + hours + "}"));
        }
        return mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content("""
                {"fullName":"Late Owner","email":"late.owner@test.agafari.local","password":"Str0ng!Pass","businessName":"Late Bar",
                 "businessPhone":"+251911000222","customSubdomain":"late-bar","locationUrl":"https://maps.app.goo.gl/TestCafe1",%s}""".formatted(hours)));
    }

    private Tenant ownerFor(Api api) {
        if (api == Api.REGISTRATION) return null;
        Tenant owner = data.tenant("alpha");
        data.hours(owner); // every day 09:00-17:00
        return owner;
    }

    /** What is stored, Monday first, e.g. "FRIDAY 18:00-02:00"; closed days are left out. */
    private List<String> stored(Api api, Tenant owner) {
        String id = api == Api.SETTINGS ? owner.businessId()
                : businessRepo.findAll().stream().filter(b -> b.getName().equals("Late Bar")).findFirst().orElseThrow().getId();
        return hoursRepo.findAll().stream().filter(h -> h.getBusiness().getId().equals(id) && h.isOpen())
                .sorted(java.util.Comparator.comparing(h -> h.getDayOfWeek().ordinal()))
                .map(h -> h.getDayOfWeek() + " " + h.getStartTime() + "-" + h.getEndTime()).toList();
    }

    // ---------- accepted (AC1, AC3, AC4) ----------

    static Stream<org.junit.jupiter.params.provider.Arguments> accepted() {
        return onBothApis(
                "FRIDAY 18:00-02:00",                              // matrix 1
                "FRIDAY 18:00-00:00",                              // 2: closes at midnight
                "FRIDAY 18:00-23:59",                              // 3
                "FRIDAY 00:00-23:59",                              // 5
                "SATURDAY 18:00-02:00",                            // 6: Sunday is closed
                "FRIDAY 18:00-02:00, SATURDAY 10:00-22:00",        // 7
                "FRIDAY 18:00-02:00, SATURDAY 02:00-10:00",        // 10: the shifts touch
                "MONDAY 02:00-10:00, SUNDAY 18:00-02:00",          // 10, across the week
                "FRIDAY 18:00-17:00",                              // 12
                "FRIDAY 18:00-00:00, SATURDAY 00:00-12:00",
                "MONDAY 18:00-02:00, TUESDAY 18:00-02:00, WEDNESDAY 18:00-02:00, THURSDAY 18:00-02:00, FRIDAY 18:00-02:00, SATURDAY 18:00-02:00, SUNDAY 18:00-02:00");
    }

    private static Stream<org.junit.jupiter.params.provider.Arguments> onBothApis(String... specs) {
        return Arrays.stream(Api.values()).flatMap(api -> Arrays.stream(specs)
                .map(spec -> org.junit.jupiter.params.provider.Arguments.of(api, spec)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("accepted")
    void validHoursAreStoredExactly(Api api, String spec) throws Exception {
        Tenant owner = ownerFor(api);
        send(api, owner, week(spec)).andExpect(status().is2xxSuccessful());
        assertThat(stored(api, owner)).containsExactly(spec.split(", "));
    }

    @Test
    void overnightHoursReachTheOwnerAndTheGuestUnchanged() throws Exception {
        Tenant owner = ownerFor(Api.SETTINGS);
        send(Api.SETTINGS, owner, week("FRIDAY 18:00-02:00")).andExpect(status().isOk());

        mockMvc.perform(get("/api/business/{id}/hours", owner.businessId()).header("Authorization", data.bearer(owner)))
                .andExpect(jsonPath("$", hasSize(7)))
                .andExpect(jsonPath("$[?(@.dayOfWeek=='FRIDAY')].startTime").value("18:00"))
                .andExpect(jsonPath("$[?(@.dayOfWeek=='FRIDAY')].endTime").value("02:00"));
        mockMvc.perform(get("/venue/{id}/menu", owner.businessId()))
                .andExpect(jsonPath("$.business.hours", hasSize(7)))
                .andExpect(jsonPath("$.business.hours[4].dayOfWeek").value("FRIDAY"))
                .andExpect(jsonPath("$.business.hours[4].startTime").value("18:00"))
                .andExpect(jsonPath("$.business.hours[4].endTime").value("02:00"))
                .andExpect(jsonPath("$.business.hours[5].isOpen").value(false));
    }

    // ---------- refused, on the field concerned (AC4, AC5) ----------

    private record Refusal(String spec, String field, String message) {
    }

    private static final List<Refusal> REFUSALS = List.of(
            new Refusal("FRIDAY 09:00-09:00", "businessHours[4].endTime", SAME_TIMES),                              // matrix 4
            new Refusal("FRIDAY 00:00-00:00", "businessHours[4].endTime", SAME_TIMES),
            new Refusal("FRIDAY 18:00-04:00, SATURDAY 03:00-22:00", "businessHours[4].endTime",                      // 9
                    "Friday's hours end at 04:00 on Saturday, after Saturday opens at 03:00."),
            new Refusal("MONDAY 01:00-09:00, SUNDAY 18:00-02:00", "businessHours[6].endTime",                        // 11
                    "Sunday's hours end at 02:00 on Monday, after Monday opens at 01:00."),
            new Refusal("FRIDAY 18:00-00:01, SATURDAY 00:00-12:00", "businessHours[4].endTime",
                    "Friday's hours end at 00:01 on Saturday, after Saturday opens at 00:00."),
            new Refusal("FRIDAY -22:00", "businessHours[4].startTime", "Enter an opening time for Friday."),
            new Refusal("FRIDAY 18:00-", "businessHours[4].endTime", "Enter a closing time for Friday."),
            new Refusal("FRIDAY 18:00-24:00", "businessHours[4].endTime", "Use a time like 18:00."),
            new Refusal("FRIDAY 6pm-22:00", "businessHours[4].startTime", "Use a time like 18:00."),
            new Refusal("", "businessHours", NO_OPEN_DAY));

    static Stream<org.junit.jupiter.params.provider.Arguments> refused() {
        return onBothApis(REFUSALS.stream().map(Refusal::spec).toArray(String[]::new));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("refused")
    void invalidHoursNameTheFieldAndChangeNothing(Api api, String spec) throws Exception {
        Refusal expected = REFUSALS.stream().filter(r -> r.spec().equals(spec)).findFirst().orElseThrow();
        Tenant owner = ownerFor(api);
        expectRefused(api, owner, week(spec), expected.field(), expected.message());
    }

    private void expectRefused(Api api, Tenant owner, List<String> days, String field, String message) throws Exception {
        long rows = hoursRepo.count();
        long restaurants = businessRepo.count();
        send(api, owner, days).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors", hasSize(1)))
                .andExpect(jsonPath("$.fieldErrors[0].field").value(field))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(message));
        assertThat(hoursRepo.count()).isEqualTo(rows);
        assertThat(businessRepo.count()).isEqualTo(restaurants);
        if (api == Api.SETTINGS) {
            assertThat(stored(api, owner)).containsExactly(DAYS.stream().map(d -> d + " 09:00-17:00").toArray(String[]::new));
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void aDayListedTwiceIsRefused(Api api) throws Exception {
        List<String> days = week("FRIDAY 18:00-22:00");
        days.set(6, day("FRIDAY", new String[]{"10:00", "12:00"})); // instead of Sunday
        expectRefused(api, ownerFor(api), days, "businessHours[6].dayOfWeek", "Friday is listed more than once.");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void aMissingDayIsRefused(Api api) throws Exception {
        List<String> days = week("FRIDAY 18:00-22:00");
        days.remove(6);
        expectRefused(api, ownerFor(api), days, "businessHours", "Send each day from Monday to Sunday once.");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void anEmptyEntryIsRefusedNotAServerError(Api api) throws Exception {
        List<String> days = week("FRIDAY 18:00-22:00");
        days.set(6, "null");
        expectRefused(api, ownerFor(api), days, "businessHours", "Send each day from Monday to Sunday once.");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void aClosedDayWithTimesIsRefused(Api api) throws Exception {
        List<String> days = week("FRIDAY 18:00-22:00");
        days.set(6, "{\"dayOfWeek\":\"SUNDAY\",\"isOpen\":false,\"startTime\":\"10:00\",\"endTime\":null}");
        expectRefused(api, ownerFor(api), days, "businessHours[6].startTime", "Sunday is closed, so it can't have times.");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void everyProblemIsReportedAtOnceInRequestOrder(Api api) throws Exception {
        send(api, ownerFor(api), week("MONDAY 09:00-09:00, WEDNESDAY -, SATURDAY 18:00-04:00, SUNDAY 03:00-12:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[*].field").value(org.hamcrest.Matchers.contains("businessHours[0].endTime",
                        "businessHours[2].startTime", "businessHours[2].endTime", "businessHours[5].endTime")));
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    void theErrorFollowsTheDayWhateverTheRequestOrder(Api api) throws Exception {
        List<String> days = week("MONDAY 01:00-09:00, SUNDAY 18:00-02:00");
        java.util.Collections.reverse(days); // Sunday first
        expectRefused(api, ownerFor(api), days, "businessHours[0].endTime",
                "Sunday's hours end at 02:00 on Monday, after Monday opens at 01:00.");
    }

    // ---------- unchanged behaviour ----------

    @Test
    void open24HoursStillNeedsNoDays() throws Exception {
        Tenant owner = ownerFor(Api.SETTINGS);
        mockMvc.perform(patch("/api/business/{id}/hours", owner.businessId()).header("Authorization", data.bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"open24_7\":true,\"businessHours\":[]}"))
                .andExpect(status().isOk());
        assertThat(stored(Api.SETTINGS, owner)).hasSize(7).allMatch(row -> row.endsWith("null-null"));
    }

    @Test
    void anotherOwnerIsRefusedBeforeTheHoursAreChecked() throws Exception {
        Tenant owner = ownerFor(Api.SETTINGS);
        Tenant other = data.tenant("bravo");
        for (String spec : List.of("FRIDAY 18:00-02:00", "FRIDAY 09:00-09:00")) {
            mockMvc.perform(patch("/api/business/{id}/hours", owner.businessId()).header("Authorization", data.bearer(other))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"open24_7\":false,\"businessHours\":[" + String.join(",", week(spec)) + "]}"))
                    .andExpect(status().isForbidden());
        }
        assertThat(stored(Api.SETTINGS, owner)).hasSize(7).allMatch(row -> row.endsWith("09:00-17:00"));
    }
}
