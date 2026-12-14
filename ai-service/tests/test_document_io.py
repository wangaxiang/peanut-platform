import asyncio
import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import pytest
from fastapi import HTTPException, Request
from PIL import Image
from starlette.requests import ClientDisconnect

from rag import document_io
from rag.document_io import extract, fetch_html, needs_ocr, public_origin


@pytest.fixture
def ocr_staging(tmp_path, monkeypatch):
    make_staging = tempfile.TemporaryDirectory
    monkeypatch.setattr(document_io.tempfile, "TemporaryDirectory", lambda prefix: make_staging(prefix=prefix, dir=tmp_path))
    return tmp_path


@pytest.mark.parametrize("error", [Image.DecompressionBombError, ZeroDivisionError])
def test_extract_cleans_staging_on_invalid_document(ocr_staging, monkeypatch, error):
    async def receive():
        return {"type": "http.request", "body": b"document", "more_body": False}

    def fail(*args):
        raise error()

    monkeypatch.setattr(document_io, "extract", fail)
    with pytest.raises(HTTPException) as caught:
        asyncio.run(document_io.extract_document("pdf", Request({"type": "http"}, receive)))
    assert caught.value.status_code == 422
    assert list(ocr_staging.iterdir()) == []


@pytest.mark.parametrize("error", [ClientDisconnect, asyncio.CancelledError])
def test_extract_cleans_staging_when_upload_stops(ocr_staging, error):
    messages = iter([{"type": "http.request", "body": b"partial", "more_body": True}])

    async def receive():
        message = next(messages, None)
        if message is not None:
            return message
        if error is ClientDisconnect:
            return {"type": "http.disconnect"}
        raise error()

    with pytest.raises(error):
        asyncio.run(document_io.extract_document("pdf", Request({"type": "http"}, receive)))
    assert list(ocr_staging.iterdir()) == []


def text_pdf(page_count):
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>",
               ("<< /Type /Pages /Count %d /Kids [%s] >>" %
                (page_count, " ".join(f"{4 + n * 2} 0 R" for n in range(page_count)))).encode(),
               b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    for page in range(page_count):
        objects.append((f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                        f"/Resources << /Font << /F1 3 0 R >> >> /Contents {5 + page * 2} 0 R >>").encode())
        text = (f"BT /F1 12 Tf 40 750 Td (Peanut agronomy running header) Tj 0 -20 Td "
                f"(Chapter {page + 1} peanut agronomy) Tj 0 -20 Td "
                f"(Distinct peanut field recommendation {page + 1}) Tj 0 -20 Td "
                f"(Record proper crop rotation before sowing) Tj 0 -20 Td "
                f"(Check field drainage monthly) Tj 0 -20 Td (Hundred-page manual) Tj ET").encode()
        objects.append(f"<< /Length {len(text)} >>\nstream\n".encode() + text + b"\nendstream")
    pdf = io.BytesIO()
    pdf.write(b"%PDF-1.5\n")
    offsets = []
    for index, obj in enumerate(objects, 1):
        offsets.append(pdf.tell())
        pdf.write(f"{index} 0 obj\n".encode() + obj + b"\nendobj\n")
    reference = pdf.tell()
    pdf.write(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode())
    for offset in offsets:
        pdf.write(f"{offset:010d} 00000 n \n".encode())
    pdf.write(f"trailer << /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{reference}\n%%EOF\n".encode())
    return pdf.getvalue()


