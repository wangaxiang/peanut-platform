\set ON_ERROR_STOP on
BEGIN;
CREATE TEMP TABLE reference_noise ON COMMIT DROP AS
SELECT c.id
FROM knowledge_chunk c
CROSS JOIN LATERAL (
  SELECT count(*) FILTER (WHERE line ~ '[A-Za-z]') AS lines,
         count(*) FILTER (WHERE line ~ '^[[:space:]]*\[[0-9]+\][[:space:]]+[A-Z]') AS entries
  FROM regexp_split_to_table(c.content, E'\n') AS line
) stats
WHERE length(c.content)>80
  AND length(regexp_replace(c.content,'[^一-龥]','','g')) < length(c.content)*0.025
  AND ((entries>=2 AND entries*3>=lines)
       OR (entries>=1 AND c.content ~* '^[[:space:]]*references[[:space:][:punct:]]')
       OR (c.content ~ '^[[:space:]]*\[[0-9]+\][[:space:]]+[A-Z]'
           AND c.content ~* '(doi[[:space:]:./]|et[[:space:]]+al[.]|[0-9]{4}[,;：:][[:space:]]*[0-9]+)'));

WITH removed AS (
  DELETE FROM knowledge_chunk c USING reference_noise n WHERE c.id=n.id RETURNING c.id
)
SELECT 'reference_chunks_removed',count(*) FROM removed;

UPDATE qa_log q SET sources=(
  SELECT COALESCE(jsonb_agg(ref.item ORDER BY ref.ord),'[]'::jsonb)
  FROM jsonb_array_elements(q.sources) WITH ORDINALITY AS ref(item,ord)
  WHERE NOT EXISTS (SELECT 1 FROM reference_noise n WHERE to_jsonb(n.id)=ref.item)
)
WHERE jsonb_typeof(q.sources)='array'
  AND EXISTS (SELECT 1 FROM reference_noise n WHERE q.sources @> jsonb_build_array(n.id));

WITH numbered AS (
  SELECT id, metadata, content, substring(source_title from '^([0-9]+[.]txt)') AS filename,
         COALESCE((regexp_match(source_title,'第[[:space:]]*([0-9]+)[[:space:]]*段'))[1]::int,1) AS part
  FROM knowledge_chunk WHERE source_title ~ '^[0-9]+[.]txt([[:space:]（(]|$)'
), grouped AS (
  SELECT *,max(id) FILTER (WHERE part=1) OVER (PARTITION BY filename ORDER BY id) AS first_id FROM numbered
), first_titles AS (
  SELECT id,regexp_replace(btrim(split_part(content,E'\n',1)),'^#{1,6}[[:space:]]+','') AS title,
         content ~ E'\n资料编号：[^\n]+\n来源：' AS has_source_header
  FROM numbered WHERE part=1
), named AS (
  SELECT g.id,g.part,coalesce(nullif(g.metadata->>'documentTitle',''),f.title) AS title,f.has_source_header
  FROM grouped g LEFT JOIN first_titles f ON f.id=g.first_id
), changed AS (
  UPDATE knowledge_chunk c SET source_title='《'||left(btrim(n.title,'《》 '),160)||'》· 第 '||n.part||' 段',
      metadata=coalesce(c.metadata,'{}'::jsonb)||jsonb_build_object('documentTitle',n.title)
  FROM named n WHERE c.id=n.id AND n.title IS NOT NULL
      AND length(n.title) BETWEEN 4 AND 160
      AND (n.title ~ '[一-龥]' OR (n.has_source_header AND n.title ~ '^[A-Z]'))
      AND n.title !~ '^(来源|摘要|目录|关键词|资料编号)[:：]' AND n.title !~ '[。！？；]$'
  RETURNING c.id
)
SELECT 'knowledge_titles_updated',count(*) FROM changed;

CREATE TEMP TABLE polish_test_devices ON COMMIT DROP AS
SELECT id,device_sn FROM patrol_device
WHERE device_sn ~ '^UI-VERIFY-[0-9]+$'
   OR (device_sn='SIM-5E5BB0B9-25D' AND access_mode='simulated' AND install_location='111');

CREATE TEMP TABLE polish_test_tasks ON COMMIT DROP AS
SELECT id FROM patrol_task
WHERE task_name ~ '^(演示航线[[:space:]·・-]*)?(本机验收|隔离验收)$'
   OR drone_device_id IN (SELECT id FROM polish_test_devices);

DELETE FROM patrol_flight
WHERE task_id IN (SELECT id FROM polish_test_tasks) OR drone_device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM patrol_task WHERE id IN (SELECT id FROM polish_test_tasks);
DELETE FROM iot_alert_operation WHERE alert_id IN (SELECT id FROM iot_alert WHERE device_id IN (SELECT id FROM polish_test_devices));
DELETE FROM iot_alert WHERE device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM iot_device_event WHERE device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM iot_device_group_member WHERE device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM iot_device_metric_capability WHERE device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM patrol_device_maintenance WHERE device_id IN (SELECT id FROM polish_test_devices);
DELETE FROM patrol_device WHERE id IN (SELECT id FROM polish_test_devices);
SELECT 'fixture_devices_removed',COALESCE(jsonb_agg(to_jsonb(d)),'[]'::jsonb) FROM polish_test_devices d;
SELECT 'fixture_tasks_removed',count(*) FROM polish_test_tasks;

UPDATE patrol_device d SET device_name=left(f.name,75)||'·'||names.label
FROM field f, (VALUES ('soil_multi_sensor','土壤墒情站'),('weather_station','田间气象站'),('drone','巡田无人机')) AS names(device_type,label)
WHERE d.field_id=f.id AND d.device_type=names.device_type AND d.access_mode='simulated'
  AND d.device_sn='SIM-KIT-'||f.id||'-'||names.device_type
  AND d.device_name IS DISTINCT FROM left(f.name,75)||'·'||names.label;

COMMIT;
