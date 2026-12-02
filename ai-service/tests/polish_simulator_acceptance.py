"""Check warm-start history without leaving fixtures in the disposable Compose database."""
import json
import os
from datetime import datetime, timedelta, timezone
from uuid import uuid4

import psycopg2
import requests
from influxdb_client import InfluxDBClient

BASE = "http://backend:8080/api"


def call(method, path):
    response = requests.request(method, BASE + path, timeout=35)
    response.raise_for_status()
    return response.json()["data"]


def main():
    assert os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") == "true"
    prefix = "qa-polish-" + uuid4().hex[:10]
    polygon = {"type": "Polygon", "coordinates": [[[115.60, 36.14], [115.603, 36.14],
                [115.603, 36.142], [115.60, 36.14]]]}
    response = requests.post(BASE + "/fields", json={"name": prefix, "geometry": json.dumps(polygon)}, timeout=25)
    response.raise_for_status()
    field = response.json()["data"]["id"]
    db = psycopg2.connect(host="postgres", dbname="peanut", user=os.environ["DB_USER"],
                          password=os.environ["DB_PASS"])
    try:
        start = datetime.now(timezone.utc).replace(second=0, microsecond=0)
        entries = call("POST", f"/iot/simulator/kits/{field}")
        assert len(entries) == 3
        assert any(row["device"]["deviceName"].endswith("·土壤墒情站") for row in entries)
        for entry in entries:
            device = entry["device"]["id"]
            points = call("GET", f"/iot/simulator/devices/{device}/preview")["points"]
            history = sorted({datetime.fromisoformat(row["time"].replace("Z", "+00:00"))
                              for row in points if datetime.fromisoformat(row["time"].replace("Z", "+00:00")) < start})
            assert len(history) == 15, (device, len(history))
            assert all(b-a == timedelta(minutes=1) for a,b in zip(history, history[1:]))
        soil = entries[0]["device"]["id"]
        call("POST", f"/iot/simulator/devices/{soil}/reset")
        call("POST", f"/iot/simulator/devices/{soil}/start")
        points = call("GET", f"/iot/simulator/devices/{soil}/preview")["points"]
        times = {point["time"] for point in points}
        assert len(times) >= 15
        assert len(times) == len(points)
        print("Three devices have 15 spaced history points on first start and clean timestamps after reset.")
    finally:
        with db, db.cursor() as cursor:
            cursor.execute("DELETE FROM iot_device_event WHERE device_id IN (SELECT id FROM patrol_device WHERE field_id=%s)", (field,))
            cursor.execute("DELETE FROM iot_device_metric_capability WHERE device_id IN (SELECT id FROM patrol_device WHERE field_id=%s)", (field,))
            cursor.execute("DELETE FROM patrol_device WHERE field_id=%s AND access_mode='simulated'", (field,))
            cursor.execute("DELETE FROM field WHERE id=%s AND name=%s", (field,prefix))
        db.close()
        with InfluxDBClient(url="http://influxdb:8086", token=os.environ["INFLUXDB_TOKEN"],
                            org=os.environ["INFLUXDB_ORG"]) as influx:
            influx.delete_api().delete(datetime(2000,1,1,tzinfo=timezone.utc),datetime.now(timezone.utc),
                f'field_id="{field}"', bucket=os.environ["INFLUXDB_BUCKET"], org=os.environ["INFLUXDB_ORG"])


if __name__ == "__main__":
    main()
