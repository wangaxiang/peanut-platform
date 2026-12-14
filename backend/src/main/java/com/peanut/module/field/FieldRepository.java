package com.peanut.module.field;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FieldRepository extends JpaRepository<Field, Long> {
    @Query(value = "SELECT CAST(ST_Area(CAST(ST_GeomFromGeoJSON(:geojson) AS geography)) / 666.6667 AS numeric)",
            nativeQuery = true)
    BigDecimal calculateAreaMu(@Param("geojson") String geojson);

    @Query("""
            SELECT field FROM Field field
            WHERE field.name ILIKE :pattern ESCAPE '!' OR field.variety ILIKE :pattern ESCAPE '!'
            """)
    Page<Field> search(@Param("pattern") String pattern, Pageable pageable);

    @Query(value = "SELECT id FROM field WHERE id = :id FOR UPDATE", nativeQuery = true)
    List<Long> lockForWrite(@Param("id") long id);

    @Query(value = """
            SELECT f.id AS "fieldId", min(e.event_date) AS "harvestDate"
            FROM field f JOIN farm_event e ON e.field_id=f.id
            WHERE f.id IN (:ids) AND e.event_type='harvest'
              AND e.event_date>=f.sow_date AND e.event_date<=:through
            GROUP BY f.id
            """, nativeQuery = true)
    List<HarvestDate> harvestDates(@Param("ids") List<Long> ids, @Param("through") LocalDate through);

    interface HarvestDate {
        Long getFieldId();
        LocalDate getHarvestDate();
    }

    @Query(value = """
            SELECT (SELECT count(*) FROM patrol_device WHERE field_id = :id)
                 + (SELECT count(*) FROM irrigation_device WHERE field_id = :id AND status <> 'retired')
            """, nativeQuery = true)
    long countBoundDevices(@Param("id") long id);

    @Query(value = """
            SELECT NULLIF(BTRIM(variety), '') AS variety, count(*) AS count, sum(area_mu) AS "areaMu"
            FROM field
            GROUP BY NULLIF(BTRIM(variety), '')
            ORDER BY sum(area_mu) DESC, variety
            """, nativeQuery = true)
    List<VarietyTotals> summarizeByVariety();

    @Query("""
            SELECT field FROM Field field WHERE field.id IN :ids
            AND (field.name ILIKE :pattern ESCAPE '!' OR field.variety ILIKE :pattern ESCAPE '!')
            """)
    Page<Field> searchScoped(@Param("pattern") String pattern, @Param("ids") List<Long> ids, Pageable pageable);

    @Query(value = """
            SELECT NULLIF(BTRIM(variety), '') AS variety, count(*) AS count, sum(area_mu) AS "areaMu"
            FROM field WHERE id IN (:ids) GROUP BY NULLIF(BTRIM(variety), '')
            ORDER BY sum(area_mu) DESC, variety
            """, nativeQuery = true)
    List<VarietyTotals> summarizeScoped(@Param("ids") List<Long> ids);

    interface VarietyTotals {
        String getVariety();
        long getCount();
        BigDecimal getAreaMu();
    }
}