class DocumentIoTest(unittest.TestCase):
    def test_large_text_pdf_reads_all_pages_and_drops_repeated_margins(self):
        with tempfile.TemporaryDirectory() as pending:
            source, dest = Path(pending) / "book.pdf", Path(pending) / "out"
            source.write_bytes(text_pdf(210))
            extract(source, dest, "pdf")
            text = dest.read_text(encoding="utf8")
        self.assertEqual(text.count("Distinct peanut field recommendation"), 210)
        self.assertEqual(text.count("Peanut agronomy running header"), 1)
        self.assertIn("recommendation 210", text)

    def test_needs_ocr_detects_founder_garbled_pdf_without_breaking_clean_text(self):
        garbled = [
            '!"#$%&!!"#$!%&"## $<$\'<<',
            ')*+,-./*012-.- 34,56+/7+,./8652-629 :*5$#";#&<== >?;6-@5;#""%\'=!$A;!"#$;"#;"!#',
            "%&'(!}Ê9$%\x9878 )*+,!ö 3\"#<A< B# %h%}Ê¸sD%ÔáãdRSJ%RSï&'S4\x9f\xa0J\x8c& JBK.5/'/5+`5-",
        ]
        clean_zh = [
            "河南农业科学，2026，55（6）：44-55",
            "不同品质类型花生品种的氮肥响应特性及精准施氮推荐",
            "以远杂9102、驻花2号和豫花23为试验材料，采用大田试验研究施氮响应。",
        ]
        clean_en = [
            "Nitrogen response characteristics of peanut varieties with different quality types.",
            "Field experiments were conducted in Henan Province with five nitrogen rates (0, 75, 150, 225, 300 kg/ha).",
        ]
        self.assertTrue(needs_ocr(garbled))
        self.assertFalse(needs_ocr(clean_zh))
        self.assertFalse(needs_ocr(clean_en))

    def test_ocr_on_image_and_scanned_pdf(self):
        import cv2
        import numpy as np
        from PIL import Image

        pixels = np.full((420, 1300, 3), 255, dtype=np.uint8)
        cv2.putText(pixels, "PEANUT FIELD GUIDE", (50, 130), cv2.FONT_HERSHEY_SIMPLEX, 2, (0, 0, 0), 4)
        cv2.putText(pixels, "SOIL MOISTURE 30 PERCENT", (50, 240), cv2.FONT_HERSHEY_SIMPLEX, 2, (0, 0, 0), 4)
        with tempfile.TemporaryDirectory() as pending:
            for suffix in ("png", "pdf"):
                source, dest = Path(pending) / f"scan.{suffix}", Path(pending) / f"text.{suffix}"
                Image.fromarray(pixels).save(source)
                extract(source, dest, suffix)
                result = " ".join(dest.read_text(encoding="utf8").upper().split())
                self.assertIn("PEANUT FIELD GUIDE", result)
                self.assertIn("SOIL MOISTURE", result)

    def test_batches_embeddings_in_one_model_call(self):
        from rag import main

        with patch.object(main, "embedding_model") as factory:
            model = factory.return_value
            model.embed_documents.return_value = [[1.0] + [0.0] * 1023] * 24
            contents = ["花生灌溉管理"] * 24
            result = main.embed_batch(contents)
            self.assertEqual(len(result["vectors"]), 24)
            model.embed_documents.assert_called_once_with(contents)

    def test_bilingual_query_expansion_and_english_passage_trimming(self):
        from rag import main

        expanded = main.bilingual_query("花生白绢病和黄曲霉怎么防控？")
        self.assertIsNotNone(expanded)
        self.assertIn("peanut groundnut", expanded)
        self.assertIn("Sclerotium rolfsii", expanded)
        self.assertIn("aflatoxin", expanded)
        self.assertIsNone(main.bilingual_query("How to control southern blight in peanut?"))

        en_text = ("Peanut nitrogen fertilization and drip irrigation improved pod yield significantly. " * 12).strip()
        zh_text = "花生花针期应当保持适宜土壤含水量并及时补充钙硼肥防止空壳烂果。" * 15
        self.assertGreater(len(main.trim_passage(en_text, 300)), 650)
        self.assertEqual(len(main.trim_passage(zh_text, 300)), 300)

    def test_rejects_local_and_mixed_dns_results(self):
        def resolutions(*addresses):
            return [(None, None, None, None, (ip, 443)) for ip in addresses]

        for address in ("127.0.0.1", "169.254.169.254", "10.23.0.1", "192.168.0.1",
                        "::1", "::ffff:127.0.0.1", "fc00::1", "100.64.10.10"):
            with self.subTest(address=address), patch("rag.document_io.socket.getaddrinfo",
                                                       return_value=resolutions("93.184.215.14", address)):
                with self.assertRaisesRegex(ValueError, "禁止访问非公网地址"):
                    public_origin("https://example.test/")
        with self.assertRaises(ValueError):
            public_origin("file:///etc/passwd")

    def test_redirect_is_rechecked_and_hostname_is_pinned(self):
        with patch("rag.document_io.socket.getaddrinfo") as dns, patch(
                "rag.document_io.urllib3.HTTPSConnectionPool") as factory:
            dns.side_effect = [[(None, None, None, None, ("93.184.215.14", 443))],
                               [(None, None, None, None, ("127.0.0.1", 443))]]
            pool = factory.return_value
            response = pool.urlopen.return_value
            response.status = 302
            response.headers = {"Location": "https://localhost/hidden"}
            with self.assertRaisesRegex(ValueError, "禁止访问非公网地址"):
                fetch_html("https://example.test/guide")
            self.assertEqual(factory.call_args.args[:2], ("93.184.215.14", 443))
            self.assertEqual(factory.call_args.kwargs["server_hostname"], "example.test")
            self.assertEqual(factory.call_args.kwargs["assert_hostname"], "example.test")
            pool.urlopen.assert_called_once()
