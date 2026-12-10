import json
import math
import os
from contextlib import closing
from datetime import datetime, timezone
from types import SimpleNamespace
from unittest import TestCase, skipUnless
from unittest.mock import patch
from uuid import uuid4

from fastapi.testclient import TestClient

from rag import main


class EmbeddingTest(TestCase):
    def test_padding_preserves_cosine_similarity(self):
        query = [0.8, 0.6] + [0.0] * 1022
        candidate = [0.6, 0.8] + [0.0] * 1022
        padded_query = main.padded_embedding(query)
        padded_candidate = main.padded_embedding(candidate)
        self.assertEqual(len(padded_query), 1536)
        self.assertTrue(math.isclose(math.dist(query, candidate), math.dist(padded_query, padded_candidate)))
        self.assertEqual(sum(a * b for a, b in zip(query, candidate)),
                         sum(a * b for a, b in zip(padded_query, padded_candidate)))

    def test_reject_invalid_vectors(self):
        for values in ([1.0], [0.0] * 1024, [math.nan] * 1024):
            with self.assertRaises(ValueError):
                main.padded_embedding(values)


class AnswerTest(TestCase):
    def test_field_context_is_included_with_sources_and_history(self):
        with patch.object(main, "retrieve", return_value=[(3, "田间手册", "结合实际墒情判断。")]), \
                patch.object(main, "ollama") as model:
            model.return_value.chat.return_value = SimpleNamespace(
                done_reason="stop", message=SimpleNamespace(content="请观察近期墒情【资料 1】。"))
            request = main.QARequest(question="墒情如何？", field_id=7,
                                     field_context={"墒情": {"单位": "%VWC", "来源": "模拟数据"}})
            response = main.answer(request)
            prompt = model.return_value.chat.call_args.kwargs["messages"][-1]["content"]
            self.assertIn("地块观测数据", prompt)
            self.assertIn("%VWC", prompt)
            self.assertIn("模拟数据", prompt)
            self.assertIn("田间手册", prompt)
            self.assertLess(prompt.index("田间手册"), prompt.index("地块观测数据"))
            self.assertEqual(response.sources, [3])
            self.assertEqual(response.answer, "请观察近期墒情[1]。")
            self.assertTrue(response.grounded)

    def test_field_context_can_answer_without_vector_matches(self):
        with patch.object(main, "retrieve", return_value=[]), patch.object(main, "ollama") as model:
            no_field = main.answer(main.QARequest(question="田间实测墒情多少？"))
            self.assertEqual(no_field.sources, [])
            model.return_value.chat.assert_not_called()
            model.return_value.chat.return_value = SimpleNamespace(
                done_reason="stop", message=SimpleNamespace(content="实测相对田间持水量为 65%FC。"))
            with_field = main.answer(main.QARequest(
                question="田间实测墒情多少？", field_id=7,
                field_context={"相对田间持水量": {"均值": 65, "单位": "%FC", "来源": "真实遥测"}}))
            self.assertIn("65%FC", with_field.answer)
            self.assertIn("未检索到可引用", with_field.answer)
            self.assertEqual(with_field.sources, [])
            model.return_value.chat.assert_called_once()

    def test_archive_only_does_not_retrieve_or_attach_sources(self):
        with patch.object(main, "retrieve") as retrieve, patch.object(main, "ollama") as model:
            model.return_value.chat.return_value = SimpleNamespace(
                done_reason="stop", message=SimpleNamespace(content="当前地块的品种为花育25号。"))
            response = main.answer(main.QARequest(question="当前地块登记的品种是什么？",
                field_id=7, field_context={"品种":{"值":"花育25号"}}))
            retrieve.assert_not_called()
            self.assertEqual(response.sources, [])
            self.assertNotIn("未检索到", response.answer)

    def test_prompt_uses_beijing_date_and_regional_calendar_without_hits(self):
        request = main.QARequest(question="现在可以种花生吗？")
        with patch.object(main, "datetime") as calendar, patch.object(main, "retrieve", return_value=[]), \
                patch.object(main, "ollama") as model:
            calendar.now.side_effect = lambda tz: datetime(2026, 11, 30, 17, tzinfo=timezone.utc).astimezone(tz)
            model.return_value.chat.return_value = SimpleNamespace(
                done_reason="stop", message=SimpleNamespace(content="北方露地当前通常不适合播种。"))
            response = main.answer(request)
            prompt = model.return_value.chat.call_args.kwargs["messages"][0]["content"]
            self.assertIn("2026年12月01日", prompt)
            self.assertIn("当前月份 12 月，气象季节 冬季", prompt)
            self.assertIn("北方露地春播多在4–5月", prompt)
            self.assertEqual(response.sources, [])

    def test_follow_up_combines_question_even_if_retrieval_has_hits(self):
        request = main.QARequest(question="河南呢？", history=[
            {"question": "现在能种花生吗？", "answer": "要看所在产区。"}
        ])
        with patch.object(main, "retrieve", return_value=[(3, "河南播期", "当地播期")]) as retrieve:
            self.assertEqual(main.passages_for(request)[0][0][0], 3)
            retrieve.assert_called_once_with("现在能种花生吗？ 河南呢？")

    def test_prompt_carries_weather_objects_and_forecast_risks(self):
        request = main.QARequest(question="根据天气如何安排农事？", field_id=7, field_context={
            "实时天气": {"气温": 19.5, "相对湿度": 65, "来源": "Open-Meteo"},
            "未来3天天气": {"风险提示": ["预报有连续降雨，提前检查田间排水。"]}
        })
        prompt = main.prompt_messages(request, [])[-1]["content"]
        self.assertIn('"气温":19.5', prompt)
        self.assertIn('"相对湿度":65', prompt)
        self.assertIn("提前检查田间排水", prompt)

    def test_weather_diagnosis_does_not_confuse_capacity_with_observed_moisture(self):
        field = {
            "田间持水量": {"值": 24, "单位": "%VWC"},
            "近7天相对田间持水量": [{"均值": 72, "单位": "%FC", "来源": "模拟数据"}],
        }
        weather = main.QARequest(question="根据近期天气和墒情，这块田接下来应优先做什么？", field_context=field)
        self.assertFalse(main.field_facts_only(weather.question))
        prompt = main.prompt_messages(weather, [])[-1]["content"]
        self.assertNotIn('"值":24', prompt)
        self.assertNotIn('"均值":72', prompt)
        self.assertIn("暂无实测（已有读数为模拟数据", prompt)
        reading = main.QARequest(question="当前地块相对田间持水量读数多少？", field_context=field)
        self.assertIn('"均值":72', main.prompt_messages(reading, [])[-1]["content"])
        capacity = main.QARequest(question="这块田登记的田间持水量是多少？", field_context=field)
        self.assertIn('"值":24', main.prompt_messages(capacity, [])[-1]["content"])

    def test_stream_reports_stages_and_only_returns_used_sources(self):
        with patch.object(main, "retrieve", return_value=[(3, "手册", "正文"), (7, "另一份资料", "正文")]), \
                patch.object(main, "ollama") as model:
            def parts():
                yield SimpleNamespace(done_reason=None, message=SimpleNamespace(content="先复核墒情"))
                yield SimpleNamespace(done_reason="stop", message=SimpleNamespace(content="【资料 2】。"))

            model.return_value.chat.return_value = parts()
            frames = list(main.stream_answer(main.QARequest(question="如何复核墒情？")))
            self.assertEqual([frame.splitlines()[0] for frame in frames],
                             ["event: stage"] * 4 + ["event: delta"] * 2 + ["event: sources", "event: done"])
            self.assertIn("命中 2 条", frames[2])
            self.assertIn("data: [7]", frames[-2])
            self.assertIn("先复核墒情[1]。", frames[-1])
            self.assertFalse(json.loads(frames[-1].splitlines()[1][6:])["truncated"])
            self.assertTrue(model.return_value.chat.call_args.kwargs["stream"])

    def test_length_limit_never_returns_an_unfinished_sowing_date(self):
        cases = [
            ("length", "播种前先看地温【资料 1】。建议在5月1", "播种前先看地温[1]。", [1]),
            ("length", "建议在5月1", "本次回答未能完整生成。请缩小问题范围后再试。", []),
            ("length", "", "本次回答未能完整生成。请缩小问题范围后再试。", []),
            ("stop", "建议在5月上旬播种。", "建议在5月上旬播种。", []),
        ]
        with patch.object(main, "retrieve", return_value=[(1, "播种手册", "了解地温和播期。")]), \
                patch.object(main, "ollama") as model:
            for reason, text, expected, sources in cases:
                with self.subTest(reason=reason, text=text):
                    model.return_value.chat.return_value = SimpleNamespace(
                        done_reason=reason, message=SimpleNamespace(content=text))
                    reply = main.answer(main.QARequest(question="什么时候播种？"))
                    self.assertEqual(reply.answer, expected)
                    self.assertEqual(reply.sources, sources)
                    self.assertEqual(reply.truncated, reason == "length")

    def test_length_limit_keeps_last_complete_point(self):
        complete = "5. 优先选择发芽率达到 98.5% 的种子。"
        for tail in (
            "6. 品种抗逆性……", "10. ", "6.", "估算发芽率 98. 5%",
            "### 6. 注意事项", "### 6. 注意事项。\n选择适宜",
            "**注意事项**：\n-\n\n*\n•\n6.",
            "6. **品种抗逆性**：", "6. **品种抗逆性。** 尚需结合当地",
        ):
            with self.subTest(tail=tail):
                result = main.finish_answer(f"{complete}\n{tail}", "length", [], True)
                self.assertEqual(result.answer, complete)
                self.assertTrue(result.truncated)

    def test_length_limit_keeps_english_sentence_and_its_citation(self):
        result = main.finish_answer('5. "Check the seed label."【资料 1】\n6. Review the',
                                    "length", [(3, "手册", "正文")], False)
        self.assertEqual(result.answer, '5. "Check the seed label."[1]')
        self.assertEqual(result.sources, [3])

    def test_stream_done_replaces_unfinished_delta_and_reports_length(self):
        with patch.object(main, "retrieve", return_value=[(3, "手册", "正文")]), \
                patch.object(main, "ollama") as model:
            model.return_value.chat.return_value = (
                reply for reply in [SimpleNamespace(done_reason="length",
                    message=SimpleNamespace(content="5. 核对当地试验结果。\n6. 品种抗逆性"))]
            )
            frames = list(main.stream_answer(main.QARequest(question="如何选择花生品种？")))
        self.assertIn("6. 品种抗逆性", frames[-3])
        self.assertEqual(json.loads(frames[-1].splitlines()[1][6:]),
                         {"answer": "5. 核对当地试验结果。", "sources": [], "truncated": True, "grounded": False})

    def test_renumbers_repeated_chunk_ids_and_drops_invalid_references(self):
        result = main.finish_answer("先核标签【资料 3】。再核播期【资料 1】【资料 2】【资料 99】。",
                                    "stop", [(3, "共用文档", "播期"), (7, "共用文档", "标签"), (7, "共用文档", "标签")], False)
        self.assertEqual(result.sources, [7, 3])
        self.assertEqual(result.answer, "先核标签[1]。再核播期[2][1]。")

    def test_uses_variety_and_stage_for_initial_retrieval(self):
        request = main.QARequest(question="如何评估戊唑醇?", field_id=7,
            field_context={"品种":{"值":"花育25号"},"生育期":{"值":"花针期"}})
        with patch.object(main, "retrieve", return_value=[]) as retrieve:
            main.passages_for(request)
            retrieve.assert_called_once_with(request.question,"花育25号","花针期")
        self.assertIn("戊唑醇", main.keywords_for(request.question,"花育25号"))

    def test_continuation_retrieves_original_topic_and_keeps_latest_answer_tail(self):
        topic = "如何选择适宜的花生品种？"
        request = main.QARequest(question=main.CONTINUE_PROMPT, history=[
            {"question": topic, "answer": "先核对品种的适宜区域。"},
            {"question": main.CONTINUE_PROMPT, "answer": "核实生育期。" * 700 + "最后核对购种渠道。"},
        ])
        with patch.object(main, "retrieve", return_value=[]) as retrieve:
            main.passages_for(request)
            retrieve.assert_called_once_with(topic)
        self.assertIn("最后核对购种渠道。", main.prompt_messages(request, [])[-1]["content"])


