"""Remove fixtures registered by a single disposable acceptance run."""

import os
from contextlib import closing
from contextvars import ContextVar
from datetime import datetime, timezone
from functools import wraps

import psycopg2
from influxdb_client import InfluxDBClient

_scope = ContextVar("patrol_acceptance_fixtures")
_DEVICE_TABLES = ("iot_alert", "iot_device_metric_capability", "iot_device_group_member",
                  "iot_device_event", "patrol_device_maintenance")


def fixture_field(call, payload):
    field = call("POST", "/fields", json=payload)["id"]
    _scope.get()["fields"].append((field, payload["name"]))
    return field


def fixture_catalog(kind, value):
    _scope.get()[kind].append(value)


def with_fixture_cleanup(run):
    @wraps(run)
    def checked(*args, **kwargs):
        if os.environ.get("PEANUT_DISPOSABLE_PATROL_TEST") != "true":
            raise RuntimeError("Acceptance fixtures require the disposable patrol stack")
        fixtures = {key: [] for key in ("fields", "groups", "rule_prefixes", "types", "metrics")}
        token = _scope.set(fixtures)
        try:
            return run(*args, **kwargs)
        finally:
            try:
                cleanup(fixtures)
            finally:
                _scope.reset(token)
    return checked


def cleanup(fixtures):
    if not any(fixtures.values()):
        return
    with closing(psycopg2.connect(host=os.environ.get("DB_HOST", "postgres"),
                                  user=os.environ.get("DB_USER", "peanut"),
                                  password=os.environ.get("DB_PASS", "peanut123"),
                                  dbname=os.environ.get("DB_NAME", "peanut"))) as db, db, db.cursor() as cursor:
        for field, name in fixtures["fields"]:
            cursor.execute("SELECT id FROM field WHERE id=%s AND name=%s FOR UPDATE", (field, name))
            if cursor.fetchone() is None:
                continue
            cursor.execute("DELETE FROM patrol_task WHERE field_id=%s", (field,))
            cursor.execute("DELETE FROM iot_alert_operation WHERE alert_id IN (SELECT a.id FROM iot_alert a "
                           "JOIN patrol_device d ON a.device_id=d.id WHERE d.field_id=%s)", (field,))
            for table in _DEVICE_TABLES:
                cursor.execute(f"DELETE FROM {table} WHERE device_id IN (SELECT id FROM patrol_device WHERE field_id=%s)", (field,))
            cursor.execute("DELETE FROM patrol_device WHERE field_id=%s", (field,))
            cursor.execute("DELETE FROM field WHERE id=%s AND name=%s", (field, name))
        for prefix in fixtures["rule_prefixes"]:
            cursor.execute("DELETE FROM iot_threshold_rule WHERE strpos(rule_name,%s)=1", (prefix,))
        for name in fixtures["groups"]:
            cursor.execute("DELETE FROM iot_device_group WHERE group_name=%s", (name,))
        for code in fixtures["types"]:
            cursor.execute("DELETE FROM iot_device_type WHERE code=%s", (code,))
        for code in fixtures["metrics"]:
            cursor.execute("DELETE FROM iot_metric_definition WHERE code=%s", (code,))

    if fixtures["fields"] and os.environ.get("INFLUXDB_TOKEN"):
        with InfluxDBClient(url="http://influxdb:8086", token=os.environ["INFLUXDB_TOKEN"],
                            org=os.environ["INFLUXDB_ORG"]) as influx:
            for field, _ in fixtures["fields"]:
                influx.delete_api().delete(datetime(2000, 1, 1, tzinfo=timezone.utc), datetime.now(timezone.utc),
                                          f'field_id="{field}"', bucket=os.environ["INFLUXDB_BUCKET"],
                                          org=os.environ["INFLUXDB_ORG"])
