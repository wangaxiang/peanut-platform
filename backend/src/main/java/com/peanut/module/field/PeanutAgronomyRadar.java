package com.peanut.module.field;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;

@Service
public class PeanutAgronomyRadar {
    public record Scenario(boolean active,String code,String name,LocalDate simulatedDate) {}
    public record Factor(String label,String value,String level) {}
    public record Action(String level,String title,String summary,String ctaLabel,String ctaRoute) {}
    public record Aflatoxin(String level,int score,String headline,List<Factor> factors,String advice) {}
    public record GrowthControl(String status,String headline,boolean canSprayNow,List<Factor> factors,
                                List<String> recommendedAgents,String advice,String ctaRoute) {}
    public record Harvest(String status,Integer progressPct,Long daysRemaining,LocalDate estimatedStartDate,
                          LocalDate estimatedEndDate,int clearDryDaysAhead,String headline,List<Factor> factors,String advice) {}
    public record RadarReport(long fieldId,String fieldName,String growthStage,Long daysAfterSow,int varietyCycleDays,
                              Scenario scenario,Action priorityAction,Aflatoxin aflatoxin,GrowthControl growthControl,
                              Harvest harvestWindow) {}
    record Input(long id,String name,String stage,Long days,int cycle,LocalDate date,Scenario scenario,
                 Double fc,Double soil,Double air,Double humidity,Double ndvi,Double green,FieldWeather.SprayWindow spray,
                 List<FieldWeather.Day> forecast) {}

    private final FieldService fields;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final DemoScenarioService scenarios;
    private final Clock clock;

    PeanutAgronomyRadar(FieldService fields,FieldOverview overview,FieldWeather weather,DemoScenarioService scenarios,Clock clock) {
        this.fields=fields; this.overview=overview; this.weather=weather; this.scenarios=scenarios; this.clock=clock;
    }

    public RadarReport read(long id) {
        return scenarios.with(scenarios.snapshot(),()->{
            var field=fields.get(id);
            var metrics=overview.metrics(List.of(id)).stream().findFirst().orElseThrow(()->FieldService.fieldNotFound(id));
            var air=weather.current(id);
            var scene=scenarios.status();
            var date=scene.active()?scene.simulatedDate():LocalDate.ofInstant(clock.instant(),Agronomy.ZONE);
            boolean soilTrusted=!metrics.soilTempStale() && (!"simulated".equals(metrics.soilTempSource()) || scene.active());
            boolean moistureTrusted=!metrics.moistureStale() && (!"simulated".equals(metrics.moistureSource()) || scene.active());
            var ndvi=metrics.ndviStale() || metrics.ndviSimulated()?null:metrics.ndviStats();
            return evaluate(new Input(id,field.name(),field.currentGrowthStage(),field.daysAfterSow(),scene.active()?125:field.varietyCycleDays(),date,
                    new Scenario(scene.active(),scene.code(),scene.name(),scene.simulatedDate()),
                    moistureTrusted?metrics.relativeFcPct():null,soilTrusted?metrics.soilTempC():null,
                    air==null?null:air.value(),air==null?null:air.humidityPct(),number(ndvi,"mean"),number(ndvi,"green_pct"),
                    weather.sprayWindow(id),weather.radarDays(id)));
        });
    }

    static RadarReport evaluate(Input data) {
        var days=data.forecast().stream().filter(d->d.date().isAfter(data.date()) && !d.date().isAfter(data.date().plusDays(6)))
                .sorted(Comparator.comparing(FieldWeather.Day::date)).toList();
        var fungus=aflatoxin(data,days);
        var control=growth(data);
        int cycle=data.cycle()>0?data.cycle():125;
        var harvest=harvest(data,days,cycle);
        return new RadarReport(data.id(),data.name(),data.stage(),data.days(),cycle,data.scenario(),
                priority(data,fungus,control,harvest),fungus,control,harvest);
    }

