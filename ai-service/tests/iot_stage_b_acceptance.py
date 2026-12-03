"""Exercise stage B against an isolated Compose stack."""
from patrol_test_cleanup import fixture_field, with_fixture_cleanup
import csv
import io
import json
import os
from datetime import datetime, timedelta, timezone
from time import monotonic, sleep
from uuid import uuid4

import paho.mqtt.client as mqtt
import requests


BASE = "http://backend:8080/api"
TOKEN = os.environ.get("PEANUT_PATROL_TEST_TOKEN")


def call(method, path, status=200, token=TOKEN, **kwargs):
    response = requests.request(method, BASE + path, headers={"Authorization": f"Bearer {token}"}, timeout=18, **kwargs)
    assert response.status_code == status, (path, response.status_code, response.text[:600])
    return response.json()["data"]


def until(probe, timeout=15):
    end = monotonic() + timeout
    while monotonic() < end:
        value = probe()
        if value:
            return value
        sleep(.25)
    raise AssertionError("timed out waiting for fixture update")


@with_fixture_cleanup
def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") == "true" and TOKEN
    prefix = "qa-stage-b-" + uuid4().hex[:10]
    field = fixture_field(call, {"name": prefix,
        "geometry": '{"type":"Polygon","coordinates":[[[115.45,36.12],[115.5,36.12],[115.5,36.15],[115.45,36.12]]]}'})
    real = call("POST", "/patrol/devices", json={"deviceSn": prefix + "-wx", "deviceName": prefix + " 气象站",
        "deviceType": "weather_station", "fieldId": field})
    ident = real["id"]
    secret = call("POST", f"/patrol/devices/{ident}/credentials/rotate")["secret"]
    topic = "iot/" + real["deviceSn"]
    current = datetime.now(timezone.utc)
    first = current - timedelta(minutes=3)
    first = first.replace(second=10, microsecond=0)
    second = first + timedelta(minutes=1)

    connected = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
    connected.connect("emqx", 1883)
    connected.loop_start()
    try:
        def publish(seq, date, metrics, kind="telemetry", **override):
            payload = dict(messageId=f"reading-{seq}", bootId="acceptance", sequence=seq,
                           timestamp=date.isoformat(), credential=secret, metrics=metrics)
            payload.update(override)
            mqtt_info = connected.publish(f"{topic}/{kind}", json.dumps(payload), qos=1)
            mqtt_info.wait_for_publish(timeout=5)

        def detail():
            return call("GET", f"/patrol/devices/{ident}")

        publish(0, first, {"air_temp_c": 99}, credential="incorrect")
        publish(1, first, {"air_temp_c": 17.5}, quality={"air_temp_c": "good"}, units={"air_temp_c": "°C"},
                source="simulated", fieldId=-1)
        publish(1, first, {"air_temp_c": 99}, messageId="duplicate-sequence")
        publish(3, second, {"air_temp_c": 20.5, "light_lux": 400}, quality={"air_temp_c": "suspect"})
        publish(2, second, {"air_temp_c": 99}, messageId="out-of-order")
        publish(4, second, {"air_temp_c": 99}, units={"air_temp_c": "kg"})
        publish(4, second, {"soil_ph": 5.9}, messageId="unsupported")
        publish(5, current, {}, kind="status", timestamp=None)
        latest = until(lambda: detail()["latestMetrics"].get("air_temp_c", {}).get("value") == 20.5 and detail())
        assert latest["fieldId"] == field and latest["online"]
        assert latest["latestMetrics"]["air_temp_c"]["source"] == "real"
        assert "air_humidity_pct" not in latest["latestMetrics"]
        start, end = first - timedelta(minutes=1), current + timedelta(seconds=15)
        query = dict(deviceIds=str(ident), metrics="air_temp_c,air_humidity_pct", interval="1m",
                     start=start.isoformat(), end=end.isoformat())
        history = call("GET", "/iot/telemetry/history", params=query)["rows"]
        assert [(r["value"], r["quality"]) for r in history] == [(17.5, "good"), (20.5, "suspect")], history
        assert all(r["source"] == "real" and r["fieldId"] == field for r in history)
        for interval in ("5m","15m","1h","6h","1d"):
            assert call("GET", "/iot/telemetry/history", params={**query,"interval":interval})["rows"]
        summary = call("GET", "/iot/telemetry/summary", params=dict(deviceId=ident, metric="air_temp_c",
                       start=query["start"], end=query["end"]))
        assert (summary["count"],summary["min"],summary["max"],summary["average"]) == (2,17.5,20.5,19)
        assert call("GET", "/iot/telemetry/history", params={**query,"source":"simulated"})["rows"] == []
        field_query={key:value for key,value in query.items() if key!="deviceIds"}
        field_query["fieldIds"]=field
        comparison=call("GET", "/iot/telemetry/compare", params=field_query)["rows"]
        assert [row["value"] for row in comparison] == [17.5,20.5]
        assert call("GET", "/iot/telemetry/table", params={**query,"size":1,"page":1})["rows"][0]["value"] == 20.5
        csv_request=requests.get(BASE+"/iot/telemetry/export",params=query,timeout=18,
                                 headers={"Authorization":f"Bearer {TOKEN}"})
        assert csv_request.ok
        assert [row["unit"] for row in csv.DictReader(io.StringIO(csv_request.content.decode("utf-8-sig")))] == ["°C","°C"]
        call("GET", "/iot/telemetry/history", params=query, token="qa-stage-a-operator", status=403)
        call("GET", "/iot/telemetry/compare", params=field_query, token="qa-stage-a-operator", status=403)
        call("GET", "/iot/telemetry/history", params={**query,"deviceIds":"1,2,3,4,5,6"}, status=400)
        publish(6, current, {}, kind="status", online=False)
        until(lambda: not detail()["online"])
        publish(7, current, {}, kind="status")
        until(lambda: detail()["online"])
        print("Real MQTT, boot sequence and message dedupe, units, source and field validation, history/summary/table/CSV passed.")

        sim=call("POST","/iot/simulator/devices",json={"deviceType":"weather_station","deviceName":prefix+" 模拟站",
            "fieldId":field,"settings":{"sampleIntervalSeconds":5}})["device"]
        call("POST",f"/iot/simulator/devices/{sim['id']}/start",json={"scenario":"normal"})
        until(lambda: call("GET", f"/patrol/devices/{sim['id']}")["latestMetrics"].get("air_temp_c"))
        compare=call("GET","/iot/telemetry/compare",params={**query,"deviceIds":f"{ident},{sim['id']}",
            "end":(datetime.now(timezone.utc)+timedelta(seconds=15)).isoformat()})["rows"]
        assert {row["source"] for row in compare}=={"real","simulated"}
        with open("/tmp/iot-stage-b-fixture.json","w",encoding="utf-8") as output:
            json.dump({"field":field,"real":real,"simulator":sim},output)
        print("Simulator and real MQTT readings coexist in the same history query.")
    finally:
        connected.disconnect()
        connected.loop_stop()


if __name__=="__main__":
    main()
