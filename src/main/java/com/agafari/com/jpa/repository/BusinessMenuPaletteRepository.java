package com.agafari.com.jpa.repository;

import com.agafari.com.jpa.entity.BusinessMenuPalette;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;

public interface BusinessMenuPaletteRepository extends JpaRepository<BusinessMenuPalette, String> {

    /** AGF-S2-62 */
    long countByPaletteIn(Collection<String> palettes);
}
