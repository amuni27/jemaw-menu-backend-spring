package com.agafari.com.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** AGF-S2-69: a Super Admin's second sign-in step (Flyway V28). Without {@code secretEncrypted} it isn't set up. */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "admin_two_step")
public class AdminTwoStep {

    @Id
    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "secret_encrypted")
    private String secretEncrypted;

    @Column(name = "set_up_at")
    private Instant setUpAt;

    /** The 30-second step of the last accepted code: that code and every earlier one are refused. */
    @Column(name = "last_used_step", nullable = false)
    private long lastUsedStep;

    /** The emergency reset already ran for the setting that is still present, so a restart doesn't repeat it. */
    @Column(name = "reset_done", nullable = false)
    private boolean resetDone;

    public AdminTwoStep(String userId) {
        this.userId = userId;
    }

    public boolean isSetUp() {
        return secretEncrypted != null;
    }
}
