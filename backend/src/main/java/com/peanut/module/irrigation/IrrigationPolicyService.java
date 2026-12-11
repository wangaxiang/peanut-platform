package com.peanut.module.irrigation;

import static com.peanut.module.irrigation.IrrigationDeviceService.bad;
import static com.peanut.module.irrigation.IrrigationDeviceService.missing;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class IrrigationPolicyService {
    record Policy(long fieldId, boolean active, boolean autoIrrigationEnabled, boolean autoIrrigationRainSkip,
                  BigDecimal irrigationThresholdPct,int defaultIrrigationDurationMin,Long defaultIrrigationDeviceId) {}
    record Edit(Boolean autoIrrigationEnabled,Boolean autoIrrigationRainSkip,
                @DecimalMin("35") @DecimalMax("80") @Digits(integer=2,fraction=2) BigDecimal irrigationThresholdPct,
                @Min(5) @Max(180) Integer defaultIrrigationDurationMin,JsonNode defaultIrrigationDeviceId) {}
    private static final String SELECT = """
            SELECT id,status,auto_irrigation_enabled,auto_irrigation_rain_skip,irrigation_threshold_pct,
                   default_irrigation_duration_min,default_irrigation_device_id FROM field
            """;
    private final JdbcClient jdbc;
    private final IrrigationAccess access;
    private final IrrigationDeviceService devices;

    IrrigationPolicyService(JdbcClient jdbc,IrrigationAccess access,IrrigationDeviceService devices) {
        this.jdbc=jdbc; this.access=access; this.devices=devices;
    }

    Policy get(long field,boolean lock) {
        return jdbc.sql(SELECT + " WHERE id=:id" + (lock?" FOR UPDATE":"")).param("id",field)
                .query(this::read).optional().orElseThrow(() -> missing("地块不存在"));
    }

    List<Policy> enabled() {
        return jdbc.sql(SELECT+" WHERE status='active' AND auto_irrigation_enabled ORDER BY id").query(this::read).list();
    }

    @Transactional
    Policy update(HttpServletRequest request,long field,Edit edit) {
        access.check(request,field,true);
        var before=get(field,true);
        Long id=before.defaultIrrigationDeviceId();
        if (edit.defaultIrrigationDeviceId()!=null) {
            var next=edit.defaultIrrigationDeviceId();
            if (!next.isNull() && (!next.isIntegralNumber() || !next.canConvertToLong() || next.longValue()<=0)) {
                throw bad("默认控制器无效");
            }
            id=next.isNull()?null:next.longValue();
            if (id!=null) {
                var device=devices.find(id,true);
                if (device.fieldId()!=field || !"active".equals(device.status())) throw bad("请选择当前地块的启用水肥控制器");
            }
        }
        jdbc.sql("""
                UPDATE field SET auto_irrigation_enabled=coalesce(:enabled,auto_irrigation_enabled),
                      auto_irrigation_rain_skip=coalesce(:rain,auto_irrigation_rain_skip),
                      irrigation_threshold_pct=coalesce(:threshold,irrigation_threshold_pct),
                      default_irrigation_duration_min=coalesce(:duration,default_irrigation_duration_min),
                      default_irrigation_device_id=:device,updated_at=now() WHERE id=:field
                """).param("enabled",edit.autoIrrigationEnabled()).param("rain",edit.autoIrrigationRainSkip())
                .param("threshold",edit.irrigationThresholdPct()).param("duration",edit.defaultIrrigationDurationMin())
                .param("device",id).param("field",field).update();
        return get(field,false);
    }

    private Policy read(java.sql.ResultSet rs,int row) throws java.sql.SQLException {
        return new Policy(rs.getLong(1),"active".equals(rs.getString(2)),rs.getBoolean(3),rs.getBoolean(4),
                rs.getBigDecimal(5),rs.getInt(6),rs.getObject(7,Long.class));
    }
}
