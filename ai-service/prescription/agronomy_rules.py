"""Peanut prescription reference rates, guardrails, and shared area-weighted totals."""
import math
from typing import Annotated, Literal

from pydantic import BaseModel, Field, model_validator

from pest_detection.catalog import SAMPLES


Stage = Literal["播种期", "出苗期", "苗期", "花针期", "结荚期", "饱果期", "收获期", "已收获", "休耕", "已收获/休耕"]
SoilType = Literal["沙壤土", "壤土", "黏壤土"]
NonNegative = Annotated[float, Field(ge=0, allow_inf_nan=False)]
MapType = Literal["fertilize", "spray"]
SourceMode = Literal["ndvi_soil", "pest_hotspot", "template_manual"]
DORMANT = {"收获期", "已收获", "休耕", "已收获/休耕"}
MIDSEASON = {"花针期", "结荚期"}
BASELINE_NOTE = "未检测到土壤养分传感器，按土壤类型参考值估算，请结合田间实际微调"
LABEL_NOTICE = "作业前核对农药登记证与标签安全间隔期，并按具体制剂标签核对作物、防治对象、剂量和施用方式"
SOIL_REFERENCE = {"沙壤土": (65, 14, 85), "壤土": (85, 22, 120), "黏壤土": (105, 28, 155)}

# Planning references by formulation, with indicative yuan per L/kg of formulated product.
CHEMICALS = {
    "leaf_spot": ("80%代森锰锌可湿性粉剂", 65, "g/亩", 45, ("戊唑醇", "苯甲·嘧菌酯"), "叶面喷雾"),
    "rust": ("19%啶氧·丙环唑悬浮剂", 65, "mL/亩", 120, ("百菌清", "烯唑醇"), "叶面喷雾"),
    "stem_rot": ("36%甲基硫菌灵悬浮剂", 34, "mL/亩", 65, ("噻呋·戊唑醇", "苯醚甲环唑"), "茎基部喷淋"),
    "southern_blight": ("240克/升噻呋酰胺悬浮剂", 21, "mL/亩", 280, ("氟酰胺", "唑醚·氟酰胺"), "茎基部施药"),
    "aphid": ("25%噻虫嗪水分散粒剂", 7, "g/亩", 160, ("啶虫脒", "溴氰菊酯"), "叶面喷雾"),
    "spider_mite": ("240克/升螺螨酯悬浮剂", 15, "mL/亩", 240, ("阿维菌素", "联苯肼酯"), "叶面喷雾"),
    "grub": ("2.5%高效氟氯氰菊酯乳油", 40, "mL/亩", 90, ("白僵菌", "绿僵菌"), "根区喷淋"),
    "bollworm": ("20%氯虫苯甲酰胺悬浮剂", 9, "mL/亩", 700, ("茚虫威", "甲氨基阿维菌素苯甲酸盐"), "叶面喷雾"),
}

# The four rates are kg/mu of pure N, P2O5, K2O, and CaO equivalent.
PRODUCTS = (
    ("尿素", "n", 0.46, 50, 2.4),
    ("过磷酸钙", "p2o5", 0.16, 50, 0.9),
    ("硫酸钾", "k2o", 0.50, 50, 3.8),
    ("农用石膏", "cao", 0.22, 25, 0.8),
)
AMOUNT_KEYS = ("amount_n", "amount_p", "amount_k", "amount_ca")


class Weather(BaseModel):
    wind_speed_m_s: NonNegative | None = None
    rain_probability_pct: float | None = Field(None, ge=0, le=100, allow_inf_nan=False)
    forecast_max_rain_prob_48h_pct: float | None = Field(None, ge=0, le=100, allow_inf_nan=False)
    rainfall_mm: NonNegative | None = None
    is_raining: bool = False
    temperature_c: float | None = Field(None, allow_inf_nan=False)


class PrescriptionConfig(BaseModel):
    map_type: MapType
    source_mode: SourceMode | None = None
    growth_stage: Stage
    applicator_mode: Literal["drone", "boom_sprayer", "spreader", "manual"] = "drone"
    target_yield_kg_mu: float = Field(350, ge=200, le=600)
    target_pest_code: str | None = None
    water_volume_l_per_mu: NonNegative | None = Field(None, gt=0)
    tank_capacity_l: NonNegative | None = Field(None, gt=0)
    weather: Weather | None = None
    days_to_harvest: NonNegative | None = None

    @model_validator(mode="after")
    def check_mode(self):
        if self.map_type == "spray":
            if self.target_pest_code not in SAMPLES:
                raise ValueError("施药处方需要有效的 target_pest_code")
            if self.source_mode == "ndvi_soil":
                raise ValueError("施药处方支持 pest_hotspot 或 template_manual")
        elif self.source_mode == "pest_hotspot":
            raise ValueError("施肥处方支持 ndvi_soil 或 template_manual")
        return self


