import asyncio
import ipaddress
import json
import re
import socket
import tempfile
from collections import Counter
from contextlib import closing, suppress
from functools import lru_cache
from pathlib import Path
from threading import Lock
from urllib.parse import urljoin, urlsplit

import urllib3
from PIL import Image
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

router = APIRouter()
MAX_UPLOAD = 100 * 1024 * 1024
MAX_WEB_BYTES = 5 * 1024 * 1024
IMAGE_FORMATS = {"jpg", "jpeg", "png", "webp"}
ocr_lock = Lock()
PAGE_NUMBER = re.compile(r"(?:第\s*\d+\s*页(?:\s*[／/]\s*\d+\s*页?)?|\d+\s*[/／]\s*\d+|\d+)")
MARGIN_DIGITS = re.compile(r"\d+")
ASCII_SYMBOLS = set("!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~")


def needs_ocr(lines: list[str]) -> bool:
    """Detect scanned pages or broken PDF font encodings (e.g. Founder Type3/CID missing ToUnicode)."""
    chars = [c for line in lines for c in line if not c.isspace()]
    if sum(c.isalnum() for c in chars) < 12:
        return True
    total = len(chars)
    cjk = sum(1 for c in chars if "\u4e00" <= c <= "\u9fff")
    bad_ctrl = sum(1 for c in chars if c == "\ufffd" or "\u0080" <= c <= "\u009f" or "\ue000" <= c <= "\uf8ff")
    latin_ext = sum(1 for c in chars if "\u00c0" <= c <= "\u024f")
    ascii_sym = sum(1 for c in chars if c in ASCII_SYMBOLS)
    if (total >= 30 and bad_ctrl / total > 0.05) or (total >= 20 and cjk / total < 0.05 and bad_ctrl >= 5):
        return True
    if total >= 40 and (ascii_sym + latin_ext + bad_ctrl) / total > 0.30:
        return True
    if total >= 40 and cjk / total < 0.05 and (ascii_sym / total > 0.22 or latin_ext / total > 0.04):
        return True
    return False


@lru_cache(maxsize=1)
def engine():
    from rapidocr_onnxruntime import RapidOCR

    return RapidOCR(intra_op_num_threads=2, inter_op_num_threads=1)


def ocr_image(image):
    import numpy as np

    image.thumbnail((2400, 2400))
    pixels = np.array(image.convert("RGB"))[:, :, ::-1].copy()
    rows, _ = engine()(pixels)
    return [str(row[1]).strip() for row in rows or [] if row[1].strip()]


def margin_key(line):
    return MARGIN_DIGITS.sub("#", line.strip()).replace(" ", "")


def extract(source: Path, destination: Path, file_format: str):
    from PIL import Image, ImageOps

    with ocr_lock, destination.open("w", encoding="utf-8") as output:
        if file_format in IMAGE_FORMATS:
            with Image.open(source, formats=["JPEG", "PNG", "WEBP"]) as image:
                output.write("\n".join(ocr_image(ImageOps.exif_transpose(image))))
            return

        import pypdfium2 as pdfium

        # A scratch file keeps only the current page in memory during OCR and margin cleanup.
        with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as scratch:
            margins = Counter()
            with closing(pdfium.PdfDocument(source)) as document:
                page_count = len(document)
                for index in range(page_count):
                    with closing(document[index]) as page:
                        with closing(page.get_textpage()) as text_page:
                            lines = [line.strip() for line in text_page.get_text_bounded().splitlines() if line.strip()]
                        if needs_ocr(lines):
                            width, height = page.get_size()
                            with closing(page.render(scale=min(2.5, 2800 / max(width, height)))) as bitmap:
                                scanned = ocr_image(bitmap.to_pil())
                            if scanned:
                                lines = scanned
                    if len(lines) >= 4:
                        margins.update(set(margin_key(line) for line in lines[:2] + lines[-2:]))
                    scratch.write(json.dumps(lines, ensure_ascii=False) + "\n")
            repeated = {line for line, count in margins.items() if count >= max(3, page_count * .55)}
            scratch.seek(0)
            for page_number, block in enumerate(scratch):
                lines = json.loads(block)
                for index, line in enumerate(lines):
                    margin = index < 2 or index >= len(lines) - 2
                    repeated_margin = len(lines) >= 4 and margin and margin_key(line) in repeated
                    if not PAGE_NUMBER.fullmatch(line) and (page_number == 0 or not repeated_margin):
                        output.write(line + "\n")


class OCRFileResponse(FileResponse):
    def __init__(self, path, staging):
        super().__init__(path, media_type="text/plain; charset=utf-8")
        self.staging = staging

    async def __call__(self, scope, receive, send):
        try:
            await super().__call__(scope, receive, send)
        finally:
            self.staging.cleanup()