    private static Aflatoxin aflatoxin(Input d,List<FieldWeather.Day> days) {
        if (!"饱果期".equals(d.stage()) && !"收获期".equals(d.stage())) {
            return new Aflatoxin("inactive",0,"当前阶段暂未开启",List.of(),"当前为"+d.stage()+"，饱果期将开启黄曲霉收获前风险监测。");
        }
        var factors=new ArrayList<Factor>();
        int score=0;
        if (d.soil()!=null) {
            int heat=d.soil()>=30?60:d.soil()>=28?25:0;
            score+=heat;
            factors.add(new Factor("根区地温",value(d.soil(),"°C"),heat==60?"high":heat>0?"warn":"ok"));
        }
        if (d.air()!=null) {
            int heat=d.air()>=32?20:d.air()>=30?10:0;
            score+=heat;
            factors.add(new Factor("当前气温",value(d.air(),"°C"),heat>0?"warn":"ok"));
        }
        if (d.fc()!=null) {
            int soil=d.fc()<45?40:d.fc()>70?60:0;
            score+=soil;
            factors.add(new Factor(d.fc()<45?"干旱胁迫":d.fc()>70?"偏湿胁迫":"土壤相对含水量",
                    value(d.fc(),"% FC"),soil>0?"high":"ok"));
        }
        if (d.humidity()!=null && d.humidity()>=85) {
            score+=10;
            factors.add(new Factor("空气湿度",value(d.humidity(),"%"),"warn"));
        }
        for (int i=1;i<days.size();i++) {
            var first=days.get(i-1);
            var second=days.get(i);
            if (second.date().equals(first.date().plusDays(1)) && atLeast(first.precipitationMm(),5) && atLeast(second.precipitationMm(),5)) {
                score+=60;
                factors.add(new Factor("连续降雨","预报连续 2 天至少 5 mm","high"));
                break;
            }
        }
        int bounded=Math.min(100,score);
        String level=bounded>=60?"high":bounded>=28?"medium":"low";
        String headline=switch(level){case "high"->"收获前风险偏高";case "medium"->"加强荚果巡查";default->"当前风险低";};
        String advice="分点检查荚果成熟度、裂果和霉变，适熟时优先安排晴天起收，及时分拣与干燥。";
        if (d.fc()!=null && d.fc()>70) advice="先排除积水并检查荚果，成熟后避开湿土起收，采后及时干燥。";
        if (factors.isEmpty()) advice="当前缺少有效田间读数，请取样核实荚果状态并补齐气象信息。";
        return new Aflatoxin(level,bounded,headline,List.copyOf(factors),advice);
    }

    private static GrowthControl growth(Input d) {
        String field="&fieldId="+d.id();
        String water="#/operations?tab=irrigation"+field;
        String review="#/operations?tab=studio"+field;
        boolean late=List.of("饱果期","收获期","已收获/休耕").contains(d.stage()) || d.days()!=null && d.days()>78;
        if (late) return new GrowthControl("passed","控旺窗口已过",false,List.of(),List.of(),"以核实成熟度和收获准备为主。",null);
        if (d.days()==null || d.days()<0) return new GrowthControl("inactive","等待生育期资料",false,List.of(),List.of(),"补齐播种日期或校准生育期后评估。",null);
        if (d.days()<50 || !List.of("花针期","结荚期").contains(d.stage())) {
            return new GrowthControl("not_due","未到控旺窗口",false,List.of(),List.of(),"花针后期至结荚期，结合田间株高与冠层信号复核。",null);
        }
        var factors=new ArrayList<Factor>();
        if (d.fc()!=null) factors.add(new Factor("土壤相对含水量",value(d.fc(),"% FC"),d.fc()<55?"warn":"ok"));
        if (d.ndvi()!=null) factors.add(new Factor("NDVI 均值",String.format(Locale.ROOT,"%.2f",d.ndvi()),d.ndvi()>=.76?"warn":"ok"));
        if (d.green()!=null) factors.add(new Factor("高长势分区",value(d.green(),"%"),d.green()>=85?"warn":"ok"));
        if (d.fc()!=null && d.fc()<55) return new GrowthControl("drought_hold","干旱时暂停化控",false,List.copyOf(factors),List.of(),
                "墒情偏旱，暂缓化控以免抑制结荚。先复核根区墒情，回稳后再看株高。",water);
        if (!atLeast(d.ndvi(),.76) && !atLeast(d.green(),85)) return new GrowthControl("not_due","尚无明确旺长信号",false,
                List.copyOf(factors),List.of(),"先巡查株高与封垄程度，避免预防性盲目化控。",null);
        var agents=List.of("调环酸钙","多效唑");
        if (d.spray()==null || !"potential".equals(d.spray().status())) {
            factors.add(new Factor("施药条件",d.spray()!=null && "avoid".equals(d.spray().status())?"当前有雨或风力偏大":"缺少有效风雨信息","warn"));
            return new GrowthControl("rain_wait","雨后复核控旺",false,List.copyOf(factors),agents,
                    "先排涝。未来 48 小时留意无雨、低风晴窗，待可作业后复核株高和药剂登记标签。",review);
        }
        return new GrowthControl("window_open","黄金控旺窗已开启",true,List.copyOf(factors),agents,
                "建议 3 天内实测株高和旺长程度，达到田间标准后按登记标签实施。",review);
    }

