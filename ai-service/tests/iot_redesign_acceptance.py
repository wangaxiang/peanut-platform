"""Hardware MQTT, repeatable simulation kit and NDVI in the disposable Compose project."""
from datetime import datetime, timedelta, timezone
from patrol_test_cleanup import fixture_field, with_fixture_cleanup
import json
import os
from pathlib import Path
from threading import Event
from time import monotonic, sleep
from uuid import uuid4

import paho.mqtt.client as mqtt
import requests

BASE = "http://backend:8080/api"


def call(method, path, **kwargs):
    response = requests.request(method, BASE + path, timeout=25, **kwargs)
    assert response.ok, (method, path, response.status_code, response.text[:180])
    return response.json()["data"]


def until(probe, seconds=30):
    deadline = monotonic() + seconds
    while monotonic() < deadline:
        value = probe()
        if value:
            return value
        sleep(.3)
    raise AssertionError("Expected data was not observed")


def connect(guide, password):
    connected = Event()
    results = []
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=guide["clientId"], protocol=mqtt.MQTTv5,
                         reconnect_on_failure=False)
    client.username_pw_set(guide["username"], password)
    client.on_connect = lambda _c, _u, _f, result, _p: (results.append(result), connected.set())
    client.connect("emqx", 1884)
    client.loop_start()
    assert connected.wait(15), "No response from hardware MQTT listener"
    return client, results[0]


def publish(client, topic, packet):
    completed = Event()
    results = []
    client.on_publish = lambda _c, _u, _mid, result, _p: (results.append(result), completed.set())
    client.publish(topic, json.dumps(packet), qos=1)
    assert completed.wait(12), "No MQTT publish acknowledgement"
    return results[0]


@with_fixture_cleanup
def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") == "true"
    assert call("GET", "/iot/session")["role"] == "ADMIN"
    ring = [[115.608, 36.135], [115.612, 36.135], [115.612, 36.139], [115.608, 36.139], [115.608, 36.135]]
    field = fixture_field(call, {
        "name": "物联网专项验收-" + uuid4().hex[:12],
        "geometry": json.dumps({"type": "Polygon", "coordinates": [ring]}),
    })
    sn = "QA-HW-" + uuid4().hex[:12]
    device = call("POST", "/patrol/devices", json={"deviceType": "soil_multi_sensor",
        "deviceName": "MQTT 专项验收设备", "deviceSn": sn, "fieldId": field, "accessMode": "real", "protocol": "mqtt",
        "metricCodes": ["soil_moisture_vwc_pct", "soil_temp_c"]})
    guide = call("POST", f"/patrol/devices/{device['id']}/connection")
    assert set(guide["example"]["metrics"]) == {"soil_moisture_vwc_pct", "soil_temp_c"}

    client, rejected = connect(guide, "x" * 43)
    client.disconnect()
    client.loop_stop()
    assert rejected.is_failure, "Invalid MQTT passwords must be rejected by the broker"

    client, accepted = connect(guide, guide["secret"])
    try:
        assert not accepted.is_failure, str(accepted)
        assert publish(client, "iot/ANOTHER-FIXTURE/telemetry", guide["example"]).is_failure
        assert not publish(client, guide["telemetryTopic"], guide["example"]).is_failure
        until(lambda: call("GET", f"/iot/devices/{device['id']}/detail")["device"]["lastTelemetryAt"])
    finally:
        client.disconnect()
        client.loop_stop()
    print("MQTT broker denied bad credentials and cross-device topics; correct packet persisted.", flush=True)

    first = call("POST", f"/iot/simulator/kits/{field}")
    second = call("POST", f"/iot/simulator/kits/{field}")
    assert len(first) == 3 and {row["device"]["id"] for row in first} == {row["device"]["id"] for row in second}
    kit = {entry["device"]["deviceType"]: entry["device"]["id"] for entry in first}
    for key, device_id in kit.items():
        until(lambda: call("GET", f"/iot/simulator/devices/{device_id}/preview")["points"])
    soil = kit["soil_multi_sensor"]
    now = datetime.now(timezone.utc)
    curve = call("GET", "/iot/telemetry/history", params={"deviceIds": soil, "metrics": "soil_temp_c", "interval": "1m",
        "start": (now - timedelta(minutes=3)).isoformat(), "end": (now + timedelta(seconds=2)).isoformat()})
    assert curve["rows"] and curve["rows"][0]["source"] == "simulated"
    rule = call("POST", "/iot/alert-rules", json={"name":"专项模拟热害验收","scope":"device","deviceId":soil,
        "kind":"metric_threshold","metric":"soil_temp_c","comparison":"gt","threshold":29,"recovery":27,
        "durationSeconds":0,"cooldownSeconds":90,"severity":"warning","enabled":True})
    call("POST", f"/iot/simulator/devices/{soil}/start", json={"scenario":"high_temperature"})
    until(lambda: call("GET", "/iot/alerts", params={"deviceId":soil,"status":"open"})["content"])
    call("POST", f"/iot/alert-rules/{rule['id']}/disable")
    print("Three reusable simulators wrote InfluxDB points and triggered the configured heat alert.", flush=True)

    route = {"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":point}}
        for point in [[115.608,36.136],[115.612,36.136],[115.612,36.137],[115.608,36.137]]]}
    task = call("POST","/patrol/tasks",json={"fieldId":field,"taskName":"演示航线","routeGeojson":route,
        "droneDeviceId":kit["drone"],"requiresDock":False})
    pending = call("POST",f"/patrol/tasks/{task['id']}/flights")
    flight = pending["id"]
    call("POST",f"/patrol/flights/{flight}/trigger")

    def completed():
        result = call("GET", f"/patrol/flights/{flight}")
        assert result["status"] != "failed", result.get("errorMessage")
        return result if result["status"] == "done" else None

    result = until(completed)
    assert result["rawImagePath"].startswith("demo/") and result["ndviStats"]["valid_pixel_count"] > 0
    tiles = requests.get("http://backend:8080" + result["ndviTileUrl"], timeout=20)
    tiles.raise_for_status()
    assert len(tiles.json()["bounds"]) == 4
    tile = requests.get(f"{BASE}/patrol/flights/{flight}/ndvi/tiles/0/0/0.png", timeout=20)
    assert tile.ok and tile.content.startswith(b"\x89PNG\r\n\x1a\n")
    print("Simulated flight reached NDVI completion and served TileJSON and PNG tiles.", flush=True)
    Path("/tmp/iot-redesign-fixture.json").write_text(json.dumps({"fieldId":field,"flightId":flight,"soilId":soil}),encoding="utf-8")


if __name__ == "__main__":
    main()