async def staging_io(function, *args):
    # Wait for an in-flight file operation before cleaning its directory on cancellation.
    task = asyncio.create_task(asyncio.to_thread(function, *args))
    try:
        return await asyncio.shield(task)
    except asyncio.CancelledError:
        with suppress(Exception):
            await task
        raise


@router.post("/documents/extract")
async def extract_document(file_format: str, request: Request):
    if file_format not in IMAGE_FORMATS | {"pdf"}:
        raise HTTPException(400, "不支持的 OCR 文件格式")
    staging = tempfile.TemporaryDirectory(prefix="peanut-ocr-")
    source, output = Path(staging.name) / "input", Path(staging.name) / "text"
    response = None
    try:
        size = 0
        with source.open("wb") as stream:
            async for data in request.stream():
                size += len(data)
                if size > MAX_UPLOAD:
                    raise HTTPException(413, "文件超过 100 MB")
                await staging_io(stream.write, data)
        await staging_io(extract, source, output, file_format)
        if not output.stat().st_size:
            raise HTTPException(422, "文件中未识别到文字")
        response = OCRFileResponse(output, staging)
        return response
    except (OSError, ValueError, RuntimeError, Image.DecompressionBombError, ZeroDivisionError) as error:
        raise HTTPException(422, "无法提取 PDF 或图片文字，请检查密码与文件完整性") from error
    finally:
        if response is None:
            staging.cleanup()


class WebURL(BaseModel):
    url: str = Field(min_length=1, max_length=2048)


def public_origin(url):
    origin = urlsplit(url)
    if origin.scheme not in {"http", "https"} or not origin.hostname or origin.username is not None \
            or origin.password is not None or "\\" in url or any(c.isspace() for c in url):
        raise ValueError("仅允许公开的 HTTP/HTTPS 网页地址")
    port = 443 if origin.scheme == "https" else 80
    if origin.port not in (None, port):
        raise ValueError("网页 URL 只允许标准 HTTP/HTTPS 端口")
    host = origin.hostname.encode("idna").decode("ascii")
    addresses = {row[4][0] for row in socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)}
    if not addresses:
        raise ValueError("网页地址无法解析")
    for address in addresses:
        ip = ipaddress.ip_address(address)
        if isinstance(ip, ipaddress.IPv6Address):
            if ip.ipv4_mapped:
                ip = ip.ipv4_mapped
            elif ip.sixtofour or ip.teredo or ip in ipaddress.ip_network("64:ff9b::/96"):
                raise ValueError("禁止访问非公网地址")
        if not ip.is_global or ip.is_multicast or ip.is_reserved:
            raise ValueError("禁止访问非公网地址")
    return origin, host, port, sorted(addresses)


def fetch_html(url):
    for _ in range(5):
        origin, host, port, addresses = public_origin(url)
        path = (origin.path or "/") + ("?" + origin.query if origin.query else "")
        timeout = urllib3.Timeout(connect=5, total=10)
        for address in addresses:
            options = {"assert_hostname": host, "server_hostname": host, "cert_reqs": "CERT_REQUIRED"} \
                if origin.scheme == "https" else {}
            pool_class = urllib3.HTTPSConnectionPool if options else urllib3.HTTPConnectionPool
            authority = f"[{host}]" if ":" in host else host
            pool = pool_class(address, port, timeout=timeout, **options)
            try:
                response = pool.urlopen("GET", path, headers={"Host": authority, "Accept": "text/html", "Accept-Encoding": "identity"},
                                        preload_content=False, redirect=False, retries=False)
                try:
                    if response.status in (301, 302, 303, 307, 308) and response.headers.get("Location"):
                        url = urljoin(url, response.headers["Location"])
                        break
                    media = response.headers.get("Content-Type", "")
                    if response.status != 200 or media.split(";")[0].strip().lower() not in {
                            "text/html", "application/xhtml+xml"}:
                        raise ValueError("该地址未返回可解析的网页")
                    blocks = bytearray()
                    for block in response.stream(65536, decode_content=True):
                        blocks.extend(block)
                        if len(blocks) > MAX_WEB_BYTES:
                            raise ValueError("网页正文超过 5 MB")
                    charset = re.search(r"charset\s*=\s*['\"]?([\w-]+)", media, re.I)
                    if charset:
                        try:
                            return bytes(blocks).decode(charset.group(1)).encode()
                        except (LookupError, UnicodeError):
                            pass
                    return bytes(blocks)
                finally:
                    response.close()
            except (urllib3.exceptions.ConnectTimeoutError, urllib3.exceptions.NewConnectionError):
                continue
            finally:
                pool.close()
        else:
            raise ValueError("网页连接失败")
    raise ValueError("网页跳转次数过多")


@router.post("/documents/web")
def web_document(payload: WebURL):
    from fastapi import Response

    try:
        return Response(fetch_html(payload.url), media_type="application/octet-stream")
    except (OSError, ValueError, urllib3.exceptions.HTTPError) as error:
        raise HTTPException(400, str(error)) from error
