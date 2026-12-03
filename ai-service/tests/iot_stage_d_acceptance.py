"""Stage D API acceptance against a disposable real Compose stack."""
from patrol_test_cleanup import fixture_catalog, fixture_field, with_fixture_cleanup
import csv
import io
import json
import os
from datetime import datetime, timedelta, timezone
from time import monotonic, sleep
from uuid import uuid4

import paho.mqtt.client as mqtt
import requests


BASE="http://backend:8080/api"
ADMIN=os.environ.get("PEANUT_PATROL_TEST_TOKEN")
OPERATOR="qa-stage-a-operator"


def call(method,path,status=200,token=ADMIN,**kwargs):
    headers={"Authorization":f"Bearer {token}"} if token else {}
    response=requests.request(method,BASE+path,timeout=18,headers=headers,**kwargs)
    assert response.status_code==status,(path,response.status_code,response.text[:800])
    return response.json()["data"]


def until(probe,timeout=25):
    end=monotonic()+timeout
    while monotonic()<end:
        result=probe()
        if result:
            return result
        sleep(.35)
    raise AssertionError("fixture did not reach the expected state")


@with_fixture_cleanup
def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST")=="true" and ADMIN
    prefix="qa-stage-d-"+uuid4().hex[:8]
    fixture_catalog("groups", prefix+" 分组")
    field=fixture_field(call, {"name":prefix,
        "geometry":'{"type":"Polygon","coordinates":[[[115.45,36.12],[115.5,36.12],[115.5,36.15],[115.45,36.12]]]}'})
    sim=call("POST","/iot/simulator/devices",json={"deviceName":prefix+" 无坐标模拟站","deviceType":"soil_multi_sensor",
                    "fieldId":field,"settings":{"sampleIntervalSeconds":5}})["device"]
    real=call("POST","/patrol/devices",json={"deviceName":prefix+" 实体气象站","deviceSn":prefix+"-weather",
              "deviceType":"weather_station","fieldId":field,"longitude":115.46,"latitude":36.13,
              "firmwareVersion":"3.2.1","capabilities":{"apiToken":"not-exported","mount":"upper"}})
    record=real["id"]
    call("POST",f"/iot/simulator/devices/{sim['id']}/start",json={"scenario":"normal"})
    until(lambda:call("GET",f"/iot/devices/{sim['id']}/telemetry/raw")["totalElements"])
    rule=call("POST","/iot/alert-rules",json={"name":prefix+" 告警下钻","scope":"device","deviceId":sim["id"],
        "kind":"metric_threshold","metric":"soil_temp_c","comparison":"gt","threshold":10,
        "durationSeconds":0,"cooldownSeconds":90,"severity":"warning","enabled":True})
    alert=until(lambda:next((row for row in call("GET","/iot/alerts",params={"deviceId":sim["id"]})["content"]
                             if row["ruleId"]==rule["id"]),None))

    summary=call("GET","/iot/overview",params={"fieldId":field})
    registry=call("GET","/patrol/devices",params={"fieldId":field})["content"]
    assert {row["id"] for row in registry}=={sim["id"],record}
    assert summary["total"]==len(registry)==2
    assert summary["online"]==sum(row["online"] for row in registry)==1
    assert summary["offline"]==1 and summary["onlineRate"]==50
    assert summary["fresh"]==1 and summary["never"]==1 and summary["todayPoints"]>=1
    assert summary["activeAlerts"]==1 and summary["alerts"][0]["id"]==alert["id"]
    assert any(row["reading"]["source"]=="simulated" for row in summary["metrics"])
    assert call("GET","/iot/overview",params={"fieldId":field,"source":"real"})["todayPoints"]==0
    shapes=call("GET","/iot/devices/map",params={"fieldId":field})
    assert [row["id"] for row in shapes["fields"]]==[field]
    points={row["id"]:row for row in shapes["devices"]}
    assert (points[record]["longitude"],points[record]["locationSource"])==(115.46,"device")
    assert points[sim["id"]]["locationSource"]=="field" and points[sim["id"]]["freshness"]=="fresh"
    call("GET","/iot/devices/map",token=OPERATOR,status=403,params={"fieldId":field})
    print("Overview KPIs, scoped filters, real and reference coordinates, freshness and map/API identity passed.")

    secret=call("POST",f"/patrol/devices/{record}/credentials/rotate")["secret"]
    client=mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
    client.connect("emqx",1883)
    client.loop_start()
    try:
        message={"messageId":"d-reading","bootId":"test","sequence":1,"credential":secret,
                 "metrics":{"air_temp_c":24.5},"units":{"air_temp_c":"°C"}}
        client.publish(f"iot/{real['deviceSn']}/telemetry",json.dumps(message),qos=1).wait_for_publish(timeout=5)
        raw=until(lambda:call("GET",f"/iot/devices/{record}/telemetry/raw")["content"])
        assert raw[0]["messageId"]=="d-reading" and raw[0]["source"]=="real"
        assert raw[0]["reading"]["metrics"]=={"air_temp_c":24.5} and secret not in json.dumps(raw)
        detail=call("GET",f"/iot/devices/{record}/detail")
        assert detail["device"]["capabilities"]["apiToken"]=="••••" and secret not in json.dumps(detail)
        assert detail["device"]["latestMetrics"]["air_temp_c"]["value"]==24.5
        assert detail["credentialsConfigured"] and detail["field"]["id"]==field
        call("GET",f"/iot/devices/{record}/telemetry/raw",token=OPERATOR,status=403)
    finally:
        client.disconnect()
        client.loop_stop()

    due=(datetime.now(timezone.utc)+timedelta(days=1)).isoformat()
    body=dict(maintenanceType="repair",status="planned",description="校验供电",priority="high",assignedTo="现场负责人",dueAt=due)
    work=call("POST",f"/patrol/devices/{record}/maintenance",json=body)
    path=f"/patrol/maintenance/{work['id']}"
    assert work["assignedTo"]=="现场负责人" and work["priority"]=="high"
    call("PUT",path,status=409,json=body|{"status":"completed","resolution":"越过进行中"})
    call("PUT",path,status=403,token=OPERATOR,json=body|{"status":"in_progress"})
    running=call("PUT",path,json=body|{"status":"in_progress"})
    assert running["startedAt"]
    call("PUT",path,status=400,json=body|{"status":"completed"})
    done=call("PUT",path,json=body|{"status":"completed","resolution":"更换电源并验证上报"})
    assert done["completedAt"] and done["startedAt"]==running["startedAt"]
    call("PUT",path,status=409,json=body|{"status":"planned"})
    cancelled=call("POST",f"/patrol/devices/{record}/maintenance",json=body|{"description":"取消工单"})
    assert call("PUT",f"/patrol/maintenance/{cancelled['id']}",json=body|{"status":"cancelled"})["status"]=="cancelled"
    audit=call("GET",f"/iot/devices/{record}/events")["content"]
    transitions=[row["context"]["status"] for row in reversed(audit) if row["context"].get("workOrderId")==work["id"]]
    assert transitions==["planned","in_progress","completed"],transitions
    print("Raw messages and secret redaction, maintenance state machine, compatibility and audit passed.")

    group=call("POST","/patrol/device-groups",json={"groupName":prefix+" 分组"})
    call("POST","/patrol/devices/batch",json={"deviceIds":[record,sim["id"]],"groupId":group["id"],"tags":["例行巡检"]})
    assert call("GET",f"/iot/devices/{record}/detail")["groups"][0]["id"]==group["id"]
    call("POST","/patrol/devices/batch",status=403,token=OPERATOR,json={"deviceIds":[record],"tags":["越权"]})
    stream=io.StringIO()
    writer=csv.writer(stream)
    writer.writerow(["deviceType","deviceSn","deviceName","fieldId","capabilities"])
    writer.writerow(["weather_station",prefix+"-invalid",prefix+" CSV",field,"{bad"])
    files={"file":("stage-d.csv",stream.getvalue().encode(),"text/csv")}
    rejected=call("POST","/patrol/devices/import/preview",files=files)
    assert rejected["errors"][0]["row"]==2 and "JSON" in rejected["errors"][0]["message"]
    exported=requests.get(BASE+"/patrol/devices/export",params={"fieldId":field},
                          headers={"Authorization":f"Bearer {ADMIN}"},timeout=18)
    assert exported.ok
    rows=list(csv.DictReader(io.StringIO(exported.content.decode("utf-8-sig"))))
    exported_real=next(row for row in rows if row["deviceSn"]==real["deviceSn"])
    assert exported_real["firmwareVersion"]=="3.2.1" and exported_real["groupNames"]==group["groupName"]
    assert exported_real["tags"]=="例行巡检" and "not-exported" not in exported_real["capabilities"]
    assert requests.get(BASE+"/patrol/devices/export",timeout=12).status_code==403
    assert requests.get(BASE+"/patrol/devices/export",params={"fieldId":field},timeout=12,
                        headers={"Authorization":f"Bearer {OPERATOR}"}).status_code==403
    print("Atomic batch grouping/tags, row-specific import errors, complete scoped CSV and audit passed.")
    with open("/tmp/iot-stage-d-fixture.json","w",encoding="utf-8") as output:
        json.dump({"fieldId":field,"fieldName":prefix,"real":real,"simulated":sim,"alert":alert},output)


if __name__=="__main__":
    main()
