package com.peanut.module.iot;

/** Offers stable grid slots inside a field, including concave or irregular boundaries. */
final class FieldDeviceGrid {
    private FieldDeviceGrid() {}

    static String point(String boundary, String slot, String seed) {
        return """
                SELECT CASE WHEN ST_Contains(%1$s, candidate) THEN candidate
                    ELSE coalesce(ST_GeometryN(ST_GeneratePoints(%1$s,1,
                        1+((hashtextextended((%3$s)::text,0) & 2147483646)::int)),1),
                        ST_PointOnSurface(%1$s)) END AS geom
                FROM (VALUES (0,.25,.75), (1,.75,.75), (2,.50,.25),
                             (3,.25,.25), (4,.75,.25), (5,.50,.50),
                             (6,.25,.50), (7,.75,.50), (8,.50,.75)) grid(slot_id,x,y)
                CROSS JOIN LATERAL (SELECT ST_SetSRID(ST_MakePoint(
                    ST_XMin(%1$s) + (ST_XMax(%1$s) - ST_XMin(%1$s))*grid.x,
                    ST_YMin(%1$s) + (ST_YMax(%1$s) - ST_YMin(%1$s))*grid.y),4326) AS candidate) p
                WHERE grid.slot_id=(%2$s)
                """.formatted(boundary,slot,seed);
    }
}
