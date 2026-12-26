package com.agafari.com.jpa.repository;

import com.agafari.com.jpa.entity.AdminBackupCode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

/** AGF-S2-69 */
public interface AdminBackupCodeRepository extends JpaRepository<AdminBackupCode, String> {

    int countByUserIdAndUsedAtIsNull(String userId);

    /** Uses up a code; returns 1 if it existed and was unused, otherwise 0. */
    @Modifying(flushAutomatically = true)
    @Query("update AdminBackupCode c set c.usedAt = :now where c.userId = :userId and c.codeHash = :hash and c.usedAt is null")
    int use(@Param("userId") String userId, @Param("hash") String hash, @Param("now") Instant now);

    @Modifying(flushAutomatically = true)
    @Query("delete from AdminBackupCode c where c.userId = :userId")
    void deleteAllOf(@Param("userId") String userId);
}
