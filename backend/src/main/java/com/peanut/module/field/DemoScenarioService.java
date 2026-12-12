package com.peanut.module.field;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DemoScenarioService {
    private record WeatherDay(String condition,double high,double low,double probability,double rain,double wind) {}
    public enum Scenario {
        LIVE("live","真实实况","按地块档案、传感器和当地天气查看。",null,null,0,0,"",0,0,0,0,0,0,0,0,0),
        FLOWERING("flowering_drought","花针期干旱缺钙","连续晴热，花针入土阶段需要复核墒情与钙供应。",
                MonthDay.of(7,15),"花针期",48,31.2,"晴",46,7.2,0,10,43,26.8,0.58,68,24),
        POD("pod_rain_lodging","结荚期连阴雨 · 旺长与叶斑病并发","连阴雨叠加旺长信号，先排涝，再利用晴窗复核叶斑和控旺。",
                MonthDay.of(8,8),"结荚期",64,27.4,"雨",88,14.5,2.4,85,78.5,25.2,0.84,92,6),
        HARVEST("filling_aflatoxin_harvest","饱果后期干热胁迫 · 黄曲霉高危抢收","地温升高、土壤偏旱，后段强降雨压缩起收窗口。",
                MonthDay.of(9,16),"饱果期",116,33.5,"晴",42,8.5,0,15,39,30.8,0.61,64,28);

        final String code,name,description,stage,condition;
        final MonthDay date;
        final int days;
        final double air,humidity,wind,rain,probability,fc,soil,ndvi,green,yellow;
        Scenario(String code,String name,String description,MonthDay date,String stage,int days,
                 double air,String condition,double humidity,double wind,double rain,double probability,
                 double fc,double soil,double ndvi,double green,double yellow) {
            this.code=code; this.name=name; this.description=description; this.date=date; this.stage=stage; this.days=days;
            this.air=air; this.condition=condition; this.humidity=humidity; this.wind=wind; this.rain=rain;
            this.probability=probability; this.fc=fc; this.soil=soil; this.ndvi=ndvi; this.green=green; this.yellow=yellow;
        }

        WeatherDay forecast(int offset) {
            if (this==FLOWERING) return new WeatherDay("晴",31+offset%3,22+offset%3,offset<=2?10:15,0,7+offset%3);
            if (this==POD) return offset<=3
                    ? new WeatherDay("雨",27,23,offset==2?85:75,12+2*offset,14+offset%3)
                    : new WeatherDay("多云",29,22,15,0,8);
            return switch (offset) {
                case 4 -> new WeatherDay("大雨",29,22,85,24,15);
                case 5 -> new WeatherDay("中雨",27,21,80,18,14);
                case 6 -> new WeatherDay("阴",28,21,25,0,8);
                default -> new WeatherDay("晴",32+offset%3,23,offset==2?15:10,0,8.5);
            };
        }
    }

    public record Option(String code,String name,String description,LocalDate simulatedDate) {}
    public record Status(boolean active,String code,String name,String description,LocalDate simulatedDate,List<Option> options) {}
    private final Clock clock;
    private final AtomicReference<Scenario> selected=new AtomicReference<>(Scenario.LIVE);
    private final ThreadLocal<Scenario> bound=new ThreadLocal<>();

    DemoScenarioService(Clock clock) { this.clock=clock.withZone(Agronomy.ZONE); }

    public Scenario snapshot() {
        var override=bound.get();
        return override==null?selected.get():override;
    }
    public boolean active() { return snapshot()!=Scenario.LIVE; }

    public <T> T with(Scenario scenario,Supplier<T> request) {
        var previous=bound.get();
        bound.set(scenario);
        try { return request.get(); }
        finally { if (previous==null) bound.remove(); else bound.set(previous); }
    }
    public <T> T live(Supplier<T> read) { return with(Scenario.LIVE,read); }

    LocalDate date(Scenario scenario) {
        LocalDate today=LocalDate.now(clock);
        return scenario.date==null?today:scenario.date.atYear(today.getYear());
    }
    Instant time(Scenario scenario) {
        return date(scenario).atTime(10,0).atZone(Agronomy.ZONE).toInstant();
    }
    public Status status() {
        var scenario=snapshot();
        var entry=option(scenario);
        return new Status(scenario!=Scenario.LIVE,entry.code(),entry.name(),entry.description(),entry.simulatedDate(),
                Arrays.stream(Scenario.values()).map(this::option).toList());
    }
    Status activate(String code) {
        var scenario=Arrays.stream(Scenario.values()).filter(option->option.code.equals(code)).findFirst()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.BAD_REQUEST,"未知演练情景"));
        selected.set(scenario);
        return status();
    }
    private Option option(Scenario s) {
        return new Option(s.code,s.name,s.description,s==Scenario.LIVE?null:date(s));
    }

    List<FieldWeather.Day> days(Scenario s) {
        return IntStream.rangeClosed(0,6).mapToObj(i->{
            var d=i==0?new WeatherDay(s.condition,Math.ceil(s.air),22,s.probability,s.rain,s.wind):s.forecast(i);
            return new FieldWeather.Day(date(s).plusDays(i),d.condition,d.high,d.low,d.probability,d.rain,d.wind);
        }).toList();
    }

    Agronomy.Growth growth(Scenario s,Agronomy.Growth real) {
        return s==Scenario.LIVE?real:new Agronomy.Growth(s.stage,"scenario",(long)s.days,null);
    }

    FieldOverview.Metrics metrics(Scenario s,FieldOverview.Metrics real,Double capacity,ObjectMapper json) {
        if (s==Scenario.LIVE) return real;
        var sample=time(s).atZone(Agronomy.ZONE).toOffsetDateTime();
        var ndvi=json.createObjectNode().put("mean",s.ndvi).put("green_pct",s.green).put("yellow_pct",s.yellow)
                .put("red_pct",100-s.green-s.yellow);
        return new FieldOverview.Metrics(real.fieldId(),s.fc,"scenario",sample,s.soil,"scenario",sample,
                ndvi,sample,false,real.onlineDeviceCount(),real.activeAlertCount(),real.unclosedAlertCount(),
                false,false,false,capacity==null?null:capacity*s.fc/100);
    }
}
