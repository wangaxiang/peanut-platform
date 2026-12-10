package com.peanut.module.field;

import java.math.BigDecimal;
import java.time.LocalDate;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record FarmEventRequest(
        @NotNull FarmEventType eventType,
        @NotNull LocalDate eventDate,
        @Size(max = 50) String operator,
        @DecimalMin(value="0",inclusive=false) @Digits(integer = 8, fraction = 2) BigDecimal amount,
        @Size(max = 20) String unit,
        String remark) {
    @AssertTrue(message = "用量和单位必须同时填写")
    public boolean isAmountUnitPaired() {
        boolean hasUnit = unit != null && !unit.isBlank();
        return (amount != null) == hasUnit;
    }
}
