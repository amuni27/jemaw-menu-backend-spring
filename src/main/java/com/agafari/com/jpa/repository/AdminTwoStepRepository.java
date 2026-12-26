package com.agafari.com.jpa.repository;

import com.agafari.com.jpa.entity.AdminTwoStep;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** AGF-S2-69 */
public interface AdminTwoStepRepository extends JpaRepository<AdminTwoStep, String> {

    /** Ends every emergency reset except the one the current setting names ("" for none). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update AdminTwoStep t set t.resetDone = false where t.resetDone = true and t.userId <> :userId")
    int forgetResetsExcept(@Param("userId") String userId);
}
