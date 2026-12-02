import math
import os
from contextlib import closing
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

    def test_length_limit_never_returns_an_unfinished_sowing_date(self):
        cases = [
            ("length", "播种前先看地温【资料 1】。建议在5月1", "播种前先看地温。", [1]),
            ("length", "建议在5月1", "本次回答未能完整生成。请缩小问题范围后再试。", []),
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
                self.assertEqual(client.put("/embed/9223372036854775807", json={"content": "成熟期管理"}).status_code, 404)
            finally:
                with closing(main.database()) as connection, connection, connection.cursor() as cursor:
                    cursor.execute("DELETE FROM knowledge_chunk WHERE source_title LIKE %s", (title_prefix + "%",))
