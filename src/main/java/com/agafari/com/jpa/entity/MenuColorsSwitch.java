package com.agafari.com.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;

import java.time.Instant;

/** AGF-S2-62: the Super Admin's switch for menu colors (Flyway V25). One row for the platform; none means off. */
@Getter
@Entity
@Table(name = "menu_colors_switch")
public class MenuColorsSwitch {

    public static final int ID = 1;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Integer id = ID;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    /** Null until first saved, so a first save is always an insert and two first saves at once can't overwrite each other. */
    @Version
    @Column(name = "row_version", nullable = false)
    private Long rowVersion;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "updated_by", nullable = false)
    private String updatedBy;

    public void turn(boolean on, Instant now, String adminId) {
        this.enabled = on;
        this.updatedAt = now;
        this.updatedBy = adminId;
    }
}
