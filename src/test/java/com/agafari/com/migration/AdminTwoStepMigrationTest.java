package com.agafari.com.migration;

import com.agafari.com.jpa.entity.User;
import com.agafari.com.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AGF-S2-69: what V28's tables refuse, whatever the application does. */
class AdminTwoStepMigrationTest extends AbstractIntegrationTest {

    private static final String TWO_STEP = "insert into admin_two_step (user_id, secret_encrypted, set_up_at, last_used_step, reset_done) values (?, ?, cast(? as timestamptz), 0, false)";
    private static final String BACKUP = "insert into admin_backup_code (id, user_id, code_hash) values (?, ?, ?)";

    @Autowired private JdbcTemplate jdbc;

    @Test
    void rowsBelongToAnAccountAndAreConsistent() {
        User admin = data.admin("rows");
        assertThatThrownBy(() -> jdbc.update(TWO_STEP, "nobody", null, null)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(TWO_STEP, admin.getId(), "sealed", null)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update(TWO_STEP, admin.getId(), "sealed", "2026-12-26T10:00:00Z");
        assertThatThrownBy(() -> jdbc.update(TWO_STEP, admin.getId(), null, null)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update(BACKUP, "b1", admin.getId(), "hash");
        assertThatThrownBy(() -> jdbc.update(BACKUP, "b2", admin.getId(), "hash")).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("delete from users where id = ?", admin.getId());
        assertThat(jdbc.queryForObject("select (select count(*) from admin_two_step) + (select count(*) from admin_backup_code)", Integer.class)).isZero();
    }
}