@skipUnless(os.getenv("PEANUT_TEST_RAG") == "true", "Requires a disposable PostGIS/pgvector database")
class PgvectorTest(TestCase):
    def test_embed_and_rank_with_real_pgvector(self):
        client = TestClient(main.app)
        title_prefix = "vector-test-" + uuid4().hex
        field_good = [1.0, 0.0] + [0.0] * 1022
        field_other = [0.0, 1.0] + [0.0] * 1022
        with patch.object(main, "embedding_model") as model:
            model.return_value.embed_query.side_effect = (
                lambda text: field_good if "花针" in text else field_other
            )
            try:
                first = client.post("/embed", json={"source_title": title_prefix + "-1", "content": "花针期管理"}).json()
                second = client.post("/embed", json={"source_title": title_prefix + "-2", "content": "成熟期管理"}).json()
                matches = main.retrieve("花针期需要注意什么")
                self.assertEqual(matches[0][0], first["chunk_id"])
                self.assertNotIn(second["chunk_id"], [row[0] for row in matches])
                with closing(main.database()) as connection, connection, connection.cursor() as cursor:
                    cursor.execute("SELECT vector_dims(embedding) FROM knowledge_chunk WHERE id = %s",
                                   (first["chunk_id"],))
                    self.assertEqual(cursor.fetchone()[0], 1536)
                edited = client.put(f"/embed/{first['chunk_id']}", json={
                    "source_title": title_prefix + "-edited", "content": "成熟期管理", "metadata": {"category": "栽培"},
                })
                self.assertEqual(edited.status_code, 200)
                self.assertNotIn(first["chunk_id"], [row[0] for row in main.retrieve("花针期")])
                self.assertIn(first["chunk_id"], [row[0] for row in main.retrieve("成熟期")])
                result = client.post("/retrieve", json={"question": "花针期"}).json()
                self.assertEqual(result["threshold"], 0.46)
                self.assertFalse(next(hit for hit in result["hits"] if hit["id"] == first["chunk_id"])["passedThreshold"])
                with closing(main.database()) as connection, connection, connection.cursor() as cursor:
                    cursor.execute("UPDATE knowledge_chunk SET enabled=false WHERE id=%s",(first["chunk_id"],))
                self.assertNotIn(first["chunk_id"], [row[0] for row in main.retrieve("成熟期")])
                self.assertEqual(client.put("/embed/9223372036854775807", json={"content": "成熟期管理"}).status_code, 404)
            finally:
                with closing(main.database()) as connection, connection, connection.cursor() as cursor:
                    cursor.execute("DELETE FROM knowledge_chunk WHERE source_title LIKE %s", (title_prefix + "%",))