    private static Harvest harvest(Input d,List<FieldWeather.Day> days,int cycle) {
        if ("已收获/休耕".equals(d.stage())) return new Harvest("harvested",100,0L,null,null,0,"已收获",List.of(),"关注采后晾晒与储藏。");
        if (d.days()==null || d.days()<0) return new Harvest("unknown",null,null,null,null,0,"待补齐播种日期",List.of(),"完善档案后估算成熟和起收时间。");
        int progress=(int)Math.min(100,Math.round(d.days().doubleValue()*100/cycle));
        long remaining=Math.max(0,cycle-d.days());
        LocalDate maturity=d.date().plusDays(remaining);
        int clear=0;
        LocalDate expected=d.date().plusDays(1);
        for (var day:days) {
            if (!day.date().equals(expected) || !dry(day)) break;
            clear++;
            expected=expected.plusDays(1);
        }
        boolean laterRain=false;
        if (clear>0) {
            LocalDate firstAfter=expected;
            laterRain=days.stream().anyMatch(day->day.date().equals(firstAfter) &&
                    (atLeast(day.precipitationMm(),10) || atLeast(day.precipitationProbabilityPct(),75)));
        }
        var factors=new ArrayList<Factor>();
        factors.add(new Factor("品种参考周期",cycle+" 天","ok"));
        factors.add(new Factor("预计距成熟",remaining==0?"接近参考成熟期":remaining+" 天",remaining<=10?"warn":"ok"));
        if (clear>0) factors.add(new Factor("未来连续晴窗",clear+" 天","ok"));
        if (remaining<=10 && laterRain) {
            factors.add(new Factor("后段天气","随后有明显降雨","high"));
            return new Harvest("urgent_before_rain",progress,remaining,d.date().plusDays(1),d.date().plusDays(clear),clear,
                    "雨前 "+clear+" 天晴窗",List.copyOf(factors),"先分点抽样验熟，适收地块抓紧晴窗起收，减少烂果、发芽和霉变。");
        }
        if (remaining<=7 && clear>=2) return new Harvest("optimal",progress,remaining,d.date().plusDays(1),d.date().plusDays(clear),
                clear,"近期具备起收晴窗",List.copyOf(factors),"核对荚果成熟度和土壤作业性，适熟时安排晴天起收。");
        if (remaining<=20) return new Harvest("approaching",progress,remaining,maturity.minusDays(3),maturity.plusDays(4),clear,
                "临近成熟，准备起收",List.copyOf(factors),"准备机具并滚动核对降雨预报，抽样验熟后确定起收日期。");
        return new Harvest("early",progress,remaining,maturity.minusDays(3),maturity.plusDays(4),clear,
                "继续按生育期管理",List.copyOf(factors),"成熟日期是品种周期估算，后续结合田间荚果成熟度校正。");
    }

    private static Action priority(Input d,Aflatoxin fungus,GrowthControl control,Harvest harvest) {
        String field="&fieldId="+d.id();
        String water="#/operations?tab=irrigation"+field;
        String patrol="#/patrol/missions?fieldId="+d.id();
        if ("urgent_before_rain".equals(harvest.status()) || "high".equals(fungus.level())) {
            return new Action("high","urgent_before_rain".equals(harvest.status())?"先验熟，抓紧雨前晴窗":"优先核查荚果与霉变",
                    "urgent_before_rain".equals(harvest.status())?harvest.advice():fungus.advice(),"查看巡田任务",patrol);
        }
        if ("rain_wait".equals(control.status())) return new Action("warn","先排涝，雨后复核控旺",
                "暂停补灌，沿垄检查排水与叶斑。天气转稳后复核旺长和施药条件。","查看水肥状态",water);
        if ("window_open".equals(control.status())) return new Action("warn","3 天内复核控旺",
                control.advice(),"查看作业方案",control.ctaRoute());
        if (d.fc()!=null && d.fc()<Agronomy.moistureRange(d.stage()).min() && !"harvested".equals(harvest.status())) {
            return new Action("warn","花针期".equals(d.stage())?"先补墒，再复核钙供应":"复核墒情，按需补灌",
                    "花针期".equals(d.stage())?"根区偏旱，宜先小水补墒，结合田间确认是否需要用水溶性钙肥。"
                            :"根区墒情低于当前生育期下限，现场核实后安排补灌。","去水肥控制补灌",water);
        }
        if ("optimal".equals(harvest.status())) return new Action("warn","抽样验熟并安排起收",harvest.advice(),"查看巡田任务",patrol);
        return new Action("ok","按计划巡田","优先核对当前生育进度和田间长势，有异常再安排专项作业。","查看巡田任务",patrol);
    }

    private static boolean dry(FieldWeather.Day day) {
        return day.precipitationMm()!=null && day.precipitationMm()<1 && day.precipitationProbabilityPct()!=null
                && day.precipitationProbabilityPct()<40 && ("晴".equals(day.condition()) || "多云".equals(day.condition()));
    }
    private static boolean atLeast(Double value,double limit) { return value!=null && value>=limit; }
    private static String value(double v,String unit) { return String.format(Locale.ROOT,"%.1f %s",v,unit); }
    private static Double number(JsonNode node,String key) { return node!=null && node.path(key).isNumber()?node.path(key).asDouble():null; }
}
