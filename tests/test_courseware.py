from __future__ import annotations

import gzip
import sys
import tempfile
import unittest
from io import BytesIO
from pathlib import Path

import requests
from urllib3.response import HTTPResponse


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "xmu-rollcall-cli"))

from xmu_rollcall.courseware import (  # noqa: E402
    CoursewareItem,
    _courseware_resource_key,
    _write_resume_metadata,
    _get_modules_cached,
    available_path,
    download_courseware,
    fetch_courses,
    fetch_courseware,
    reset_modules_cache,
    sanitize_filename,
)
from xmu_rollcall.utils import SessionExpiredError  # noqa: E402


def make_item(**overrides) -> CoursewareItem:
    values = {
        "course_id": "1",
        "activity_id": "2",
        "activity_title": "Lecture",
        "activity_type": "material",
        "module_name": "PPT",
        "syllabus_name": "",
        "upload_id": "3",
        "reference_id": "4",
        "filename": "lecture.pdf",
        "size": 2048,
        "media_type": "document",
        "published_at": "2026-01-01T00:00:00Z",
        "upload_status": "ready",
        "allow_download": True,
    }
    values.update(overrides)
    return CoursewareItem(**values)


class FakeResponse:
    status_code = 200
    headers = {"Content-Type": "application/pdf"}

    def raise_for_status(self):
        return None

    def iter_content(self, chunk_size):
        yield b"part-one"
        yield b"part-two"

    def close(self):
        return None


class FakeSignedUrlResponse:
    status_code = 200
    headers = {"Content-Type": "application/json"}

    def raise_for_status(self):
        return None

    def json(self):
        return {"url": "https://storage.example.test/signed-file"}


class FakeSession:
    def __init__(self):
        self.urls = []

    def get(self, url, **kwargs):
        self.urls.append(url)
        if url.endswith("/api/uploads/reference/4/url"):
            return FakeSignedUrlResponse()
        if url == "https://storage.example.test/signed-file":
            return FakeResponse()
        raise AssertionError(f"Unexpected request: {url}")


