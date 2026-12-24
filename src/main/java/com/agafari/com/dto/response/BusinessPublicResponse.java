package com.agafari.com.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.util.List;

@Data
@Builder
public class BusinessPublicResponse {
    private String id;
    private String name;
    private String businessPhone;
    private String streetAddress;
    private String city;
    private String state;
    private String zipcode;
    private String customSubdomain;
    private boolean open24_7;
    /** AGF-S2-02 */
    private String currency;
    /** AGF-S2-01: public logo URL, or null (the guest menu then shows the initials) */
    private String logoUrl;

    /** AGF-S2-12: the stored, validated Google Maps link ("Get Directions"); null = none */
    private String locationUrl;
    /** AGF-S2-12 CR1: ET or US */
    private String country;
    /** AGF-S2-03: weekly opening hours, Monday first; empty when none are stored */
    private List<PublicBusinessHoursResponse> hours;
    /** AGF-S2-03 / S2-26: the restaurant's IANA time zone for its hours (Ethiopia: Africa/Addis_Ababa) */
    private String timeZone;
    /** AGF-S2-41: the published palette's name; left out for Agafari Classic, so that response stays as it was */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String menuPalette;
}
