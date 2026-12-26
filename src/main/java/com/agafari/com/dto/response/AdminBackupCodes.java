package com.agafari.com.dto.response;

import java.util.List;

/** AGF-S2-69: new backup codes, shown once. */
public record AdminBackupCodes(List<String> backupCodes) {

    @Override
    public String toString() {
        return "AdminBackupCodes[]";
    }
}
