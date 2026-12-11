package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class PrescriptionContext {
    record Pest(String code,String name,String chemical) {}
    static final List<Pest> PESTS=List.of(
            new Pest("leaf_spot","叶斑病","80%代森锰锌可湿性粉剂"),
            new Pest("rust","锈病","19%啶氧·丙环唑悬浮剂"),
            new Pest("stem_rot","茎腐病","36%甲基硫菌灵悬浮剂"),
            new Pest("southern_blight","白绢病","240克/升噻呋酰胺悬浮剂"),
            new Pest("aphid","蚜虫","25%噻虫嗪水分散粒剂"),
            new Pest("spider_mite","红蜘蛛","240克/升螺螨酯悬浮剂"),
            new Pest("grub","蛴螬","2.5%高效氟氯氰菊酯乳油"),
            new Pest("bollworm","棉铃虫","20%氯虫苯甲酰胺悬浮剂"));
    static final List<String> NUTRIENTS=List.of("soil_n_mg_kg","soil_p_mg_kg","soil_k_mg_kg");
    record Context(ObjectNode field,List<ObjectNode> flights,List<ObjectNode> soilPoints,
                   List<ObjectNode> hotspots,List<ObjectNode> history,List<ObjectNode> devices,
                   ObjectNode weather,Pest recommendedPest,Map<String,Long> pestCounts) {
        Map<String,Object> response() {
            var pests=new HashMap<String,Object>();
            pests.put("counts",pestCounts);
            pests.put("hotspots",hotspots);
            pests.put("recommended",recommendedPest);
            return Map.of("field",field,"flights",flights,"soilPoints",soilPoints,
                    "pest",pests,"history",history,"weather",weather,"devices",devices);
        }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final PrescriptionStore store;
    private final FieldService fields;
    private final FieldWeather weather;

    PrescriptionContext(JdbcClient jdbc,ObjectMapper json,PrescriptionStore store,FieldService fields,FieldWeather weather) {
        this.jdbc=jdbc;
        this.json=json;
        this.store=store;
        this.fields=fields;
        this.weather=weather;
    }

    Context load(long id) {
        ObjectNode field=profile(id);
        var flights=rows("""
                SELECT id,ndvi_image_path,ndvi_stats,start_time,end_time,created_at
                FROM patrol_flight WHERE field_id=:field AND status='done' AND nullif(btrim(ndvi_image_path),'') IS NOT NULL
                ORDER BY coalesce(end_time,created_at) DESC NULLS LAST,id DESC LIMIT 5
                """,id);
        var soil=rows("""
                SELECT id AS device_id,device_name,longitude AS lng,latitude AS lat,access_mode AS source,
                       latest_metrics->'soil_n_mg_kg' AS soil_n_mg_kg,latest_metrics->'soil_p_mg_kg' AS soil_p_mg_kg,
                       latest_metrics->'soil_k_mg_kg' AS soil_k_mg_kg
                FROM patrol_device WHERE field_id=:field AND status='active' AND longitude IS NOT NULL AND latitude IS NOT NULL
                  AND jsonb_exists_any(latest_metrics,ARRAY['soil_n_mg_kg','soil_p_mg_kg','soil_k_mg_kg'])
                ORDER BY access_mode,id
                """,id);
        var pests=rows("""
                SELECT d.id AS detection_id, d.created_at, d.is_simulated AS simulated,
                    COALESCE(CASE WHEN d.expert_boxes IS NULL THEN d.expert_pest_name END,b->>'name') AS name,
                    CASE WHEN jsonb_typeof(b#>'{geoLocation,lat}')='number' THEN (b#>>'{geoLocation,lat}')::float8
                         WHEN d.source<>'flight' THEN d.location_lat END AS lat,
                    CASE WHEN jsonb_typeof(b#>'{geoLocation,lng}')='number' THEN (b#>>'{geoLocation,lng}')::float8
                         WHEN d.source<>'flight' THEN d.location_lng END AS lng
                FROM pest_detection d LEFT JOIN LATERAL jsonb_array_elements(
                    COALESCE(d.expert_boxes, CASE WHEN jsonb_typeof(d.detections)='array' THEN d.detections END,'[]'::jsonb)
                ) AS boxes(b) ON true
                WHERE d.field_id=:field AND d.created_at>=now()-interval '14 days'
                   AND d.expert_status<>'rejected' AND d.handling_status<>'ignored'
                ORDER BY d.created_at DESC,d.id DESC
                """,id);
        var counts=new HashMap<String,Long>();
        var verified=new HashMap<String,Long>();
        var distinct=new java.util.HashSet<String>();
        for (var row:pests) {
            var match=PESTS.stream().filter(p->p.name().equals(row.path("name").asText())
                    ||p.code().equals(row.path("name").asText())).findFirst().orElse(null);
            if (match==null) continue;
            row.put("pestCode",match.code());
            if (distinct.add(row.path("detectionId").asText()+":"+match.code())) {
                counts.merge(match.code(),1L,Long::sum);
                if (!row.path("simulated").asBoolean()) verified.merge(match.code(),1L,Long::sum);
            }
        }
        var recommended=PESTS.stream().filter(p->verified.containsKey(p.code()))
                .max(Comparator.comparingLong(p->verified.get(p.code()))).orElse(null);
        var devices=rows("""
                SELECT d.id,d.device_name,d.device_sn,d.device_type,d.online,d.access_mode,
                       t.capability_schema||d.capabilities AS capabilities
                FROM patrol_device d JOIN iot_device_type t ON t.code=d.device_type
                WHERE d.field_id=:field AND d.status='active' AND d.device_type IN ('sprayer_drone','variable_spreader')
                ORDER BY d.online DESC,d.id
                """,id);
        return new Context(field,flights,soil,pests.stream().filter(p->p.has("pestCode")
                && p.path("lat").isNumber() && p.path("lng").isNumber()).toList(),history(id),devices,
                weather(id,field),recommended,Map.copyOf(counts));
    }

    ObjectNode profile(long id) {
        var f=fields.get(id);
        var row=json.createObjectNode().put("id",id).put("name",f.name()).put("areaMu",f.areaMu())
                .put("soilType",f.soilType()).put("variety",f.variety()).put("growthStage",f.currentGrowthStage());
        row.set("geometry",f.geometry());
        row.set("sowDate",json.valueToTree(f.sowDate()));
        row.set("daysAfterSow",json.valueToTree(f.daysAfterSow()));
        row.set("daysToHarvest",json.valueToTree(f.daysAfterSow()==null||f.daysAfterSow()<0 ? null :
                Math.max(0,f.varietyCycleDays()-f.daysAfterSow())));
        return row;
    }

    ObjectNode weather(long id,ObjectNode field) {
        var current=weather.current(id);
        var forecast=weather.daily(id,field.path("growthStage").textValue(),null);
        var precipitation48h=weather.maxPrecipitationProbability48h(id);
        var live=weather.stationWeather(id);
        var row=json.createObjectNode();
        row.set("current",json.valueToTree(current));
        row.set("forecast",json.valueToTree(forecast));
        row.set("station",json.valueToTree(live));
        if (current!=null) row.put("temperature_c",current.value());
        if (precipitation48h!=null) row.put("forecast_max_rain_prob_48h_pct",precipitation48h);
        if (forecast!=null && forecast.spray()!=null) {
            if (forecast.spray().windKmh()!=null) row.put("wind_speed_m_s",forecast.spray().windKmh()/3.6);
            if (forecast.spray().rainProbabilityPct()!=null) row.put("rain_probability_pct",forecast.spray().rainProbabilityPct());
        }
        if (live.windMs()!=null) row.put("wind_speed_m_s",live.windMs());
        if (live.rainfallMm()!=null) row.put("rainfall_mm",live.rainfallMm());
        return row;
    }

    List<ObjectNode> history(long id) {
        return rows("""
                SELECT p.id AS prescription_id,p.farm_event_id,p.map_type,p.status,p.chemical_name,
                       COALESCE(p.executed_at,p.confirmed_at,p.created_at) AS operation_at,
                       p.actual_summary->>'simulated'='true' AS simulated, f.remark
                FROM prescription_map p LEFT JOIN farm_event f ON f.id=p.farm_event_id
                WHERE p.field_id=:field AND p.status IN ('confirmed','executing','executed')
                  AND COALESCE(p.executed_at,p.confirmed_at,p.created_at)>=now()-interval '30 days'
                UNION ALL
                SELECT NULL,f.id,f.event_type,'executed',NULL,f.event_date::timestamp AT TIME ZONE 'Asia/Shanghai',
                       COALESCE(f.remark LIKE '【模拟执行】%',false),f.remark
                FROM farm_event f WHERE f.field_id=:field AND f.event_type IN ('fertilize','spray')
                  AND f.event_date>=(now() AT TIME ZONE 'Asia/Shanghai')::date-30
                  AND NOT EXISTS (SELECT 1 FROM prescription_map p WHERE p.farm_event_id=f.id)
                ORDER BY operation_at DESC
                """,id);
    }

    String flightPath(long field,Long flight,List<ObjectNode> recent) {
        if (flight==null) return recent.isEmpty()?null:recent.getFirst().path("ndviImagePath").textValue();
        return jdbc.sql("""
                SELECT ndvi_image_path FROM patrol_flight WHERE id=:flight AND field_id=:field AND status='done'
                     AND nullif(btrim(ndvi_image_path),'') IS NOT NULL
                """).param("field",field).param("flight",flight).query(String.class).optional()
                .orElseThrow(()->PrescriptionAccess.bad("该地块没有对应的已完成 NDVI 航次"));
    }

    private List<ObjectNode> rows(String sql,long field) {
        return jdbc.sql("SELECT row_to_json(r)::text FROM ("+sql+") r").param("field",field)
                .query((rs,n)->store.camel(store.object(rs.getString(1)))).list();
    }

    List<ObjectNode> realSoil(Context context) {
        return context.soilPoints().stream().filter(p->"real".equals(p.path("source").asText())).map(p->{
            var point=json.createObjectNode();
            point.setAll(Map.of("lng",p.get("lng"),"lat",p.get("lat")));
            for (String metric:NUTRIENTS) {
                var sample=p.path(switch(metric) {
                    case "soil_n_mg_kg" -> "soilNMgKg";
                    case "soil_p_mg_kg" -> "soilPMgKg";
                    default -> "soilKMgKg";
                });
                if ("good".equals(sample.path("quality").asText()) && "real".equals(sample.path("source").asText())
                        && sample.path("value").isNumber() && sample.path("value").asDouble()>=0) {
                    point.set(metric,sample.get("value"));
                }
            }
            return point;
        }).filter(p->NUTRIENTS.stream().allMatch(p::has)).toList();
    }

    static String text(JsonNode node,String key) {
        return node.path(key).textValue();
    }
}
