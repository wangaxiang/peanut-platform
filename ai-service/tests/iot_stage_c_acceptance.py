"""Stage C alert rules against an isolated Compose database, MQTT broker and InfluxDB."""
from patrol_test_cleanup import fixture_catalog, fixture_field, with_fixture_cleanup
import json
import os
from time import monotonic, sleep
from uuid import uuid4

import paho.mqtt.client as mqtt
import requests

BASE = "http://backend:8080/api"
ADMIN = os.environ.get("PEANUT_PATROL_TEST_TOKEN")


def call(method, path, status=200, token=ADMIN, **kwargs):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    response = requests.request(method, BASE + path, headers=headers, timeout=18, **kwargs)
    assert response.status_code == status, (path, response.status_code, response.text[:700])
    return response.json()["data"]


def until(probe, timeout=42):
    end = monotonic() + timeout
    while monotonic() < end:
        value = probe()
        if value:
            return value
        sleep(.4)
    raise AssertionError("alert scenario timed out")


def rule(name, device, kind, **kwargs):
    return dict(name=name, scope="device", deviceId=device, kind=kind,
                durationSeconds=0, cooldownSeconds=90, severity="warning", enabled=True) | kwargs


@with_fixture_cleanup
def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") == "true" and ADMIN
    prefix = "qa-stage-c-" + uuid4().hex[:9]
    fixture_catalog("rule_prefixes", prefix)
    field = fixture_field(call, {"name": prefix,
        "geometry": '{"type":"Polygon","coordinates":[[[115.45,36.12],[115.5,36.12],[115.5,36.15],[115.45,36.12]]]}'})

    def simulator(name, settings=None):
        return call("POST", "/iot/simulator/devices", json={"deviceType":"soil_multi_sensor",
            "deviceName":prefix+" "+name, "fieldId":field,
            "settings":dict(sampleIntervalSeconds=5, randomSeed=117) | (settings or {})})["device"]

    def start(dev, scenario):
        call("POST", f"/iot/simulator/devices/{dev['id']}/start", json={"scenario":scenario})

    def alerts(dev=None, **params):
        return call("GET", "/iot/alerts", params={"fieldId":field, "deviceId":dev, "size":100} | params)["content"]

    def kind_alert(dev, kind):
        return next((row for row in alerts(dev) if row["kind"] == kind), None)

    dry = simulator("缺水")
    heat = simulator("高温")
    offline = simulator("离线")
    battery = simulator("低电")
    stuck = simulator("卡死")
    spike = simulator("尖峰", {"impactMetric":"soil_temp_c", "amplitude":35})
    dry_input = rule(prefix+" 缺水",dry["id"],"metric_threshold",metric="soil_moisture_vwc_pct",
        comparison="lt",threshold=36,recovery=36.5,durationSeconds=5,severity="critical")
    rules = [
        dry_input,
        rule(prefix+" 高温",heat["id"],"metric_threshold",metric="soil_temp_c",comparison="gt",threshold=29,recovery=27),
        rule(prefix+" 离线",offline["id"],"offline"),
        rule(prefix+" 低电",battery["id"],"low_battery",threshold=25,recovery=65),
        rule(prefix+" 卡死",stuck["id"],"sensor_stuck",metric="soil_temp_c",durationSeconds=5),
        rule(prefix+" 瞬时尖峰",spike["id"],"data_anomaly",metric="soil_temp_c",severity="info"),
        rule(prefix+" 持续尖峰保护",spike["id"],"metric_threshold",metric="soil_temp_c",comparison="gt",threshold=45,
             durationSeconds=10),
    ]
    for item in rules:
        call("POST", "/iot/alert-rules", json=item)
    trial = call("POST", "/iot/alert-rules/preview", json={"rule":dry_input,"deviceId":dry["id"],"value":28})
    assert trial["breached"] and trial["durationSeconds"] == 5
    assert alerts() == []
    call("POST", "/iot/alert-rules", status=400, json=dry_input | {"recovery":30})
    call("POST", "/iot/alert-rules", status=403, token="qa-stage-a-operator", json=dry_input)
    for target, scenario in [(dry,"soil_dry"),(heat,"high_temperature"),(battery,"low_battery"),
                              (stuck,"sensor_stuck"),(spike,"spike"),(offline,"normal")]:
        start(target,scenario)
    until(lambda: call("GET",f"/patrol/devices/{offline['id']}")["online"])
    start(offline,"device_offline")

    records = {}
    for target, kind in [(dry,"metric_threshold"),(heat,"metric_threshold"),(offline,"offline"),
                         (battery,"low_battery"),(stuck,"sensor_stuck"),(spike,"data_anomaly")]:
        records[target["id"]] = until(lambda: kind_alert(target["id"],kind))
    assert all(row["source"]=="simulated" for row in records.values())
    assert [row["kind"] for row in alerts(spike["id"])] == ["data_anomaly"]
    start(spike,"spike")
    sleep(6)
    assert len(alerts(spike["id"])) == 1, "cooldown admitted a second spike"
    print("Dryness, heat, offline, low battery, stuck and spike scenarios passed. Cooldown and single-sample guard passed.")

    def action(record, name, note, status=200, token=ADMIN):
        return call("POST", f"/iot/alerts/{record['id']}/{name}", status=status, token=token,json={"note":note})

    dry_row = records[dry["id"]]
    action(dry_row,"close","未解决",status=409)
    action(dry_row,"acknowledge","越权",status=403,token="qa-stage-a-operator")
    action(dry_row,"acknowledge","只读",status=403,token=None)
    action(dry_row,"acknowledge","开始检查")
    action(dry_row,"note","滴灌已检查")
    start(dry,"normal")
    until(lambda: alerts(dry["id"],status="resolved"))
    action(dry_row,"close","已恢复关闭")
    detail = call("GET", f"/iot/alerts/{dry_row['id']}")
    assert [op["action"] for op in detail["operations"]] == ["triggered","acknowledge","note","recovered","close"]
    assert detail["chart"]["unit"]=="%VWC" and detail["chart"]["points"]
    assert alerts(dry["id"],status="closed",severity="critical",source="simulated")[0]["id"] == dry_row["id"]
    start(offline,"normal")
    until(lambda: alerts(offline["id"],status="resolved"))
    heat_row = records[heat["id"]]
    # Leave the low battery alert active for browser workflow.
    action(heat_row,"resolve","人工处置")
    assert call("GET",f"/iot/alerts/{heat_row['id']}")["alert"]["status"]=="resolved"
    assert call("GET","/iot/alerts",token="qa-stage-a-operator")["totalElements"]==0
    call("GET",f"/iot/alerts/{dry_row['id']}",status=403,token="qa-stage-a-operator")
    print("Hysteresis recovery, notes, state transitions, trigger curve, scoped auth and history filters passed.")

    real=call("POST","/patrol/devices",json={"deviceSn":prefix+"-mqtt","deviceName":prefix+" MQTT",
              "deviceType":"other_sensor","fieldId":field})
    ident=real["id"]
    secret=call("POST",f"/patrol/devices/{ident}/credentials/rotate")["secret"]
    signal=call("POST","/iot/alert-rules",json=rule(prefix+" 低信号",None,"low_signal",scope="device_type",
                deviceType="other_sensor",threshold=30,recovery=40))
    fault=call("POST","/iot/alert-rules",json=rule(prefix+" 故障",None,"fault",scope="global"))
    timeout=call("POST","/iot/alert-rules",json=rule(prefix+" 数据超时",ident,"data_timeout",threshold=3))
    call("POST",f"/iot/alert-rules/{fault['id']}/disable")
    matching=call("GET","/iot/alert-rules",params={"deviceType":"other_sensor","deviceId":ident})
    assert {signal["id"],fault["id"],timeout["id"]} <= {item["id"] for item in matching}
    client=mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
    client.connect("emqx",1883)
    client.loop_start()
    try:
        def publish(seq, kind, **data):
            payload = {"messageId":str(seq),"bootId":"stage-c","sequence":seq,"credential":secret} | data
            client.publish(f"iot/{real['deviceSn']}/{kind}",json.dumps(payload),qos=1).wait_for_publish(timeout=5)

        publish(1,"status",faultCode="QA_FAULT",faultMessage="验收故障")
        for seq in range(2,6):
            sleep(.85)
            publish(seq,"status")
        until(lambda: kind_alert(ident,"data_timeout"))
        assert not kind_alert(ident,"fault")
        call("POST",f"/iot/alert-rules/{fault['id']}/enable")
        publish(6,"telemetry",metrics={"signal_strength_pct":15})
        assert until(lambda: kind_alert(ident,"low_signal"))["source"]=="real"
        assert until(lambda: kind_alert(ident,"fault"))["source"]=="real"
        publish(7,"status",faultCode=None,faultMessage=None)
        publish(8,"telemetry",metrics={"signal_strength_pct":95})
        until(lambda: len([a for a in alerts(ident,status="resolved") if a["kind"] in {"fault","low_signal","data_timeout"}])>=3)
        # These rules are not intended to remain active in QA after verification.
        for target in [signal,fault,timeout]:
            call("POST",f"/iot/alert-rules/{target['id']}/disable")
        moved_rule=call("POST","/iot/alert-rules",json=rule(prefix+" 移绑告警",ident,"low_signal",threshold=55,recovery=70))
        publish(9,"telemetry",metrics={"signal_strength_pct":18})
        incident=until(lambda: next((item for item in alerts(ident,status="active") if item["ruleId"]==moved_rule["id"]),None))
        new_field=fixture_field(call, {"name":prefix+"-moved",
            "geometry":'{"type":"Polygon","coordinates":[[[115.45,36.12],[115.5,36.12],[115.5,36.15],[115.45,36.12]]]}'})
        call("PUT",f"/patrol/devices/{ident}",json={"deviceSn":real["deviceSn"],"deviceName":real["deviceName"],
            "deviceType":real["deviceType"],"fieldId":new_field})
        recovered=until(lambda: next((item for item in alerts(ident,status="resolved") if item["id"]==incident["id"]),None))
        assert recovered["fieldId"]==field
        call("POST",f"/iot/alert-rules/{moved_rule['id']}/disable")
    finally:
        client.disconnect()
        client.loop_stop()
    print("Credentialed MQTT fault, low signal, no-first-reading timeout and field reassignment passed.")
    with open("/tmp/iot-stage-c-fixture.json","w",encoding="utf-8") as file:
        json.dump({"field":field,"prefix":prefix,"battery":records[battery["id"]],"device":battery},file)


if __name__ == "__main__":
    main()