def fertilizer_reference(config):
    stage = config.growth_stage
    scale = (config.target_yield_kg_mu / 350) ** 0.75
    if stage in DORMANT:
        return (0, 0, 0, 0), "当前生育期停止施肥"
    if stage in MIDSEASON:
        return (0.9 * scale, 3.5 * scale, 5 * scale, min(25, max(10, 16 * scale))), "花针至结荚期控氮、补磷增钾并重点补钙"
    if stage == "饱果期":
        return (0, 1.8 * scale, 3.2 * scale, 0), "饱果期停氮，补磷钾防早衰"
    return (3.2 * scale, 3 * scale, 3.4 * scale, 0), "播种至苗期平衡补充氮磷钾，促根壮苗"


def fertilizer_zone(config, soil, ndvi, manual):
    reference, reason = fertilizer_reference(config)
    factors = [1.0] * 3 if manual else [
        min(1.2, max(0.45, 1 - 0.45 * (value - target) / target))
        for value, target in zip(soil, (75, 18, 100))
    ]
    if not manual and ndvi is not None:
        factors[0] *= min(1.1, max(0.65, 1 + (0.65 - ndvi)))
    rates = [base * factor for base, factor in zip(reference[:3], factors)] + [reference[3]]
    advisory = None
    if config.growth_stage in MIDSEASON and ndvi is not None and ndvi >= 0.78:
        rates[0] = 0
        advisory = "长势偏旺，已自动停氮，建议视田间株高喷施调环酸钙/多效唑控旺"
    ratio = sum(rates[:3]) / sum(reference[:3]) if any(reference[:3]) else 0
    level = "skip" if not any(rates) else "low" if ratio < 0.85 else "high" if ratio > 1.05 else "medium"
    return {
        **dict(zip(AMOUNT_KEYS, (round(rate, 3) for rate in rates))),
        "rate_level": level,
        "reason": reason + ("，按均匀参考值生成" if manual else "，按分区土壤养分与可用长势数据调整"),
        "advisory": advisory,
    }


def spray_zone(config, distance, ndvi, uniform):
    _, base, unit, _, _, _ = CHEMICALS[config.target_pest_code]
    if config.growth_stage in DORMANT:
        level, factor, risk, reason = "skip", 0, 0, "当前生育期停止施药"
    elif uniform:
        level, factor, risk, reason = "medium", 1, None, "按全田均匀参考剂量生成模板"
    elif distance <= 18:
        level, factor, risk, reason = "high", 1.15, 1, "命中热点或距热点不超过18米，重点防治"
    elif distance <= 40 or (ndvi is not None and ndvi < 0.45):
        level, factor, risk, reason = "medium", 0.85, 0.65, "邻近热点或存在NDVI胁迫，预防保护"
    elif ndvi is not None and ndvi >= 0.65:
        level, factor, risk, reason = "skip", 0, 0, "远离热点且长势健康，免喷"
    else:
        level, factor, risk, reason = "low", 0.4, 0.25, "远离热点，轻量预防"
    water = config.water_volume_l_per_mu
    if water is None:
        water = 2.0 if config.applicator_mode == "drone" else 30.0
    return dict(dose_per_mu=round(base * factor, 3), dose_unit=unit,
                water_l_per_mu=water if factor else 0, rate_level=level,
                risk_score=risk, reason=reason)


def guardrails(config):
    items = []
    if config.growth_stage in DORMANT:
        items.append(dict(level="block", code="harvest_stage", message="当前为收获期、已收获或休耕，停止作业"))
    if config.days_to_harvest is not None and config.days_to_harvest < 14:
        items.append(dict(level="block", code="harvest_near", message="距预计收获不足14天，暂缓作业"))
    weather = config.weather
    if weather is not None:
        if (config.map_type == "spray" and weather.wind_speed_m_s is not None
                and weather.wind_speed_m_s > 4):
            items.append(dict(level="block", code="wind", message="风速超过4.0 m/s，暂停施药"))
        if (weather.is_raining or (weather.rainfall_mm is not None and weather.rainfall_mm > 0)
                or (weather.rain_probability_pct is not None and weather.rain_probability_pct >= 60)):
            items.append(dict(level="block", code="rain", message="正在降雨、监测到降雨或降雨概率达到60%，暂停作业"))
        elif weather.forecast_max_rain_prob_48h_pct is not None and weather.forecast_max_rain_prob_48h_pct >= 60:
            items.append(dict(level="warn", code="rain_forecast_48h",
                              message="未来 48 小时降水/降雪概率达 60% 以上，存在养分淋溶或药液冲刷风险，建议避开降水窗口"))
        if weather.temperature_c is not None:
            if weather.temperature_c <= 0:
                items.append(dict(level="block", code="freeze",
                                  message="当前气温 ≤ 0°C 处于冰冻低温期，根系停滞且易产生药害/肥害，暂停露地施肥与施药"))
            elif weather.temperature_c < 12:
                items.append(dict(level="warn", code="low_temp",
                                  message="当前气温低于花生有效生长基温 12°C，吸收效率偏低，建议待气温回升后作业"))
            elif weather.temperature_c > 32:
                items.append(dict(level="warn", code="heat", message="气温超过32°C，建议避开高温时段"))
    if config.map_type == "spray":
        items.append(dict(level="warn", code="pesticide_label", message=LABEL_NOTICE))
        method = CHEMICALS[config.target_pest_code][-1]
        if method != "叶面喷雾":
            level = "block" if config.applicator_mode == "drone" else "warn"
            items.append(dict(level=level, code="application_method", message=f"该参考方案需{method}，请核对设备与标签要求"))
    elif config.growth_stage in MIDSEASON:
        items.append(dict(level="warn", code="calcium_reference",
                          message="补钙参考量按纯CaO计，折合石膏的用量较高，请结合测土结果和当地施肥指导复核"))
    if not items:
        items.append(dict(level="ok", code="no_threshold_exceeded", message="已提供的数据未触发作业阈值"))
    return items


