package com.peanut.module.iot;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import com.peanut.common.ApiResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.patrol.PatrolDeviceService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/patrol/devices")
class DeviceOperationsController {
    record ImportRequest(@jakarta.validation.constraints.NotNull UUID jobId) {}
    record Batch(@jakarta.validation.constraints.NotEmpty @jakarta.validation.constraints.Size(max=100)
                 List<@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Positive Long> deviceIds,
                 @jakarta.validation.constraints.Positive Long groupId,
                 @jakarta.validation.constraints.Size(max=20)
                 List<@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=40) String> tags,
                 @jakarta.validation.constraints.Pattern(regexp="enable|disable|retire|purge_simulated") String action) {}
    private final DeviceCsv csv;
    private final IotAccess access;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Value("${IOT_MQTT_PUBLIC_PORT:1884}")
    private int mqttPort;
    @org.springframework.beans.factory.annotation.Value("${IOT_MQTT_PUBLIC_HOST:}")
    private String mqttHost;

    DeviceOperationsController(DeviceCsv csv,IotAccess access,PatrolDeviceService devices,IotCatalog catalog,JdbcClient jdbc,ObjectMapper json) {
        this.csv=csv;
        this.access=access;
        this.devices=devices;
        this.catalog=catalog;
        this.jdbc=jdbc;
        this.json=json;
    }

    @GetMapping("/import/template")
    ResponseEntity<String> csvTemplate(HttpServletRequest request) {
        operator(request);
        return ResponseEntity.ok().contentType(MediaType.valueOf("text/csv;charset=UTF-8"))
                .header("Content-Disposition","attachment; filename=peanut-device-template.csv").body(csv.template());
    }

    @Transactional
    @PostMapping("/batch")
    ApiResult<Integer> batch(HttpServletRequest request,@jakarta.validation.Valid @RequestBody Batch body) {
        var actor=operator(request);
        if (body.action()!=null) {
            actor.require(IotAccess.Role.ADMIN);
            if (body.groupId()!=null || body.tags()!=null) throw IotCatalog.bad("生命周期操作需单独提交");
            return ApiResult.ok(devices.batchLifecycle(body.deviceIds(),body.action(),actor));
        }
        if(body.groupId()==null && body.tags()==null) throw IotCatalog.bad("请选择批量操作");
        if(body.groupId()!=null) {
            actor.require(IotAccess.Role.ADMIN);
            jdbc.sql("SELECT id FROM iot_device_group WHERE id=:id FOR UPDATE").param("id",body.groupId()).query(Long.class)
                    .optional().orElseThrow(()->IotCatalog.bad("分组不存在"));
        }
        var ids=body.deviceIds().stream().distinct().sorted().toList();
        var tagValues=body.tags()==null?null:json.valueToTree(body.tags().stream().map(String::strip).distinct().toList());
        for(long id:ids) {
            jdbc.sql("SELECT id FROM patrol_device WHERE id=:id FOR UPDATE").param("id",id).query(Long.class).optional()
                    .orElseThrow(()->IotCatalog.bad("设备不存在"));
            var device=devices.get(id);
            actor.checkField(device.fieldId());
            if ("simulated".equals(device.accessMode())) actor.require(IotAccess.Role.ADMIN);
            if ("retired".equals(device.status())) throw IotCatalog.bad("已退役设备不可批量修改");
            if(tagValues!=null) {
                jdbc.sql("""
                        UPDATE patrol_device SET device_tags=ARRAY(SELECT jsonb_array_elements_text(CAST(:tags AS jsonb))),
                            updated_at=now() WHERE id=:id
                        """).param("id",id).param("tags",tagValues.toString()).update();
                catalog.event(id,device.fieldId(),"device_tags_changed","批量更新设备标签",actor.name(),tagValues);
            }
            if(body.groupId()!=null && jdbc.sql("""
                    INSERT INTO iot_device_group_member(group_id,device_id) VALUES (:group,:device) ON CONFLICT DO NOTHING
                    """).param("group",body.groupId()).param("device",id).update()>0) {
                catalog.event(id,device.fieldId(),"device_group_joined","设备加入分组",actor.name(),
                        json.createObjectNode().put("groupId",body.groupId()));
            }
        }
        return ApiResult.ok(ids.size());
    }

    @PostMapping(path="/import/preview",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<DeviceCsv.Job> preview(HttpServletRequest request,@RequestPart("file") MultipartFile file) throws IOException {
        return ApiResult.ok(csv.preview(file,operator(request)));
    }

    @PostMapping("/import/execute")
    ApiResult<DeviceCsv.Job> execute(HttpServletRequest request,@jakarta.validation.Valid @RequestBody ImportRequest input) {
        return ApiResult.ok(csv.execute(input.jobId(),operator(request)));
    }

    @GetMapping("/import/{id}")
    ApiResult<DeviceCsv.Job> job(HttpServletRequest request,@PathVariable UUID id) {
        return ApiResult.ok(csv.job(id,operator(request),false));
    }

    @GetMapping("/export")
    ResponseEntity<String> export(HttpServletRequest request,@RequestParam(required=false) String deviceType,
            @RequestParam(required=false) Long fieldId,@RequestParam(required=false) String status,
            @RequestParam(required=false) Boolean online,@RequestParam(required=false) String keyword,
            @RequestParam(required=false) String source,@RequestParam(required=false) Long groupId) throws IOException {
        var actor=operator(request);
        if (fieldId!=null) actor.checkField(fieldId);
        String content=csv.export(deviceType,fieldId,status,online,keyword,source,groupId,actor);
        return ResponseEntity.ok().contentType(MediaType.valueOf("text/csv;charset=UTF-8"))
                .header("Content-Disposition","attachment; filename=patrol-devices.csv").body(content);
    }

    @Transactional
    @PostMapping("/{id}/credentials/rotate")
    public ResponseEntity<ApiResult<Map<String,String>>> rotate(HttpServletRequest request,@PathVariable long id,
            @RequestParam(defaultValue="false") boolean initialOnly)
            throws java.security.GeneralSecurityException {
        var actor=access.actor(request);
        actor.require(IotAccess.Role.ADMIN);
        var device=devices.get(id);
        actor.checkField(device.fieldId());
        if (!"real".equals(device.accessMode()) || "retired".equals(device.status())) throw IotCatalog.bad("凭证仅适用于未退役的真实设备");
        jdbc.sql("SELECT id FROM patrol_device WHERE id=:id FOR UPDATE").param("id",id).query(Long.class).single();
        if (initialOnly && hasCredential(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"设备已有有效凭证，请重新读取接入配置");
        }
        byte[] password=new byte[32],salt=new byte[16];
        var secure=new SecureRandom();
        secure.nextBytes(password);
        secure.nextBytes(salt);
        var encoding=Base64.getUrlEncoder().withoutPadding();
        String secret=encoding.encodeToString(password);
        var spec=new PBEKeySpec(secret.toCharArray(),salt,210000,256);
        String hash;
        try {
            hash="pbkdf2-sha256:210000:"+encoding.encodeToString(salt)+":"+
                    encoding.encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } finally {
            spec.clearPassword();
        }
        jdbc.sql("UPDATE iot_device_credential SET enabled=false WHERE device_id=:id").param("id",id).update();
        jdbc.sql("INSERT INTO iot_device_credential(device_id,credential_name,secret_hash) VALUES (:id,:name,:hash)")
                .param("id",id).param("name",device.deviceSn()).param("hash",hash).update();
        catalog.event(id,device.fieldId(),"credential_rotated","轮换设备凭证",actor.name(),null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResult.ok(Map.of("deviceSn",device.deviceSn(),"secret",secret,"state","pending_broker_provisioning")));
    }

    @GetMapping("/{id}/connection")
    public ResponseEntity<ApiResult<Connection>> connection(HttpServletRequest request,@PathVariable long id) {
        var actor=access.actor(request);
        actor.require(IotAccess.Role.ADMIN);
        var device=devices.get(id);
        actor.checkField(device.fieldId());
        if (!"real".equals(device.accessMode()) || !"active".equals(device.status()) || !"mqtt".equals(device.protocol())) {
            throw IotCatalog.bad("请选择已启用的实机 MQTT 设备");
        }
        String sn=device.deviceSn();
        var metrics=new java.util.LinkedHashMap<String,Double>();
        var units=new java.util.LinkedHashMap<String,String>();
        for (var metric:catalog.capabilities(id)) {
            double value=switch(metric.code()) {
                case "soil_temp_c","air_temp_c" -> 24.5;
                case "soil_moisture_vwc_pct" -> 28;
                case "soil_ph" -> 6.5;
                case "soil_ec_us_cm" -> 820;
                case "soil_n_mg_kg" -> 82;
                case "soil_p_mg_kg" -> 28;
                case "soil_k_mg_kg" -> 116;
                case "battery_pct" -> 92;
                case "air_humidity_pct" -> 56;
                default -> 1;
            };
            double sample=Math.max(metric.recommendedMin()==null?-Double.MAX_VALUE:metric.recommendedMin(),
                    Math.min(metric.recommendedMax()==null?Double.MAX_VALUE:metric.recommendedMax(),value));
            metrics.put(metric.code(),sample);
            units.put(metric.code(),metric.canonicalUnit());
        }
        Map<String,Object> payload=Map.of("deviceSn",sn,"credential","<设备密钥>",
                "messageId",UUID.randomUUID().toString(),"metrics",metrics,"units",units);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResult.ok(new Connection(
                mqttHost.isBlank()?request.getServerName():mqttHost,mqttPort,"peanut-device-"+sn,sn,hasCredential(id),
                "iot/"+sn+"/telemetry","iot/"+sn+"/status",payload)));
    }

    private boolean hasCredential(long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM iot_device_credential WHERE device_id=:id AND enabled)")
                .param("id",id).query(Boolean.class).single();
    }

    record Connection(String host,int port,String clientId,String username,boolean hasCredential,
            String telemetryTopic,String statusTopic,Map<String,Object> example) {}

    private IotAccess.Actor operator(HttpServletRequest request) {
        var actor=access.actor(request);
        actor.require(IotAccess.Role.OPERATOR);
        return actor;
    }
}
