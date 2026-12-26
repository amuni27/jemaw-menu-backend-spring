package com.agafari.com.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** AGF-S2-69: the keyed hash of one backup code (Flyway V28). */
@Getter
@NoArgsConstructor
@Entity
@Table(name = "admin_backup_code")
public class AdminBackupCode {

    @Id
    @Column(name = "id", nullable = false, length = 36)
    private String id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "code_hash", nullable = false, length = 64)
    private String codeHash;

    @Column(name = "used_at")
    private Instant usedAt;

    public AdminBackupCode(String userId, String codeHash) {
        this.id = UUID.randomUUID().toString();
        this.userId = userId;
        this.codeHash = codeHash;
    }
}
