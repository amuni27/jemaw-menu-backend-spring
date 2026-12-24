package com.agafari.com.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/** AGF-S2-41: the guest menu palette one restaurant published (Flyway V24). No row means Agafari Classic. */
@Getter
@NoArgsConstructor
@Entity
@Table(name = "business_menu_palette")
public class BusinessMenuPalette {

    @Id
    @Column(name = "business_id", nullable = false, updatable = false)
    private String businessId;

    @Column(name = "palette", nullable = false, length = 32)
    private String palette;

    /** Null until first saved, so a first save is always an insert and two first saves at once can't overwrite each other. */
    @Version
    @Column(name = "row_version", nullable = false)
    private Long rowVersion;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "updated_by", nullable = false)
    private String updatedBy;

    public BusinessMenuPalette(String businessId) {
        this.businessId = businessId;
    }

    public void publish(String palette, Instant now, String userId) {
        this.palette = palette;
        this.updatedAt = now;
        this.updatedBy = userId;
    }
}