class CoursewareTests(unittest.TestCase):
    def test_download_status_respects_platform_permission(self):
        self.assertEqual(make_item().download_status, "可下载")
        self.assertEqual(make_item(allow_download=False).download_status, "可下载（平台版权保护）")
        self.assertEqual(make_item(upload_id="").download_status, "已保存入口")

    def test_sanitize_filename_for_windows(self):
        self.assertEqual(sanitize_filename('a<b>:c?.pdf'), "a_b__c_.pdf")
        self.assertEqual(sanitize_filename("CON.txt"), "_CON.txt")

    def test_available_path_does_not_overwrite(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            directory = Path(temp_dir)
            (directory / "lecture.pdf").write_bytes(b"existing")
            self.assertEqual(available_path(directory, "lecture.pdf").name, "lecture (2).pdf")

    def test_download_streams_to_final_file(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            session = FakeSession()
            target = download_courseware(session, make_item(), temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")
            self.assertFalse(target.with_name(target.name + ".part").exists())
            self.assertTrue(session.urls[0].endswith("/api/uploads/reference/4/url"))
            self.assertEqual(session.urls[1], "https://storage.example.test/signed-file")

    def test_download_allows_copyright_protected_item(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            session = FakeSession()
            target = download_courseware(session, make_item(allow_download=False), temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")
            self.assertTrue(session.urls[0].endswith("/api/uploads/reference/4/url"))

    def test_fetch_courses_keeps_platform_order_and_filter_metadata(self):
        class JsonResponse:
            status_code = 200

            def raise_for_status(self):
                return None

            def json(self):
                return {"courses": [
                    {
                        "id": "c2",
                        "name": "Second Course",
                        "academic_year": {"name": "2025-2026"},
                        "semester": {"code": "2025-2026-2"},
                    },
                    {
                        "id": "c1",
                        "name": "First Course",
                        "academic_year": {"name": "2025-2026"},
                        "semester": {"code": "2025-2026-1"},
                    },
                ]}

        class CourseListSession:
            def get(self, url, **kwargs):
                return JsonResponse()

        courses, _source = fetch_courses(CourseListSession())
        self.assertEqual([course.course_id for course in courses], ["c2", "c1"])
        self.assertEqual(courses[0].term, "2025-2026")
        self.assertEqual(courses[0].semester_code, "2025-2026-2")
        self.assertIn("2025-2026", courses[0].search_text)

    def test_empty_course_payload_reports_a_non_blank_reason(self):
        # 六端点全部 200 但列表为空：errors 为空，旧实现拼出「课程列表接口读取失败：」
        # 的空尾文案（用户看不到任何原因）。必须给出可读的兜底原因。
        class EmptyJsonResponse:
            status_code = 200

            def raise_for_status(self):
                return None

            def json(self):
                return {"courses": []}

        class EmptyCourseSession:
            def get(self, url, **kwargs):
                return EmptyJsonResponse()

        with self.assertRaises(RuntimeError) as ctx:
            fetch_courses(EmptyCourseSession())

        message = str(ctx.exception)
        self.assertTrue(message.startswith("课程列表接口读取失败："))
        self.assertNotEqual(message.strip(), "课程列表接口读取失败：")
        self.assertGreater(len(message.split("：", 1)[1].strip()), 0)

    def test_homework_is_filtered_before_detail_request(self):
        class JsonResponse:
            status_code = 200

            def __init__(self, payload):
                self.payload = payload

            def raise_for_status(self):
                return None

            def json(self):
                return self.payload

        class TrackingSession:
            def __init__(self):
                self.urls = []

            def get(self, url, **kwargs):
                self.urls.append(url)
                if url.endswith("/courseware-activities"):
                    return JsonResponse([
                        {"id": 10, "type": "homework", "title": "Assignment"},
                        {"id": 11, "type": "material", "title": "Slides"},
                    ])
                if url.endswith("/modules"):
                    return JsonResponse({"modules": []})
                if url.endswith("/activities/11"):
                    return JsonResponse({
                        "id": 11,
                        "type": "material",
                        "title": "Slides",
                        "uploads": [],
                    })
                raise AssertionError(f"Unexpected request: {url}")

        session = TrackingSession()
        items = fetch_courseware(session, "1")
        self.assertEqual([item.activity_id for item in items], ["11"])
        self.assertFalse(any(url.endswith("/activities/10") for url in session.urls))

    def test_courseware_details_follow_module_order(self):
        class JsonResponse:
            status_code = 200

            def __init__(self, payload):
                self.payload = payload

            def raise_for_status(self):
                return None

            def json(self):
                return self.payload

        class MultiActivitySession:
            def __init__(self):
                self.urls = []

            def get(self, url, **kwargs):
                self.urls.append(url)
                if url.endswith("/courseware-activities"):
                    return JsonResponse([
                        {"id": 22, "type": "material", "title": "B", "module_id": "m2", "syllabus_id": 0},
                        {"id": 21, "type": "material", "title": "A", "module_id": "m1", "syllabus_id": 0},
                        {"id": 23, "type": "homework", "title": "Homework"},
                    ])
                if url.endswith("/modules"):
                    return JsonResponse({"modules": [
                        {"id": "m1", "name": "第一章", "syllabuses": []},
                        {"id": "m2", "name": "第二章", "syllabuses": []},
                    ]})
                if url.endswith("/activities/21"):
                    return JsonResponse({
                        "id": 21,
                        "type": "material",
                        "title": "A",
                        "module_id": "m1",
                        "syllabus_id": 0,
                        "uploads": [{
                            "id": "u21",
                            "reference_id": "r21",
                            "name": "a.pdf",
                            "size": 10,
                            "status": "ready",
                            "allow_download": True,
                        }],
                    })
                if url.endswith("/activities/22"):
                    return JsonResponse({
                        "id": 22,
                        "type": "material",
                        "title": "B",
                        "module_id": "m2",
                        "syllabus_id": 0,
                        "uploads": [{
                            "id": "u22",
                            "reference_id": "r22",
                            "name": "b.pdf",
                            "size": 20,
                            "status": "ready",
                            "allow_download": False,
                        }],
                    })
                raise AssertionError(f"Unexpected request: {url}")

        session = MultiActivitySession()
        items = fetch_courseware(session, "1")
        self.assertEqual([item.activity_id for item in items], ["21", "22"])
        self.assertEqual(items[1].download_status, "可下载（平台版权保护）")
        self.assertFalse(any(url.endswith("/activities/23") for url in session.urls))

    def test_exam_detail_404_does_not_block_courseware(self):
        class JsonResponse:
            def __init__(self, payload, status_code=200):
                self.payload = payload
                self.status_code = status_code

            def raise_for_status(self):
                if self.status_code >= 400:
                    import requests
                    raise requests.HTTPError(f"{self.status_code} error")

            def json(self):
                return self.payload

        class MixedActivitySession:
            def get(self, url, **kwargs):
                if url.endswith("/courseware-activities"):
                    return JsonResponse([
                        {"id": 33876, "type": "exam", "title": "Optional exam"},
                        {"id": 11, "type": "material", "title": "Slides"},
                    ])
                if url.endswith("/modules"):
                    return JsonResponse({"modules": []})
                if url.endswith("/activities/33876"):
                    return JsonResponse({}, 404)
                if url.endswith("/activities/11"):
                    return JsonResponse({
                        "id": 11,
                        "type": "material",
                        "title": "Slides",
                        "uploads": [],
                    })
                raise AssertionError(f"Unexpected request: {url}")

        items = fetch_courseware(MixedActivitySession(), "102746")
        self.assertEqual([item.activity_id for item in items], ["11"])

    def test_detail_thread_session_expired_propagates(self):
        # 体检报告 P1-3：课件详情线程里的会话过期必须向上抛（触发重登引导），
        # 不许被通用 except 转成假「资源缺失」条目。
        class JsonResponse:
            def __init__(self, payload):
                self.payload = payload
                self.status_code = 200
                self.headers = {"Content-Type": "application/json"}

            def raise_for_status(self):
                return None

            def json(self):
                return self.payload

        class ExpiredDetailSession:
            def __init__(self):
                self.detail_requests = 0

            def get(self, url, **kwargs):
                if url.endswith("/courseware-activities"):
                    return JsonResponse([{"id": 11, "type": "material", "title": "Slides"}])
                if url.endswith("/modules"):
                    return JsonResponse({"modules": []})
                if url.endswith("/activities/11"):
                    self.detail_requests += 1
                    raise SessionExpiredError("登录已过期，请重新登录")
                raise AssertionError(f"Unexpected request: {url}")

        reset_modules_cache()
        session = ExpiredDetailSession()
        with self.assertRaises(SessionExpiredError):
            fetch_courseware(session, "102746")
        self.assertEqual(session.detail_requests, 1)

    def test_download_saves_entry_for_link_without_attachment(self):
        item = make_item(
            activity_id="99",
            activity_title="Course page",
            activity_type="web_link",
            upload_id="",
            reference_id="",
            filename="",
            upload_status="",
            source_url="https://example.test/course/page",
        )
        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(FakeSession(), item, temp_dir)
            self.assertEqual(target.suffix, ".url")
            self.assertIn("https://example.test/course/page", target.read_text(encoding="utf-8"))

    def test_download_direct_video_url_without_attachment(self):
        class DirectVideoSession:
            def get(self, url, **kwargs):
                self.url = url
                return FakeResponse()

        item = make_item(
            activity_id="100",
            activity_title="Video",
            activity_type="online_video",
            upload_id="",
            reference_id="",
            filename="video.mp4",
            upload_status="",
            source_url="https://media.example.test/video.mp4",
        )
        with tempfile.TemporaryDirectory() as temp_dir:
            session = DirectVideoSession()
            target = download_courseware(session, item, temp_dir)
            self.assertEqual(session.url, "https://media.example.test/video.mp4")
            self.assertEqual(target.read_bytes(), b"part-onepart-two")


class SignedUrlFallbackTests(unittest.TestCase):
    """下载权限兜底链：reference 直链被版权保护拒绝时退到预览变体 / for-ai 直链。"""

    SIGNED_FILE = "https://storage.example.test/signed-file"

    class JsonResponse:
        def __init__(self, payload, status_code=200):
            self.payload = payload
            self.status_code = status_code
            self.headers = {"Content-Type": "application/json"}

        def raise_for_status(self):
            if self.status_code >= 400:
                raise requests.HTTPError(f"{self.status_code} Error", response=self)

        def json(self):
            return self.payload

    class ChainSession:
        """按 URL 片段路由的假会话；记录请求顺序，未登记请求直接判失败。"""

        def __init__(self, routes):
            self.routes = routes
            self.urls = []

        def get(self, url, **kwargs):
            self.urls.append(url)
            for fragment, responder in self.routes.items():
                if fragment in url:
                    return responder() if callable(responder) else responder
            raise AssertionError(f"Unexpected request: {url}")

    def make_response(self):
        return FakeResponse()

    def test_signed_url_endpoints_order_and_dedup(self):
        from xmu_rollcall.courseware import signed_url_endpoints

        item = make_item()
        self.assertEqual(
            signed_url_endpoints(item),
            (
                "/api/uploads/reference/4/url",
                "/api/uploads/reference/document/4/url?preview=true",
                "/api/uploads/3/download-url-for-ai",
            ),
        )
        # 只有 upload_id 时 for-ai 是唯一候选（原先只会存 .url 快捷方式）
        self.assertEqual(
            signed_url_endpoints(make_item(reference_id="")),
            ("/api/uploads/3/download-url-for-ai",),
        )
        # 视频附件的预览变体带 video 段
        self.assertIn(
            "/api/uploads/reference/video/4/url?preview=true",
            signed_url_endpoints(make_item(media_type="video")),
        )

    def test_download_falls_back_to_preview_variant_when_reference_forbidden(self):
        cases = (
            # (被拒片段, 成功片段)
            ("/api/uploads/reference/4/url", "/api/uploads/reference/document/4/url?preview=true"),
        )
        for forbidden, working in cases:
            with self.subTest(forbidden=forbidden):
                session = self.ChainSession({
                    working: self.JsonResponse({"status": "ready", "url": self.SIGNED_FILE}),
                    forbidden: self.JsonResponse({"error": "forbidden"}, status_code=403),
                    self.SIGNED_FILE: self.make_response(),
                })
                with tempfile.TemporaryDirectory() as temp_dir:
                    target = download_courseware(session, make_item(allow_download=False), temp_dir)
                    self.assertEqual(target.read_bytes(), b"part-onepart-two")
                self.assertTrue(session.urls[0].endswith(forbidden))
                self.assertTrue(session.urls[1].endswith(working))
                self.assertEqual(session.urls[2], self.SIGNED_FILE)

    def test_download_falls_back_to_for_ai_when_reference_endpoints_forbidden(self):
        session = self.ChainSession({
            "/api/uploads/3/download-url-for-ai": self.JsonResponse({"url": self.SIGNED_FILE}),
            "/api/uploads/reference/": self.JsonResponse({"error": "forbidden"}, status_code=403),
            self.SIGNED_FILE: self.make_response(),
        })
        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(session, make_item(allow_download=False), temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")
        self.assertEqual(len(session.urls), 4)
        self.assertIn("/api/uploads/3/download-url-for-ai", session.urls[2])

    def test_download_uses_for_ai_when_reference_id_missing(self):
        session = self.ChainSession({
            "/api/uploads/3/download-url-for-ai": self.JsonResponse({"url": self.SIGNED_FILE}),
            self.SIGNED_FILE: self.make_response(),
        })
        item = make_item(reference_id="", allow_download=False)
        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(session, item, temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")
            self.assertEqual(session.urls[0], "https://lnt.xmu.edu.cn/api/uploads/3/download-url-for-ai")

    def test_all_endpoints_forbidden_raises_permission_error(self):
        session = self.ChainSession({
            "/api/uploads/": self.JsonResponse({"error": "forbidden"}, status_code=403),
        })
        with tempfile.TemporaryDirectory() as temp_dir:
            with self.assertRaises(PermissionError) as caught:
                download_courseware(session, make_item(allow_download=False), temp_dir)
            message = str(caught.exception)
            self.assertIn("平台拒绝下载该课件", message)
            self.assertIn("已尝试 3 条直链", message)
            self.assertFalse(list(Path(temp_dir).glob("*.url")))
        self.assertEqual(len(session.urls), 3)

    def test_session_expired_on_first_endpoint_stops_fallback_chain(self):
        session = self.ChainSession({
            "/api/uploads/reference/4/url": self.JsonResponse({"error": "unauthorized"}, status_code=401),
        })
        with tempfile.TemporaryDirectory() as temp_dir:
            with self.assertRaises(SessionExpiredError):
                download_courseware(session, make_item(), temp_dir)
        # 会话过期是终态：不再空跑剩余端点
        self.assertEqual(len(session.urls), 1)


class ModulesCacheTests(unittest.TestCase):
    """modules TTL 缓存：TTL 内同一课程只发一次章节请求，不同课程互不共享。"""

    def setUp(self):
        reset_modules_cache()

    def tearDown(self):
        reset_modules_cache()

    class _JsonResponse:
        status_code = 200

        def __init__(self, payload):
            self._payload = payload

        def raise_for_status(self):
            return None

        def json(self):
            return self._payload

    class _CountingSession:
        def __init__(self):
            self.module_calls = 0

        def get(self, url, **kwargs):
            if "/modules" in url:
                self.module_calls += 1
                return ModulesCacheTests._JsonResponse({"modules": []})
            return ModulesCacheTests._JsonResponse({})

    def test_same_course_hits_cache_within_ttl(self):
        sess = self._CountingSession()
        first = _get_modules_cached(sess, "course-1")
        second = _get_modules_cached(sess, "course-1")
        self.assertIs(first, second)
        self.assertEqual(1, sess.module_calls)

    def test_different_courses_have_independent_entries(self):
        sess = self._CountingSession()
        _get_modules_cached(sess, "course-1")
        _get_modules_cached(sess, "course-2")
        self.assertEqual(2, sess.module_calls)

    def test_different_sessions_do_not_share_same_course_entry(self):
        first = self._CountingSession()
        second = self._CountingSession()
        _get_modules_cached(first, "course-1")
        _get_modules_cached(second, "course-1")
        self.assertEqual(1, first.module_calls)
        self.assertEqual(1, second.module_calls)

    def test_direct_url_uses_url_path_when_query_or_fragment_is_present(self):
        from xmu_rollcall.courseware import _looks_direct_url

        self.assertTrue(_looks_direct_url("https://cdn.invalid/lecture.pdf?download=1#page=1"))
        self.assertTrue(_looks_direct_url("https://cdn.invalid/lecture.PDF#page=1"))


class ResumeDownloadTests(unittest.TestCase):
    """断点续传：.part 已有字节时带 Range 续传（206 追加）；服务端忽略 Range 返回 200 时全量覆盖。"""

    def _known_partial(self, partial, resource=None):
        _write_resume_metadata(partial, _courseware_resource_key(resource or self._direct_item()), '"fixture-v1"')

    class _BodyResponse:
        def __init__(self, status_code, body, extra_headers=None):
            self.status_code = status_code
            self.headers = {"Content-Type": "application/pdf", "ETag": '"fixture-v1"'}
            self.headers.update(extra_headers or {})
            self._body = body

        def raise_for_status(self):
            return None

        def iter_content(self, chunk_size):
            yield self._body

        def close(self):
            return None

    class _RangeSession:
        def __init__(self):
            self.range_header = None

        def get(self, url, **kwargs):
            self.range_header = (kwargs.get("headers") or {}).get("Range")
            if self.range_header:
                # 服务端支持 Range：返回剩余部分
                return ResumeDownloadTests._BodyResponse(
                    206, b"+resumed", {"Content-Range": "bytes 8-15/16", "Content-Length": "8"},
                )
            return ResumeDownloadTests._BodyResponse(200, b"part-onepart-two")

    class _RangeIgnoringSession:
        """服务端不支持 Range：忽略 Range 头返回 200 全量。"""

        def __init__(self):
            self.range_header = None

        def get(self, url, **kwargs):
            self.range_header = (kwargs.get("headers") or {}).get("Range")
            return ResumeDownloadTests._BodyResponse(200, b"part-onepart-two")

    @staticmethod
    def _direct_item():
        return make_item(upload_id="", source_url="https://storage.example.test/file.pdf", filename="file.pdf")

    def test_resume_appends_partial_with_206(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            partial = Path(temp_dir) / "file.pdf.part"
            partial.write_bytes(b"part-one")
            self._known_partial(partial)
            sess = self._RangeSession()
            target = download_courseware(sess, self._direct_item(), temp_dir)
            self.assertEqual(b"part-one+resumed", target.read_bytes())
            self.assertEqual("bytes=8-", sess.range_header)
            self.assertFalse(partial.exists())

    def test_short_body_against_content_length_keeps_partial(self):
        # 服务端提前断流但连接正常结束：iter_content 不报错，截断文件不得被
        # os.replace 扶正为成品——比对 Content-Length 不符即报错保留 .part
        class ShortResponse:
            status_code = 200
            headers = {"Content-Type": "application/pdf", "Content-Length": "20"}

            def raise_for_status(self):
                return None

            def iter_content(self, chunk_size):
                yield b"part-one"  # 8 字节 < 20

            def close(self):
                return None

        class ShortSession:
            def get(self, url, **kwargs):
                return ShortResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            with self.assertRaises(RuntimeError) as ctx:
                download_courseware(ShortSession(), self._direct_item(), temp_dir)
            self.assertIn("下载不完整", str(ctx.exception))
            self.assertTrue((Path(temp_dir) / "file.pdf.part").exists())
            self.assertFalse((Path(temp_dir) / "file.pdf").exists())

    def test_content_length_match_promotes_normally(self):
        class FullResponse:
            status_code = 200
            headers = {"Content-Type": "application/pdf", "Content-Length": "16"}

            def raise_for_status(self):
                return None

            def iter_content(self, chunk_size):
                yield b"part-onepart-two"  # 恰 16 字节

            def close(self):
                return None

        class FullSession:
            def get(self, url, **kwargs):
                return FullResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(FullSession(), self._direct_item(), temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")
            self.assertFalse((Path(temp_dir) / "file.pdf.part").exists())

    def test_server_ignoring_range_restarts_from_scratch(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            partial = Path(temp_dir) / "file.pdf.part"
            partial.write_bytes(b"stale-bytes")
            self._known_partial(partial)
            sess = self._RangeIgnoringSession()
            target = download_courseware(sess, self._direct_item(), temp_dir)
            # 200 全量覆盖：不得把旧 .part 字节重复拼接
            self.assertEqual(b"part-onepart-two", target.read_bytes())
            self.assertIsNotNone(sess.range_header)
            self.assertFalse(partial.exists())

    def test_206_wrong_content_range_preserves_partial(self):
        class WrongRangeResponse(ResumeDownloadTests._BodyResponse):
            def __init__(self):
                super().__init__(206, b"+resumed", {"Content-Range": "bytes 0-7/16", "Content-Length": "8"})

        class WrongRangeSession:
            def get(self, url, **kwargs):
                return WrongRangeResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            partial = Path(temp_dir) / "file.pdf.part"
            partial.write_bytes(b"part-one")
            self._known_partial(partial)
            with self.assertRaisesRegex(RuntimeError, "下载范围无效"):
                download_courseware(WrongRangeSession(), self._direct_item(), temp_dir)
            self.assertEqual(partial.read_bytes(), b"part-one")
            self.assertFalse((Path(temp_dir) / "file.pdf").exists())

    def test_206_non_final_range_preserves_partial(self):
        class NonFinalResponse(ResumeDownloadTests._BodyResponse):
            def __init__(self):
                super().__init__(206, b"middle", {"Content-Range": "bytes 8-13/16", "Content-Length": "6"})

        class NonFinalSession:
            def get(self, url, **kwargs):
                return NonFinalResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            partial = Path(temp_dir) / "file.pdf.part"
            partial.write_bytes(b"part-one")
            self._known_partial(partial)
            with self.assertRaisesRegex(RuntimeError, "未覆盖文件末尾"):
                download_courseware(NonFinalSession(), self._direct_item(), temp_dir)
            self.assertEqual(partial.read_bytes(), b"part-one")

    def test_206_invalid_ranges_and_short_body_preserve_partial(self):
        cases = (
            ("missing", {}, "下载范围无效"),
            ("malformed", {"Content-Range": "bytes nope"}, "下载范围无效"),
            ("wrong-start", {"Content-Range": "bytes 0-15/16"}, "下载范围无效"),
            ("out-of-bounds", {"Content-Range": "bytes 8-20/16"}, "下载范围无效"),
            ("non-final", {"Content-Range": "bytes 8-11/16"}, "未覆盖文件末尾"),
            ("short-body", {"Content-Range": "bytes 8-15/16", "Content-Length": "8"}, "下载不完整"),
        )
        for label, extra_headers, message in cases:
            with self.subTest(label=label), tempfile.TemporaryDirectory() as temp_dir:
                partial = Path(temp_dir) / "file.pdf.part"
                partial.write_bytes(b"part-one")
                self._known_partial(partial)

                class InvalidResponse(ResumeDownloadTests._BodyResponse):
                    def __init__(self):
                        body = b"+resumed" if label != "short-body" else b"short"
                        super().__init__(206, body, extra_headers)

                class InvalidSession:
                    def get(self, url, **kwargs):
                        return InvalidResponse()

                with self.assertRaisesRegex(RuntimeError, message):
                    download_courseware(InvalidSession(), self._direct_item(), temp_dir)
                self.assertEqual(partial.read_bytes(), b"part-one")
                self.assertFalse(list(Path(temp_dir).glob(".xmu-download-*.chunk")))

    def test_206_compressed_response_does_not_touch_partial(self):
        class CompressedResponse(ResumeDownloadTests._BodyResponse):
            def __init__(self):
                super().__init__(
                    206,
                    b"+resumed",
                    {"Content-Range": "bytes 8-15/16", "Content-Length": "8", "Content-Encoding": "gzip"},
                )

        class CompressedSession:
            def get(self, url, **kwargs):
                return CompressedResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            partial = Path(temp_dir) / "file.pdf.part"
            partial.write_bytes(b"part-one")
            self._known_partial(partial)
            with self.assertRaisesRegex(RuntimeError, "压缩的断点续传"):
                download_courseware(CompressedSession(), self._direct_item(), temp_dir)
            self.assertEqual(partial.read_bytes(), b"part-one")
            self.assertFalse(list(Path(temp_dir).glob(".xmu-download-*.chunk")))

    def test_gzip_full_response_skips_encoded_content_length_check(self):
        payload = b"decompressed"
        encoded = gzip.compress(payload)

        class GzipResponse(requests.Response):
            def __init__(self):
                super().__init__()
                self.status_code = 200
                self.url = "https://storage.example.test/file.pdf"
                self.headers = {
                    "Content-Type": "application/pdf",
                    "Content-Encoding": "gzip",
                    "Content-Length": str(len(encoded)),
                }
                self.raw = HTTPResponse(
                    body=BytesIO(encoded), headers=self.headers, status=200, preload_content=False,
                )

        class GzipSession:
            def get(self, url, **kwargs):
                return GzipResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(GzipSession(), self._direct_item(), temp_dir)
            self.assertEqual(target.read_bytes(), payload)

    def test_206_long_filename_uses_short_temp_prefix_and_cleans_chunk(self):
        filename = "a" * 240 + ".pdf"
        item = self._direct_item()
        item = CoursewareItem(**{**item.__dict__, "filename": filename})

        class RangeResponse(ResumeDownloadTests._BodyResponse):
            def __init__(self):
                super().__init__(206, b"+resumed", {"Content-Range": "bytes 8-15/16", "Content-Length": "8"})

        class RangeSession:
            def get(self, url, **kwargs):
                return RangeResponse()

        with tempfile.TemporaryDirectory() as temp_dir:
            target = Path(temp_dir) / (sanitize_filename(filename) + ".part")
            target.write_bytes(b"part-one")
            self._known_partial(target, item)
            final = download_courseware(RangeSession(), item, temp_dir)
            self.assertEqual(final.read_bytes(), b"part-one+resumed")
            self.assertFalse(list(Path(temp_dir).glob(".xmu-download-*.chunk")))


    def test_fetch_courses_session_expired_short_circuits(self):
        class UnauthorizedResponse:
            status_code = 401
            headers = {"Content-Type": "application/json"}

            def json(self):
                return {}

        class ExpiredSession:
            def __init__(self):
                self.urls = []

            def get(self, url, **kwargs):
                self.urls.append(url)
                return UnauthorizedResponse()

        session = ExpiredSession()
        with self.assertRaises(SessionExpiredError):
            fetch_courses(session)
        # 终态短路：第一个端点命中 401 即上抛，不得再对剩余 5 个端点空跑
        self.assertEqual(len(session.urls), 1)

    def test_fetch_courses_non_expired_error_continues_endpoints(self):
        class ForbiddenResponse:
            status_code = 403
            headers = {"Content-Type": "application/json"}

            def json(self):
                return {}

        class OkResponse:
            status_code = 200
            headers = {"Content-Type": "application/json"}

            def raise_for_status(self):
                return None

            def json(self):
                return {"courses": [{"id": "c1", "name": "Course"}]}

        class MixedSession:
            def __init__(self):
                self.urls = []

            def get(self, url, **kwargs):
                self.urls.append(url)
                # 首端点 403（资源级）记账续探，次端点成功返回
                return ForbiddenResponse() if len(self.urls) == 1 else OkResponse()

        courses, _source = fetch_courses(MixedSession())
        self.assertEqual([course.course_id for course in courses], ["c1"])

    def test_resolve_signed_url_network_error_raises_runtime_error_not_permission_error(self):
        from xmu_rollcall.courseware import resolve_signed_download_url

        class OfflineSession:
            def get(self, url, **kwargs):
                raise requests.ConnectionError("network unreachable")

        with self.assertRaises(RuntimeError) as ctx:
            resolve_signed_download_url(OfflineSession(), make_item())
        self.assertNotIsInstance(ctx.exception, PermissionError)
        self.assertIn("网络异常", str(ctx.exception))

    def test_download_falls_back_when_first_signed_url_returns_403(self):
        class Cdn403Response:
            status_code = 403
            headers = {"Content-Type": "text/plain"}

            def raise_for_status(self):
                raise requests.HTTPError("403", response=self)

            def close(self):
                return None

        session = SignedUrlFallbackTests.ChainSession({
            "/api/uploads/reference/4/url": SignedUrlFallbackTests.JsonResponse(
                {"url": "https://cdn-denied.example.test/file.pdf"},
            ),
            "/api/uploads/reference/document/4/url?preview=true": SignedUrlFallbackTests.JsonResponse(
                {"data": {"download_url": "/api/files/direct.pdf"}},
            ),
            "https://cdn-denied.example.test/file.pdf": Cdn403Response(),
            "https://lnt.xmu.edu.cn/api/files/direct.pdf": FakeResponse(),
        })
        with tempfile.TemporaryDirectory() as temp_dir:
            target = download_courseware(session, make_item(allow_download=False), temp_dir)
            self.assertEqual(target.read_bytes(), b"part-onepart-two")


if __name__ == "__main__":
    unittest.main()
