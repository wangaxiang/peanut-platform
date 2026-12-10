package com.peanut.module.field;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.locationtech.jts.geom.Polygon;

@Entity
@Table(name = "field")
public class Field {
    static final Map<String,Integer> VARIETY_CYCLES = Map.of("豫花37号",115,"远杂9102",110,"豫花9326",120,
            "豫花22号",110,"宛花2号",112,"花育25号",125,"鲁花11号",130);
    static final Map<String,Integer> SOIL_CAPACITY = Map.of("沙壤土",24,"壤土",30,"黏壤土",36,
            "砂土",18,"砂姜黑土",33,"棕壤",28,"红壤",32);
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    String name;
    @Column(columnDefinition = "geometry(Polygon,4326)")
    Polygon geometry;
    BigDecimal areaMu;
    String soilType;
    String variety;
    LocalDate sowDate;
    String ownerName;
    String remark;
    BigDecimal fieldCapacityVwc = new BigDecimal("30.00");
    int varietyCycleDays = 125;
    String calibratedGrowthStage;
    LocalDate calibratedStageAt;
    OffsetDateTime createdAt;
    OffsetDateTime updatedAt;

    protected Field() {
    }

    void update(FieldCreateRequest request, Polygon polygon, BigDecimal area, OffsetDateTime now) {
        name = request.name();
        geometry = polygon;
        areaMu = area;
        soilType = request.soilType();
        boolean varietyChanged = !Objects.equals(variety,request.variety());
        variety = request.variety();
        sowDate = request.sowDate();
        ownerName = request.ownerName();
        remark = request.remark();
        if (request.fieldCapacityVwc() != null) fieldCapacityVwc = request.fieldCapacityVwc();
        else if (createdAt == null && soilType != null)
            fieldCapacityVwc = BigDecimal.valueOf(SOIL_CAPACITY.getOrDefault(soilType,30));
        if (request.varietyCycleDays() != null) varietyCycleDays = request.varietyCycleDays();
        else if (createdAt == null || varietyChanged)
            varietyCycleDays = variety == null ? 125 : VARIETY_CYCLES.getOrDefault(variety.replaceAll("\\s+",""),125);
        if (request.calibratedGrowthStage() != null) {
            calibratedGrowthStage = request.calibratedGrowthStage().isBlank() ? null : request.calibratedGrowthStage();
            calibratedStageAt = calibratedGrowthStage == null ? null : request.calibratedStageAt();
        }
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }
}
