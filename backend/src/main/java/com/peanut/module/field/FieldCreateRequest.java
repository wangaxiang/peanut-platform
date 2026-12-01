package com.peanut.module.field;

import java.time.LocalDate;
import java.math.BigDecimal;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Pattern;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record FieldCreateRequest(
        @NotBlank @Size(max = 100) String name,
        @NotBlank String geometry,
        @Size(max = 50) String soilType,
        @Size(max = 100) String variety,
        LocalDate sowDate,
        @Size(max = 50) String ownerName,
        String remark,
        @DecimalMin("10") @DecimalMax("60") BigDecimal fieldCapacityVwc,
        @Min(90) @Max(365) Integer varietyCycleDays,
        @Pattern(regexp = "苗期|花针期|结荚期|饱果期|收获期|") String calibratedGrowthStage,
        LocalDate calibratedStageAt) {
    public FieldCreateRequest(String name, String geometry, String soilType, String variety,
                              LocalDate sowDate, String ownerName, String remark) {
        this(name, geometry, soilType, variety, sowDate, ownerName, remark, null, null, null, null);
    }
}