def comparison(baseline, actual, saving_cost):
    return dict(saving_pct=round(100 * (baseline - actual) / baseline, 2) if baseline else 0,
                estimated_saving_yuan=round(saving_cost, 2))


def summarize(zones, config):
    rows = [feature["properties"] for feature in zones["features"]]
    area = math.fsum(row["area_mu"] for row in rows)
    notes = []
    if any(row.get("soil_source") == "soil_type_baseline" for row in rows):
        notes.append(BASELINE_NOTE)
    if config.source_mode != "template_manual":
        missing = sum(row.get("ndvi_mean") is None for row in rows)
        if missing:
            notes.append(f"{missing} 个分区无有效NDVI像元，按其余可用数据估算")
    result = dict(total_area_mu=round(area, 6), dataQualityNotes=notes)
    if config.map_type == "fertilize":
        rates, _ = fertilizer_reference(config)
        actual = [math.fsum(row[key] * row["area_mu"] for row in rows) for key in AMOUNT_KEYS]
        uniform_kg = [rate * area / fraction for rate, (_, _, fraction, _, _) in zip(rates, PRODUCTS)]
        actual_kg = [total / product[2] for total, product in zip(actual, PRODUCTS)]
        products = [
            dict(name=name, nutrient=key, nutrient_fraction=fraction, total_kg=round(kg, 3),
                 bag_kg=bag, reference_bags=math.ceil(kg / bag), reference_price_yuan_per_kg=price)
            for kg, (name, key, fraction, bag, price) in zip(actual_kg, PRODUCTS)
        ]
        cost = sum((baseline - applied) * product[4]
                   for baseline, applied, product in zip(uniform_kg, actual_kg, PRODUCTS))
        result.update({f"total_{product[1]}_kg": round(total, 3) for total, product in zip(actual, PRODUCTS)})
        result.update(comparison(sum(uniform_kg), sum(actual_kg), cost),
                      commercial_fertilizers=products, uniform_product_kg=round(sum(uniform_kg), 3))
        return result

    if any(row.get("uniform_reference") for row in rows):
        notes.append("按全田均匀参考剂量生成模板" if config.source_mode == "template_manual"
                     else "无病虫害热点且无有效NDVI，按全田均匀参考剂量生成模板")
    _, base, unit, price, _, _ = CHEMICALS[config.target_pest_code]
    if any(row["dose_unit"] != unit for row in rows):
        raise ValueError(f"dose_unit 必须与参考制剂一致（{unit}）")
    dose = math.fsum(row["dose_per_mu"] * row["area_mu"] for row in rows if row["rate_level"] != "skip")
    water = math.fsum(row["water_l_per_mu"] * row["area_mu"] for row in rows
                      if row["rate_level"] != "skip" and row["dose_per_mu"] > 0)
    tank = config.tank_capacity_l
    if tank is None:
        tank = 30.0 if config.applicator_mode == "drone" else 300.0
    trips = math.ceil(water / tank)
    baseline = 0 if config.growth_stage in DORMANT else base * area
    result.update(comparison(baseline, dose, (baseline - dose) * price / 1000),
                  total_dose=round(dose, 3), dose_unit=unit, total_water_l=round(water, 3),
                  uniform_dose=round(baseline, 3), tank_capacity_l=tank, tank_count=trips,
                  dose_per_tank=round(dose / trips, 3) if trips else 0,
                  reference_price_yuan_per_l_or_kg=price)
    return result
