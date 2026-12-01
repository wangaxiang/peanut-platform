package com.peanut.module.iot;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
class IotInflux {
    record Point(Instant time, String source, Map<String,Double> values, Map<String,String> quality) {}
    record Row(long deviceId, Long fieldId, Instant time, String source, String metric, Double value, String quality) {}
    private record Key(long deviceId, Long fieldId, Instant time, String source, String metric) {}
    private final RestClient client;
    private final String org;
    private final String bucket;

    IotInflux(@Value("${influxdb.url}") String url, @Value("${influxdb.token}") String token,
            @Value("${influxdb.org}") String org, @Value("${influxdb.bucket}") String bucket) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(4));
        this.client=RestClient.builder().baseUrl(url).requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION,"Token " + token).build();
        this.org=org;
        this.bucket=bucket;
    }

    void write(long id, String serial, Long field, String type, String source, Instant time,
            Map<String,Double> metrics, Map<String,String> quality, boolean inferred) {
        var line = new StringBuilder("device_telemetry,device_id=").append(id).append(",device_sn=").append(serial);
        if (field != null) line.append(",field_id=").append(field);
        line.append(",device_type=").append(type).append(",source=").append(source).append(' ');
        metrics.forEach((key,value) -> line.append(key).append('=').append(value).append(',')
                .append("quality_").append(key).append('=').append(literal(quality.get(key))).append(','));
        String summary = quality.containsValue("bad") ? "bad" : quality.containsValue("suspect") ? "suspect" : "good";
        line.append("quality_code=").append(literal(summary)).append(",timestamp_inferred=").append(inferred);
        writeLine(line,time);
    }

    void writeLegacy(String serial, Long field, Instant time, Map<String,Double> metrics) {
        String values=TelemetryIngestionService.LEGACY.entrySet().stream()
                .filter(entry -> metrics.containsKey(entry.getValue()))
                .map(entry -> entry.getKey()+"="+metrics.get(entry.getValue())).collect(Collectors.joining(","));
        if (!values.isEmpty()) writeLine(new StringBuilder("soil_sensor,device_sn=").append(serial)
                .append(",field_id=").append(field).append(' ').append(values),time);
    }

    private void writeLine(StringBuilder line,Instant time) {
        line.append(' ').append(Math.addExact(Math.multiplyExact(time.getEpochSecond(),1_000_000_000L),time.getNano()));
        try {
            client.post().uri(uri -> uri.path("/api/v2/write").queryParam("org",org).queryParam("bucket",bucket)
                    .queryParam("precision","ns").build()).contentType(MediaType.TEXT_PLAIN)
                    .body(line.toString()).retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    List<Point> recent(long id) {
        String flux = "from(bucket: " + literal(bucket) + ")\n" + """
                  |> range(start:-7d)
                  |> filter(fn:(r) => r._measurement == "device_telemetry" and r.device_id == "%d" and r.source == "simulated")
                  |> filter(fn:(r) => r._field != "timestamp_inferred")
                  |> group(columns:["_field"])
                  |> sort(columns:["_time"],desc:true)
                  |> limit(n:60)
                  |> keep(columns:["_time","_field","_value"])
                """.formatted(id);
        try {
            return parse(query(flux));
        } catch (IOException | IllegalArgumentException | RestClientException e) {
            throw unavailable();
        }
    }

    List<Row> history(List<Long> ids, Long field, List<String> metrics, String source, Instant start, Instant end, String interval) {
        if (ids.isEmpty() || metrics.isEmpty()) return List.of();
        String idsFilter=ids.stream().map(id -> "r.device_id == "+literal(id.toString())).collect(Collectors.joining(" or "));
        return history(idsFilter,field,metrics,source,start,end,interval,false);
    }

    List<Row> fieldHistory(long field,List<String> metrics,String source,Instant start,Instant end,String interval) {
        return history("true",field,metrics,source,start,end,interval,true);
    }

    List<Row> weatherHistory(long field, Instant start, Instant end, String interval) {
        return history("r.device_type == \"weather_station\"", field, List.of("air_temp_c"), "real", start, end, interval, true);
    }

    List<Row> weatherHistory(List<Long> fields, Instant start, Instant end) {
        String filter = fields.stream().map(id -> "r.field_id == " + literal(id.toString()))
                .collect(Collectors.joining(" or "));
        return history("r.device_type == \"weather_station\" and (" + filter + ")", null,
                List.of("air_temp_c"), "real", start, end, "1h", true);
    }

    long pointCount(Instant since, String type, String source, List<Long> fields) {
        if (fields!=null && fields.isEmpty()) return 0;
        var where=new StringBuilder();
        if (type!=null) where.append(" and r.device_type == ").append(literal(type));
        if (source!=null) where.append(" and r.source == ").append(literal(source));
        if (fields!=null) where.append(" and exists r.field_id and contains(value:r.field_id,set:")
                .append(fields.stream().map(id->literal(id.toString())).collect(Collectors.joining(",","[","]"))).append(')');
        var flux="""
                from(bucket:%s) |> range(start:time(v:%s))
                  |> filter(fn:(r)=>r._measurement == "device_telemetry" and r._field == "quality_code"%s)
                  |> group() |> count() |> keep(columns:["_value"])
                """.formatted(literal(bucket),literal(since.toString()),where);
        try {
            var body=query(flux);
            if(body==null || body.isBlank()) return 0;
            try(var rows=CSVParser.parse(body,CSVFormat.DEFAULT)) {
                int column=-1;
                for(var row:rows) {
                    if(row.toList().contains("_value")) column=row.toList().indexOf("_value");
                    else if(column>=0 && row.size()>column) return Long.parseLong(row.get(column));
                }
            }
            return 0;
        } catch(IOException | IllegalArgumentException | RestClientException e) {
            throw unavailable();
        }
    }

    private List<Row> history(String filter,Long field,List<String> metrics,String source,Instant start,Instant end,
            String interval,boolean byField) {
        String values=metrics.stream().map(code -> "r._field == "+literal(code)).collect(Collectors.joining(" or "));
        String qualities=metrics.stream().map(code -> "r._field == "+literal("quality_"+code)).collect(Collectors.joining(" or "));
        String base="""
                data = from(bucket: %s)
                  |> range(start: time(v:%s), stop: time(v:%s))
                  |> filter(fn:(r) => r._measurement == "device_telemetry" and (%s)%s%s)
                """.formatted(literal(bucket),literal(start.toString()),literal(end.toString()),filter,
                        field==null?"":" and r.field_id == "+literal(field.toString()),
                        source==null?"":" and r.source == "+literal(source));
        String window=interval==null?"":" |> aggregateWindow(every:"+interval+", fn:%s, timeSrc:\"_start\", createEmpty:false)";
        String keep=" |> keep(columns:[\"device_id\",\"field_id\",\"source\",\"_time\",\"_field\",\"_value\"])";
        String group=byField?" |> group(columns:[\"field_id\",\"source\",\"_field\"])":"";
        String flux=base+"data |> filter(fn:(r)=>"+values+")"+group+window.formatted("mean")+keep+" |> yield(name:\"values\")\n"
                +"data |> filter(fn:(r)=>"+qualities+")"
                +" |> map(fn:(r)=>({r with _value: if r._value == \"bad\" then 2 else if r._value == \"suspect\" then 1 else 0}))"
                +group+window.formatted("max")+keep+" |> yield(name:\"quality\")";
        var rows=new LinkedHashMap<Key,Double>();
        var flags=new LinkedHashMap<Key,String>();
        try {
            readCsv(query(flux),(row,header) -> {
                String metric=row.get(header.get("_field"));
                boolean flag=metric.startsWith("quality_");
                String fieldId=header.containsKey("field_id")?row.get(header.get("field_id")):"";
                var key=new Key(byField?0:Long.parseLong(row.get(header.get("device_id"))),fieldId.isEmpty()?null:Long.valueOf(fieldId),
                        Instant.parse(row.get(header.get("_time"))),row.get(header.get("source")),flag?metric.substring(8):metric);
                String value=row.get(header.get("_value"));
                if (flag) flags.put(key,switch(value){case "2"->"bad";case "1"->"suspect";default->"good";});
                else rows.put(key,Double.valueOf(value));
            });
        } catch (IOException | IllegalArgumentException | RestClientException e) {
            throw unavailable();
        }
        return rows.entrySet().stream().map(entry -> {
            var key=entry.getKey();
            return new Row(key.deviceId(),key.fieldId(),key.time(),key.source(),key.metric(),entry.getValue(),flags.get(key));
        }).sorted(java.util.Comparator.comparing(Row::time).thenComparing(Row::deviceId).thenComparing(Row::metric)).toList();
    }

    TelemetryController.Summary summary(long id,Long field,IotCatalog.Metric metric,Instant start,Instant end) {
        String flux="""
                from(bucket:%s) |> range(start:time(v:%s), stop:time(v:%s))
                  |> filter(fn:(r)=>r._measurement == "device_telemetry" and r.device_id == "%d" and r._field == %s%s)
                  |> group()
                  |> reduce(identity:{count:0,min:0.0,max:0.0,total:0.0}, fn:(r,accumulator)=>({
                       count: accumulator.count+1,
                       min: if accumulator.count==0 or r._value<accumulator.min then r._value else accumulator.min,
                       max: if accumulator.count==0 or r._value>accumulator.max then r._value else accumulator.max,
                       total: accumulator.total+r._value
                  }))
                """.formatted(literal(bucket),literal(start.toString()),literal(end.toString()),id,literal(metric.code()),
                        field==null?"":" and r.field_id == "+literal(field.toString()));
        String body;
        try {
            body=query(flux);
        } catch (RestClientException e) {
            throw unavailable();
        }
        if (body==null || body.isBlank()) return new TelemetryController.Summary(metric.code(),metric.canonicalUnit(),0,null,null,null);
        try (var csv=CSVParser.parse(body, CSVFormat.DEFAULT)) {
            for (var row : csv) {
                int countColumn=row.toList().indexOf("count");
                if (countColumn<0) continue;
                var next=csv.iterator();
                if (!next.hasNext()) break;
                var sample=next.next();
                long count=Long.parseLong(sample.get(countColumn));
                if (count==0) break;
                return new TelemetryController.Summary(metric.code(),metric.canonicalUnit(),count,
                        Double.valueOf(sample.get(row.toList().indexOf("min"))),
                        Double.valueOf(sample.get(row.toList().indexOf("max"))),
                        Double.parseDouble(sample.get(row.toList().indexOf("total")))/count);
            }
            return new TelemetryController.Summary(metric.code(),metric.canonicalUnit(),0,null,null,null);
        } catch (IOException | IllegalArgumentException | RestClientException e) {
            throw unavailable();
        }
    }

    private String query(String flux) {
        return client.post().uri(uri -> uri.path("/api/v2/query").queryParam("org",org).build())
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.valueOf("text/csv"))
                .body(Map.of("query",flux,"dialect",Map.of("annotations",List.of(),"header",true)))
                .retrieve().body(String.class);
    }

    private static void readCsv(String csv, BiConsumer<CSVRecord,Map<String,Integer>> consume) throws IOException {
        if (csv == null || csv.isBlank()) return;
        Map<String,Integer> header = new LinkedHashMap<>();
        try (var parser = CSVParser.parse(csv,CSVFormat.DEFAULT)) {
            for (var row : parser) {
                if (row.toList().contains("_time")) {
                    header.clear();
                    for (int i=0;i<row.size();i++) header.put(row.get(i),i);
                } else if (!header.isEmpty() && row.size()>header.get("_time")) {
                    consume.accept(row,header);
                }
            }
        }
    }

    private static List<Point> parse(String csv) throws IOException {
        if (csv == null || csv.isBlank()) return List.of();
        var result = new TreeMap<Instant,Point>();
        Map<String,Integer> header = new LinkedHashMap<>();
        try (var parser = CSVParser.parse(csv,CSVFormat.DEFAULT)) {
            for (var row : parser) {
                if (row.toList().contains("_time")) {
                    header.clear();
                    for (int i=0;i<row.size();i++) header.put(row.get(i),i);
                } else if (!header.isEmpty() && row.size()>header.get("_time")) {
                    Instant time = Instant.parse(row.get(header.get("_time")));
                    String key = row.get(header.get("_field"));
                    String value = row.get(header.get("_value"));
                    var point = result.computeIfAbsent(time,t -> new Point(t,"simulated",new LinkedHashMap<>(),new LinkedHashMap<>()));
                    if (key.startsWith("quality_") && !"quality_code".equals(key)) {
                        point.quality().put(key.substring("quality_".length()),value);
                    } else if (!"quality_code".equals(key)) {
                        point.values().put(key,Double.parseDouble(value));
                    }
                }
            }
        }
        var rows = new ArrayList<>(result.values());
        return rows.subList(Math.max(0,rows.size()-60),rows.size());
    }

    private static String literal(String value) {
        return "\"" + value.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n")
                .replace("$"+"{","\\$"+"{") + "\"";
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"InfluxDB 暂不可用，遥测可重试");
    }
}
