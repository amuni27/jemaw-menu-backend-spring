package com.agafari.com.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.UUID;

/** AGF-S2-67: one recorded owner change (Flyway V27). Never updated; deleted only after 12 months (DB trigger). */
@Getter
@NoArgsConstructor
@Entity
@Immutable
@Table(name = "owner_activity_event")
public class OwnerActivityEvent {

    @Id
    @Column(name = "id", nullable = false, length = 36)
    private String id;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Column(name = "business_id", nullable = false)
    private String businessId;

    @Column(name = "actor_user_id", nullable = false)
    private String actorUserId;

    @Column(name = "actor_label", nullable = false)
    private String actorLabel;

    @Column(name = "action", nullable = false, length = 64)
    private String action;

    @Column(name = "target_type", length = 64)
    private String targetType;

    @Column(name = "target_id")
    private String targetId;

    @Column(name = "target_name")
    private String targetName;

    @Column(name = "old_value")
    private String oldValue;

    @Column(name = "new_value")
    private String newValue;

    public OwnerActivityEvent(Instant occurredAt, String businessId, String actorUserId, String actorLabel, String action,
                              String targetType, String targetId, String targetName, String oldValue, String newValue) {
        this.id = UUID.randomUUID().toString();
        this.occurredAt = occurredAt;
        this.businessId = businessId;
        this.actorUserId = actorUserId;
        this.actorLabel = cut(actorLabel);
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.targetName = cut(targetName);
        this.oldValue = cut(oldValue);
        this.newValue = cut(newValue);
    }

    /** A masked address can be a little longer than the address itself. */
    private static String cut(String value) {
        return value == null || value.length() <= 255 ? value : value.substring(0, 255);
    }
}
