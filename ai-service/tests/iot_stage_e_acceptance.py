"""Verify explicit legacy binding against a disposable PostgreSQL and MQTT stack."""
from patrol_test_cleanup import fixture_field, with_fixture_cleanup
import json
import os
from pathlib import Path
from time import monotonic, sleep
from uuid import uuid4

from paho.mqtt.publish import single
import psycopg2
import requests


ADMIN = os.environ.get("PEANUT_PATROL_TEST_TOKEN")
API = "http://backend:8080/api"
COORDINATES = [[115.605, 36.133], [115.613, 36.133], [115.613, 36.138], [115.605, 36.133]]
ROUTE = {"type": "FeatureCollection", "features": [
    {"type": "Feature", "geometry": {"type": "Point", "coordinates": point}, "properties": {}}
    for point in COORDINATES[:2]
]}


def call(method, path, status=200, token=ADMIN, **kwargs):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    result = requests.request(method, API + path, headers=headers, timeout=12, **kwargs)
    assert result.status_code == status, (path, result.status_code, result.text[:500])
    return result.json()["data"] if status == 200 else result.json()


def register(kind, field, serial, **extra):
    return call("POST", "/patrol/devices", json={"deviceType": kind, "deviceSn": serial,
                "deviceName": serial, "fieldId": field, **extra})


def heartbeat(row):
    single(f"{row['deviceType']}/{row['deviceSn']}/status", '{"phase":"idle"}', qos=1, hostname="emqx")
    end = monotonic() + 10
    while monotonic() < end:
        if call("GET", f"/patrol/devices/{row['id']}")["online"]:
            return
        sleep(.25)
    raise AssertionError(f"Device never came online: {row['deviceSn']}")


@with_fixture_cleanup
def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") == "true" and ADMIN
    name = "qa-stage-e-" + uuid4().hex[:9]
    plot = fixture_field(call, {"name": name, "geometry": json.dumps({
        "type": "Polygon", "coordinates": [COORDINATES]})})
    dock = register("dock", plot, name + "-original-dock")
    drone = register("drone", plot, name + "-verified-drone", parentDeviceId=dock["id"])
    with psycopg2.connect(host=os.environ.get("DB_HOST", "postgres"), user=os.environ.get("DB_USER", "peanut"),
                          password=os.environ.get("DB_PASS", "peanut123"),
                          dbname=os.environ.get("DB_NAME", "peanut")) as database:
        with database.cursor() as cursor:
            tasks = []
            for tag in ("api", "browser"):
                cursor.execute("""
                    INSERT INTO patrol_task (field_id,task_name,drone_sn,route_geojson,status,requires_dock)
                    VALUES (%s,%s,%s,%s::jsonb,'paused',true) RETURNING id
                    """, (plot, name + "-" + tag, dock["deviceSn"], json.dumps(ROUTE)))
                tasks.append(cursor.fetchone()[0])
            cursor.execute("INSERT INTO patrol_flight (task_id,field_id,status) VALUES (%s,%s,'done') RETURNING id",
                           (tasks[0], plot))
            flight = cursor.fetchone()[0]
        database.commit()
        path = "/patrol/tasks/legacy-bindings"
        mapped = f"/patrol/tasks/{tasks[0]}/drone"
        body = {"droneDeviceId": drone["id"]}
        call("GET", path, status=403, token="qa-stage-a-operator")
        call("PUT", mapped, status=403, token="qa-stage-a-operator", json=body)
        unbound = call("GET", path, params={"fieldId": plot, "size": 1})
        assert unbound["totalElements"] == 2 and len(unbound["content"]) == 1
        rows = call("GET", path, params={"fieldId": plot})["content"]
        historical = next(row for row in rows if row["id"] == tasks[0])
        assert historical["originalSerial"] == dock["deviceSn"] and historical["flightCount"] == 1
        assert historical["status"] == "paused" and historical["requiresDock"]
        call("PUT", f"/patrol/tasks/{tasks[0]}/status", status=409, json={"status": "active"})
        call("PUT", mapped, status=409, json={"droneDeviceId": dock["id"]})
        call("PUT", mapped, status=409, json=body)
        heartbeat(drone)
        assert "机库" in call("PUT", mapped, status=409, json=body)["msg"]
        heartbeat(dock)
        outcome = call("PUT", mapped, json=body)
        assert outcome["droneDeviceId"] == drone["id"] and outcome["status"] == "paused"
        call("PUT", mapped, status=409, json=body)
        previous = call("GET", f"/patrol/flights/{flight}")
        assert previous["droneSn"] == dock["deviceSn"] and previous["droneDeviceId"] is None
        with database.cursor() as cursor:
            cursor.execute("SELECT drone_sn,drone_device_id FROM patrol_task WHERE id=%s", (tasks[0],))
            assert cursor.fetchone() == (dock["deviceSn"], drone["id"])
            cursor.execute("""
                SELECT actor,payload->>'originalSerial' FROM iot_device_event
                WHERE device_id=%s AND event_type='legacy_patrol_binding' AND payload->>'taskId'=%s
                """, (drone["id"], str(tasks[0])))
            assert cursor.fetchall() == [("设备管理员", dock["deviceSn"])]
        assert call("GET", path, params={"fieldId": plot})["totalElements"] == 1
    Path("/tmp/iot-stage-e-fixture.json").write_text(json.dumps({
        "fieldId": plot, "name": name, "drone": drone, "dock": dock, "taskId": tasks[1],
    }))
    print("Manual legacy mapping, admin access, offline drone/dock guards, original serial and flight history, audit and pagination passed.")


if __name__ == "__main__":
    main()
