"""Read and download courseware available to the logged-in LNT account."""

from __future__ import annotations

import os
import json
import re
import tempfile
import threading
import time
import weakref
from concurrent.futures import ThreadPoolExecutor
from collections.abc import Callable
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

from . import request_probe
from .rollcall_models import first_value as _first_value
from .worker_sessions import ThreadLocalSessions
from .utils import (
    API_TIMEOUT,
    DOWNLOAD_TIMEOUT,
    SessionExpiredError,
    base_url,
    clone_session,
    headers,
    ordered_endpoints,
    remember_good_endpoint,
    response_session_expired,
    unwrap_list as _unwrap_list,
)


COURSE_ENDPOINTS = (
    "/api/my-courses?per_page=1000",
    "/api/courses?role=student&per_page=1000",
    "/api/courses?course_role=student&per_page=1000",
    "/api/my/courses?per_page=1000",
    "/api/courses?per_page=1000",
    "/api/courses",
)

API_HEADERS = {**headers, "Accept": "application/json, text/plain, */*"}
COURSEWARE_DETAIL_WORKERS = 8
NON_COURSEWARE_TYPES = {"homework", "exam"}
DIRECT_URL_EXTENSIONS = (
    ".pdf", ".ppt", ".pptx", ".doc", ".docx", ".xls", ".xlsx", ".zip",
    ".rar", ".7z", ".mp4", ".mov", ".m4v", ".mp3", ".m4a", ".m3u8",
)
WINDOWS_RESERVED_NAMES = {
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{number}" for number in range(1, 10)),
    *(f"LPT{number}" for number in range(1, 10)),
}

# available_path 同名查名的防御性上限，与安卓 CoursewareClient.reserveDownloadFiles 一致（D3）
MAX_AVAILABLE_PATH_ATTEMPTS = 50
# 以 UTF-16 单元计数，为编号、.part.resume.json 及其原子写临时后缀留空间。
MAX_FILENAME_UNITS = 230
_DOWNLOAD_ALLOCATION_LOCK = threading.RLock()
_RESERVED_DOWNLOAD_PATHS: set[Path] = set()


class DownloadCancelledError(RuntimeError):
    """用户取消下载；保留未完成内容，有可靠版本验证器时可续传。"""


def _check_download_cancelled(should_cancel):
    if should_cancel is not None and should_cancel():
        raise DownloadCancelledError("下载已取消，已保留断点续传记录")


@dataclass(frozen=True)
class CourseSummary:
    course_id: str
    title: str
    term: str = ""
    semester_code: str = ""
    search_text: str = ""

    @property
    def display_name(self) -> str:
        return f"{self.title}  [{self.term}]" if self.term else self.title


@dataclass(frozen=True)
class CoursewareItem:
    course_id: str
    activity_id: str
    activity_title: str
    activity_type: str
    module_name: str
    syllabus_name: str
    upload_id: str
    reference_id: str
    filename: str
    size: int
    media_type: str
    published_at: str
    upload_status: str
    allow_download: bool
    source_url: str = ""

    @property
    def download_status(self) -> str:
        if not self.upload_id:
            return "已保存入口" if self.entry_url else "资源缺失"
        if self.upload_status != "ready":
            return "文件处理中"
        if not self.allow_download:
            return "可下载（平台版权保护）"
        return "可下载"

    @property
    def entry_url(self) -> str:
        if self.source_url:
            return self.source_url
        if self.course_id and self.activity_id:
            return f"{base_url}/course/{self.course_id}/learning-activity#/{self.activity_id}"
        return ""


def _find_url(payload) -> str:
    if isinstance(payload, str):
        value = payload.strip()
        return value if value.startswith(("https://", "http://")) else ""
    if isinstance(payload, list):
        for item in payload:
            found = _find_url(item)
            if found:
                return found
    if isinstance(payload, dict):
        for key in (
            "url", "source_url", "link", "href", "video_url", "play_url",
            "resource_url", "download_url", "external_url", "preview_url",
        ):
            found = _find_url(payload.get(key))
            if found:
                return found
        for value in payload.values():
            found = _find_url(value)
            if found:
                return found
    return ""


def _activity_entry_url(course_id: str, activity_id: str) -> str:
    return f"{base_url}/course/{course_id}/learning-activity#/{activity_id}"


def _get_json(session, endpoint: str, label: str):
    """单端点直读 JSON。判定层（401/403/会话 302 页面）来自 request_probe
    单一来源；直读场景的处置语义：401/403 都直接上抛，其它非 200 走
    raise_for_status 交调用方重试链路。
    """
    response = session.get(f"{base_url}{endpoint}", headers=API_HEADERS, timeout=API_TIMEOUT)
    # 命中即原样上抛（异常由 request_probe 统一构造）。
    verdict = request_probe.classify_status(response.status_code, label)
    if verdict is not None:
        raise verdict
    response.raise_for_status()
    # 会话过期时平台返回 302 跳身份域（requests 自动跟随成 200 登录页），
    # 显式判定为会话过期而非「平台未返回 JSON」（与 Android 端对齐）
    if request_probe.detect_expired_page(response):
        raise request_probe.session_expired_error(label)
    try:
        return response.json()
    except ValueError as exc:
        raise RuntimeError(f"{label}失败：平台未返回 JSON 数据") from exc


def fetch_courses(session) -> tuple[list[CourseSummary], str]:
    errors = []
    # 端点记忆：上次成功的端点本次优先尝试，省掉 1~5 个必败探测请求
    for endpoint in ordered_endpoints("courses", COURSE_ENDPOINTS):
        try:
            payload = _get_json(session, endpoint, "课程列表读取")
        except SessionExpiredError:
            # 会话过期是终态：直接上抛走重新登录引导，不再记账续探剩余端点
            # （全部必败且空跑登录域）——与 core.fetch_first_json 的终态短路
            # 同语义（request_probe.classify_status 的 401 处置约定）。
            raise
        except Exception as exc:
            errors.append(f"{endpoint}: {exc}")
            continue

        raw_courses = _unwrap_list(payload, ("courses", "data", "items", "list", "results"))
        courses = []
        for raw in raw_courses:
            if not isinstance(raw, dict):
                continue
            course_id = _first_value(raw, ("id", "course_id", "courseId", "cid", "uuid"))
            title = _first_value(raw, ("name", "title", "course_title", "course_name", "display_name"))
            if not course_id or not title:
                continue
            academic_year = raw.get("academic_year")
            if isinstance(academic_year, dict):
                term = _first_value(academic_year, ("name", "code", "id"), "")
            else:
                term = academic_year or ""
            if not term:
                term = _first_value(raw, ("term_name", "semester_name", "term", "year"), "")
            if isinstance(term, dict):
                term = _first_value(term, ("name", "code", "id"), "")
            raw_semester = raw.get("semester")
            if isinstance(raw_semester, dict):
                semester_code = _first_value(raw_semester, ("code", "id", "name"), "")
            else:
                semester_code = raw_semester or term
            # search_text：学年筛选兜底用（app._courseware_course_matches_filters 在
            # term 不含学年时回退到此）。只保留筛选需要的字段，避免把整段 raw dict
            # （含无关字段/嵌套）转成串存进每个 CourseSummary 浪费内存。
            search_parts = [
                str(academic_year) if not isinstance(academic_year, dict)
                else _first_value(academic_year, ("name", "code", "id"), str(academic_year)),
                str(term),
                str(title),
                str(semester_code or ""),
            ]
            courses.append(CourseSummary(
                str(course_id),
                str(title),
                str(term),
                str(semester_code or ""),
                " ".join(part for part in search_parts if part),
            ))

        if courses:
            remember_good_endpoint("courses", endpoint)
            return courses, endpoint
    if errors:
        raise RuntimeError("课程列表接口读取失败：" + "；".join(errors[:4]))
    # 六个候选端点都返回了 200，却没解析出任何课程：可能是本账号当期无课，也可能是
    # 端点形状不再被识别。此处只保证用户可见文案不出现空尾（返回空列表还是报错的
    # 语义取舍需拍板，暂维持报错）。
    raise RuntimeError("课程列表接口读取失败：平台返回了空的课程列表（可尝试重新登录后刷新）")


def _module_lookup(modules: list) -> tuple[dict[str, str], dict[str, str]]:
    module_names: dict[str, str] = {}
    syllabus_names: dict[str, str] = {}
    for module in modules:
        if not isinstance(module, dict):
            continue
        module_id = str(module.get("id") or "")
        module_names[module_id] = str(module.get("name") or "未分组")
        for syllabus in module.get("syllabuses") or []:
            if isinstance(syllabus, dict):
                syllabus_names[str(syllabus.get("id") or syllabus.get("syllabus_id") or "")] = str(
                    syllabus.get("summary") or syllabus.get("name") or ""
                )
    return module_names, syllabus_names


def _courseware_order_lookup(modules: list) -> dict[tuple[str, str], tuple[int, int]]:
    order: dict[tuple[str, str], tuple[int, int]] = {}
    for module_index, module in enumerate(modules):
        if not isinstance(module, dict):
            continue
        module_id = str(module.get("id") or "")
        order[(module_id, "")] = (module_index, -1)
        order[(module_id, "0")] = (module_index, -1)
        for syllabus_index, syllabus in enumerate(module.get("syllabuses") or []):
            if not isinstance(syllabus, dict):
                continue
            syllabus_id = str(syllabus.get("id") or syllabus.get("syllabus_id") or "")
            order[(module_id, syllabus_id)] = (module_index, syllabus_index)
    return order


def _activity_number(activity: dict, fallback: int) -> int:
    try:
        return int(activity.get("id"))
    except (TypeError, ValueError):
        return fallback


def _activity_order_key(
    activity: dict,
    order_lookup: dict[tuple[str, str], tuple[int, int]],
    fallback_index: int,
) -> tuple[int, int, int, int]:
    module_id = str(activity.get("module_id") or "")
    syllabus_id = str(activity.get("syllabus_id") or "")
    module_order, syllabus_order = order_lookup.get(
        (module_id, syllabus_id),
        order_lookup.get((module_id, "0"), order_lookup.get((module_id, ""), (999999, 999999))),
    )
    return module_order, syllabus_order, _activity_number(activity, fallback_index), fallback_index


def _courseware_items_from_detail(
    course_id: str,
    activity: dict,
    detail: dict,
    module_names: dict[str, str],
    syllabus_names: dict[str, str],
) -> list[CoursewareItem]:
    uploads = detail.get("uploads") or []
    common = {
        "course_id": str(course_id),
        "activity_id": str(activity["id"]),
        "activity_title": str(detail.get("title") or activity.get("title") or "未命名课件"),
        "activity_type": str(detail.get("type") or activity.get("type") or "material"),
        "module_name": module_names.get(str(detail.get("module_id") or activity.get("module_id") or ""), "未分组"),
        "syllabus_name": syllabus_names.get(str(detail.get("syllabus_id") or activity.get("syllabus_id") or ""), ""),
        "published_at": str((detail.get("data") or {}).get("publish_time") or detail.get("created_at") or ""),
        "source_url": _find_url(detail) or _activity_entry_url(str(course_id), str(activity["id"])),
    }
    if not uploads:
        return [CoursewareItem(
            **common,
            upload_id="",
            reference_id="",
            filename="",
            size=0,
            media_type="",
            upload_status="",
            allow_download=False,
        )]

    items = []
    for upload in uploads:
        if not isinstance(upload, dict):
            continue
        items.append(CoursewareItem(
            **common,
            upload_id=str(upload.get("id") or ""),
            reference_id=str(upload.get("reference_id") or ""),
            filename=str(upload.get("name") or common["activity_title"]),
            size=int(upload.get("size") or 0),
            media_type=str(upload.get("type") or "file"),
            upload_status=str(upload.get("status") or ""),
            allow_download=bool(upload.get("allow_download")),
        ))
    return items


def _courseware_item_from_activity(
    course_id: str,
    activity: dict,
    module_names: dict[str, str],
    syllabus_names: dict[str, str],
    reason: str = "",
) -> CoursewareItem:
    activity_id = str(activity.get("id") or "")
    return CoursewareItem(
        course_id=str(course_id),
        activity_id=activity_id,
        activity_title=str(activity.get("title") or "未命名课件"),
        activity_type=str(activity.get("type") or "material"),
        module_name=module_names.get(str(activity.get("module_id") or ""), "未分组"),
        syllabus_name=syllabus_names.get(str(activity.get("syllabus_id") or ""), ""),
        upload_id="",
        reference_id="",
        filename="",
        size=0,
        media_type=reason or "entry",
        published_at=str(activity.get("created_at") or ""),
        upload_status="entry",
        allow_download=False,
        source_url=_find_url(activity) or _activity_entry_url(str(course_id), activity_id),
    )


# 章节结构（modules）一次会话内几乎不变，却随每次课件刷新重复拉取。
# 按 course_id 做 TTL 进程级缓存：命中则每门课每次刷新省 1 个 RTT；
# TTL 过期或进程重启后自然重新拉取。会话过期异常不缓存（直接上抛）。
MODULES_CACHE_TTL_SECONDS = 300
# Cache is scoped to the effective authenticated Session.  A course id can be
# reused by two accounts, and an old request may finish after an account switch;
# a process-wide course-id key would then leak the old account's module layout.
_modules_cache: weakref.WeakKeyDictionary[object, dict[str, tuple[float, dict]]] = weakref.WeakKeyDictionary()
_modules_cache_lock = threading.Lock()


def _modules_cache_scope(session):
    # The desktop clones a worker Session for each refresh but marks it with the
    # stable GUI-session scope, preserving the within-session TTL benefit while
    # keeping account changes isolated.  Direct callers naturally scope by the
    # Session object itself.
    return getattr(session, "_xmu_modules_cache_scope", session)


def _get_modules_cached(session, course_id: str):
    scope = _modules_cache_scope(session)
    with _modules_cache_lock:
        entries = _modules_cache.setdefault(scope, {})
        hit = entries.get(course_id)
        if hit is not None and time.monotonic() - hit[0] < MODULES_CACHE_TTL_SECONDS:
            return hit[1]
    payload = _get_json(session, f"/api/courses/{course_id}/modules", "课程章节读取")
    with _modules_cache_lock:
        # 写入时清过期项：TTL 只影响命中与否、过期条目永不删除的话，托盘
        # 常驻依次浏览全课程会让 payload 按课程数无界驻留内存
        now = time.monotonic()
        entries = _modules_cache.setdefault(scope, {})
        for key in [k for k, (ts, _p) in entries.items() if now - ts >= MODULES_CACHE_TTL_SECONDS]:
            del entries[key]
        entries[course_id] = (now, payload)
    return payload


def reset_modules_cache() -> None:
    """清空 modules 缓存（测试用，避免用例间进程级状态串扰）。"""
    with _modules_cache_lock:
        _modules_cache.clear()


def fetch_courseware(session, course_id: str) -> list[CoursewareItem]:
    activities = _get_json(
        session,
        f"/api/course/{course_id}/courseware-activities",
        "课件活动读取",
    )
    modules_payload = _get_modules_cached(session, course_id)
    modules = _unwrap_list(modules_payload, ("modules", "data", "items", "list"))
    module_names, syllabus_names = _module_lookup(modules)
    order_lookup = _courseware_order_lookup(modules)

    raw_activities = activities if isinstance(activities, list) else _unwrap_list(
        activities, ("activities", "data", "items", "list")
    )

    courseware_activities = [
        (index, activity)
        for index, activity in enumerate(raw_activities)
        if isinstance(activity, dict) and activity.get("id") and activity.get("type") not in NON_COURSEWARE_TYPES
    ]
    courseware_activities.sort(key=lambda indexed: _activity_order_key(indexed[1], order_lookup, indexed[0]))
    ordered_activities = [activity for _index, activity in courseware_activities]

    def load_activity_items(activity: dict) -> list[CoursewareItem]:
        # 每个线程持有独立 Session（threadlocal）：避免 8 线程并发请求共用主
        # session 的 cookiejar 竞争写入（requests 不保证 Session 线程安全）。
        # 课件读取是只读 API，无 Set-Cookie 回写需求，clone 用完即弃。
        thread_session = worker_sessions.get()
        try:
            detail = _get_json(thread_session, f"/api/activities/{activity['id']}", "课件详情读取")
            return _courseware_items_from_detail(course_id, activity, detail, module_names, syllabus_names)
        except SessionExpiredError:
            # 体检报告 P1-3：会话过期必须穿透本线程向上抛（触发 GUI 重登引导）。
            # 若被下方通用 except 吞掉，会把过期伪装成逐条「资源缺失」，
            # 用户看到整屏垃圾条目却永远等不到重新登录提示。
            raise
        except Exception as exc:
            return [_courseware_item_from_activity(course_id, activity, module_names, syllabus_names, str(exc))]

    items: list[CoursewareItem] = []
    if ordered_activities:
        max_workers = min(COURSEWARE_DETAIL_WORKERS, len(ordered_activities))
        # Exit the executor first: a failed detail must not close a sibling's
        # connection while that worker is still reading its response.
        with ThreadLocalSessions(session, clone_session) as worker_sessions, ThreadPoolExecutor(max_workers=max_workers) as executor:
            for activity_items in executor.map(load_activity_items, ordered_activities):
                items.extend(activity_items)

    return items


def sanitize_filename(filename: str, fallback: str = "courseware") -> str:
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", filename).strip().rstrip(". ")
    if not cleaned:
        cleaned = fallback
    if cleaned.split(".", 1)[0].upper() in WINDOWS_RESERVED_NAMES:
        cleaned = f"_{cleaned}"
    return _fit_filename(cleaned)


def _fit_filename(filename: str, numbered: str = "") -> str:
    suffix = Path(filename).suffix
    if len((suffix + numbered).encode("utf-16-le")) // 2 >= MAX_FILENAME_UNITS:
        suffix = ""
    stem = filename[:-len(suffix)] if suffix else filename
    budget = MAX_FILENAME_UNITS - len((numbered + suffix).encode("utf-16-le")) // 2
    stem = stem.encode("utf-16-le")[:budget * 2].decode("utf-16-le", errors="ignore").rstrip(". ")
    return (stem or "file") + numbered + suffix


def _resume_metadata_path(partial: Path) -> Path:
    return partial.with_name(partial.name + ".resume.json")


def _strong_etag(value) -> str | None:
    if not isinstance(value, str):
        return None
    value = value.strip()
    return value if re.fullmatch(r'"[\x21\x23-\x7e\x80-\xff]*"', value) else None


def _read_resume_metadata(partial: Path) -> dict | None:
    try:
        value = json.loads(_resume_metadata_path(partial).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(value, dict) or value.get("version") != 1 or not isinstance(value.get("resource"), str):
        return None
    if value.get("etag") is not None and _strong_etag(value["etag"]) is None:
        return None
    return value


def _write_resume_metadata(partial: Path, resource: str, etag: str | None) -> None:
    path = _resume_metadata_path(partial)
    temporary = path.with_name(path.name + ".tmp")
    try:
        temporary.write_text(json.dumps({"version": 1, "resource": resource, "etag": etag}), encoding="utf-8")
        os.replace(temporary, path)
    finally:
        try:
            temporary.unlink(missing_ok=True)
        except OSError:
            pass


def _courseware_resource_key(item: CoursewareItem) -> str:
    fields = [str(getattr(item, key, "") or "") for key in ("course_id", "activity_id", "upload_id", "reference_id")]
    # 附件以业务 ID 认领，不保存随时刷新的最终签名 URL；直链保留原来源，不能
    # 擅删查询参数（不同参数可能就是不同资源），只去掉不参与 HTTP 请求的 fragment。
    if not fields[2] and not fields[3]:
        fields.append(urlsplit(str(getattr(item, "source_url", "") or ""))._replace(fragment="").geturl())
    return json.dumps(fields, ensure_ascii=False, separators=(",", ":"))


def _download_path_keys(target: Path) -> tuple[Path, ...]:
    partial = target.with_name(target.name + ".part")
    metadata = _resume_metadata_path(partial)
    return target.resolve(), partial.resolve(), metadata.resolve(), metadata.with_name(metadata.name + ".tmp").resolve()


def available_path(directory: Path, filename: str, *, resource_key: str | None = None) -> Path:
    """在目录里挑一个不冲突的落地文件名（同名自动加序号）。

    D3：与安卓端 CoursewareClient.reserveDownloadFiles 的限次语义统一。
    本函数只做「查名」（exists/.part 探测），不碰磁盘写入，理论上不会失败到上限；
    上限是防御性兜底——避免极端目录（同名 >= MAX 个）下无限循环，命中即抛清晰错误。
    """
    with _DOWNLOAD_ALLOCATION_LOCK:
        clean = sanitize_filename(filename)
        for number in range(1, MAX_AVAILABLE_PATH_ATTEMPTS + 1):
            candidate = directory / (clean if number == 1 else _fit_filename(clean, f" ({number})"))
            if candidate.exists() or _RESERVED_DOWNLOAD_PATHS.intersection(_download_path_keys(candidate)):
                continue
            partial = candidate.with_name(candidate.name + ".part")
            if resource_key is not None and partial.exists():
                record = _read_resume_metadata(partial)
                if record is None or record["resource"] != resource_key:
                    # 旧版/异资源断点原样保留，不能只因同名就拼接。
                    continue
                return candidate
            return candidate
    raise RuntimeError("目录内同名课件过多，请清理后重试")


@contextmanager
def _reserve_download_path(directory: Path, filename: str, *, resource_key: str | None = None):
    # 仅分配时持锁，网络和写盘不阻塞其它下载。规范化路径让不同相对写法
    # 使用同一占位；finally 覆盖请求启动失败、写盘失败和正常返回。
    with _DOWNLOAD_ALLOCATION_LOCK:
        target = available_path(directory, filename, resource_key=resource_key)
        # 正式目标也可能恰好是另一任务的 .part；两种路径必须一起占用。
        keys = _download_path_keys(target)
        _RESERVED_DOWNLOAD_PATHS.update(keys)
    try:
        yield target
    finally:
        with _DOWNLOAD_ALLOCATION_LOCK:
            _RESERVED_DOWNLOAD_PATHS.difference_update(keys)


def _looks_direct_url(url: str) -> bool:
    return urlsplit(str(url)).path.lower().endswith(DIRECT_URL_EXTENSIONS)


def _write_url_shortcut(directory: Path, item: CoursewareItem) -> Path:
    with _reserve_download_path(directory, f"{item.filename or item.activity_title or item.activity_id}.url") as target:
        target.write_text(f"[InternetShortcut]\nURL={item.entry_url}\n", encoding="utf-8")
        return target


# 直链兜底链（下载权限优化，2026-12 三端实测）：
# 平台对 allow_download=False 的附件会拒绝 /api/uploads/reference/{id}/url，但同域
# 还有两条不校验该开关的取链路径——预览变体
# /api/uploads/reference/{type}/{id}/url?preview=true（type 为 document/file/video…），
# 与 /api/uploads/{upload_id}/download-url-for-ai（浏览器扩展/油猴脚本共用的
# “给 AI 的直链”）。依次尝试，任一成功即用；全部失败才判「平台拒绝下载」。
SIGNED_URL_REFERENCE_TYPES = ("document", "file", "video", "audio", "image", "scorm")
SIGNED_URL_LABEL = "签名下载地址读取"


def _signed_reference_type(item: CoursewareItem) -> str:
    media_type = str(item.media_type or "").strip().lower()
    return media_type if media_type in SIGNED_URL_REFERENCE_TYPES else "document"


def signed_url_endpoints(item: CoursewareItem) -> tuple[str, ...]:
    """按命中概率排列的直链候选端点（去重且保持顺序）。"""
    endpoints = []
    if item.reference_id:
        endpoints.append(f"/api/uploads/reference/{item.reference_id}/url")
        endpoints.append(
            f"/api/uploads/reference/{_signed_reference_type(item)}/{item.reference_id}/url?preview=true"
        )
    if item.upload_id:
        endpoints.append(f"/api/uploads/{item.upload_id}/download-url-for-ai")
    return tuple(dict.fromkeys(endpoints))


def _signed_url_from_payload(payload) -> str:
    if not isinstance(payload, dict):
        return ""
    candidates = [payload]
    nested = payload.get("data")
    if isinstance(nested, dict):
        candidates.append(nested)
    for container in candidates:
        for key in ("url", "download_url", "signed_url"):
            value = container.get(key)
            if isinstance(value, str):
                text = value.strip()
                if text.startswith("/"):
                    return f"{base_url}{text}"
                if text.startswith(("https://", "http://")):
                    return text
    return ""


def _is_refusal_exception(exc: Exception) -> bool:
    if isinstance(exc, PermissionError):
        return True
    response = getattr(exc, "response", None)
    status = getattr(response, "status_code", None)
    if status in (403, 404):
        return True
    message = str(exc)
    return "无权访问" in message or "403" in message or "404" in message


def resolve_signed_download_url(session, item: CoursewareItem) -> str:
    """取签名直链：多端点兜底，把「老师关了下载权限」的附件也拿下来。"""
    endpoints = signed_url_endpoints(item)
    if not endpoints:
        raise RuntimeError("课件缺少 reference_id/upload_id，无法获取签名下载地址")
    failures = []
    saw_refusal = False
    for endpoint in endpoints:
        try:
            payload = _get_json(session, endpoint, SIGNED_URL_LABEL)
        except SessionExpiredError:
            # 会话过期是终态：换端点也只会空跑登录域，直接上抛引导重新登录
            raise
        except Exception as exc:  # 403/404/网络异常：换下一个候选端点
            if _is_refusal_exception(exc):
                saw_refusal = True
            failures.append(f"{endpoint} -> {exc}")
            continue
        signed_url = _signed_url_from_payload(payload)
        if signed_url:
            return signed_url
        saw_refusal = True
        failures.append(f"{endpoint} -> 平台未返回有效的签名下载地址")
    summary = "；".join(failures)
    if not saw_refusal:
        raise RuntimeError(f"签名下载地址读取失败（网络异常：{summary}）")
    raise PermissionError(
        f"平台拒绝下载该课件（已尝试 {len(endpoints)} 条直链：{summary}）"
    )


def download_courseware(
    session, item: CoursewareItem, destination: str | Path, *,
    progress_callback: Callable[[int, int | None], None] | None = None,
    should_cancel: Callable[[], bool] | None = None,
) -> Path:
    _check_download_cancelled(should_cancel)
    directory = Path(destination)
    directory.mkdir(parents=True, exist_ok=True)
    if not item.upload_id:
        if item.source_url and _looks_direct_url(item.source_url):
            return _download_url(session, item.source_url, directory, item.filename or item.activity_title,
                                 progress_callback=progress_callback, should_cancel=should_cancel,
                                 resource_key=_courseware_resource_key(item))
        if item.entry_url:
            return _write_url_shortcut(directory, item)
        raise RuntimeError("资源缺失")
    if item.upload_status != "ready":
        if item.entry_url:
            return _write_url_shortcut(directory, item)
        raise PermissionError(item.download_status)
    # 直链兜底链：reference 端点被版权保护拒绝时，依次退到预览变体与 for-ai 直链；
    # 若前序候选返回的地址在真正下载阶段 403 且尚未写入任何断点字节，也继续尝试后续候选。
    endpoints = signed_url_endpoints(item)
    if not endpoints:
        raise RuntimeError("课件缺少 reference_id/upload_id，无法获取签名下载地址")
    failures = []
    saw_refusal = False
    for index, endpoint in enumerate(endpoints):
        try:
            payload = _get_json(session, endpoint, SIGNED_URL_LABEL)
        except SessionExpiredError:
            raise
        except Exception as exc:
            if _is_refusal_exception(exc):
                saw_refusal = True
            failures.append(f"{endpoint} -> {exc}")
            continue
        signed_url = _signed_url_from_payload(payload)
        if not signed_url:
            saw_refusal = True
            failures.append(f"{endpoint} -> 平台未返回有效的签名下载地址")
            continue
        try:
            return _download_url(
                session,
                signed_url,
                directory,
                item.filename or item.activity_title,
                progress_callback=progress_callback,
                should_cancel=should_cancel,
                resource_key=_courseware_resource_key(item),
            )
        except PermissionError as exc:
            if index >= len(endpoints) - 1:
                raise
            saw_refusal = True
            failures.append(f"{endpoint} -> {exc}")
    summary = "；".join(failures)
    if not saw_refusal:
        raise RuntimeError(f"签名下载地址读取失败（网络异常：{summary}）")
    raise PermissionError(
        f"平台拒绝下载该课件（已尝试 {len(endpoints)} 条直链：{summary}）"
    )


def _download_url(session, url: str, directory: Path, filename: str, *,
                  progress_callback=None, should_cancel=None, resource_key=None) -> Path:
    _check_download_cancelled(should_cancel)
    with _reserve_download_path(directory, filename or url.rsplit("/", 1)[-1] or "courseware", resource_key=resource_key) as target:
        return _download_to_path(session, url, directory, target,
                                 progress_callback=progress_callback, should_cancel=should_cancel, resource_key=resource_key)


def _download_to_path(session, url: str, directory: Path, target: Path, *,
                      progress_callback=None, should_cancel=None, resource_key=None) -> Path:
    _check_download_cancelled(should_cancel)
    partial = target.with_name(target.name + ".part")
    # 断点续传：.part 已有字节则带 Range 续传（平台实测返回 206 Partial Content）。
    # 服务端忽略 Range 返回 200 时按全量覆盖处理——文件可能已变化，不可盲目追加。
    resume_from = partial.stat().st_size if partial.exists() else 0
    record = _read_resume_metadata(partial) if resource_key is not None else None
    validator = _strong_etag(record.get("etag")) if record and record["resource"] == resource_key else None
    restarting_rejected_range = resource_key is not None and resume_from > 0 and validator is None
    if restarting_rejected_range:
        resume_from = 0
    request_headers = {"User-Agent": headers["User-Agent"]}
    if resource_key is not None:
        request_headers["Accept-Encoding"] = "identity"
    if resume_from > 0:
        request_headers["Range"] = f"bytes={resume_from}-"
        if validator is not None:
            request_headers["If-Range"] = validator
    response = session.get(
        url,
        headers=request_headers,
        timeout=DOWNLOAD_TIMEOUT,
        stream=True,
    )
    try:
        if resume_from > 0 and (response.status_code == 416 or (
            resource_key is not None and response.status_code == 206
            and _strong_etag(response.headers.get("ETag")) != validator
        )):
            # 旧断点可能已超过远端文件末尾。只重试一次完整 GET，避免永久
            # 复用同一失效 Range；响应通过校验前保留旧 .part。
            rejected_response = response
            response = None
            rejected_response.close()
            resume_from = 0
            restarting_rejected_range = True
            request_headers.pop("Range", None)
            request_headers.pop("If-Range", None)
            _check_download_cancelled(should_cancel)
            response = session.get(
                url,
                headers=request_headers,
                timeout=DOWNLOAD_TIMEOUT,
                stream=True,
            )
        if response.status_code == 401:
            # 401 = 会话确定失效：类型化上抛引导重新登录（与 Android CoursewareClient
            # downloadUrl 的 401/403 分流对齐；PermissionError 会被上层当普通失败，
            # 用户得不到"请重新登录"的指引）
            raise SessionExpiredError("登录已过期，请重新登录后再试")
        if response.status_code == 403:
            # 403 = 平台拒绝（版权保护/防盗链/无权限），不是会话过期：
            # 不应触发续登风暴（A11 语义，与 Android 端一致）
            raise PermissionError("平台拒绝下载该课件")
        response.raise_for_status()
        # 会话过期时签名地址会 302 跳身份域/登录页：流式响应不读 body 探测，
        # 仅按最终 URL 与跳转事实判定（与 _get_json 同语义）
        if response_session_expired(response, peek_body=False):
            raise SessionExpiredError("登录已过期，请重新登录后再试")
        if response.status_code not in (200, 206):
            # raise_for_status 不会拒绝 202/204/304 等无文件响应；它们不能
            # 截断既有断点或被提升为完整下载。空的 200 文件仍然合法。
            raise RuntimeError(f"下载未返回文件内容（HTTP {response.status_code}），已保留断点续传记录")
        content_type = (response.headers.get("Content-Type") or "").lower()
        if "text/html" in content_type:
            raise RuntimeError("下载返回了登录页面，请重新登录后再试")
        # 对齐 Android FileDownloadTransport 非文件载荷判别：JSON（错误响应）/
        # xhtml 同样不是文件载荷——否则错误体写入 .part，下次以污染长度作
        # Range 起点续传出损坏文件
        if "application/json" in content_type or "application/xhtml" in content_type:
            raise RuntimeError("下载返回了非文件内容，请稍后再试")
        content_encoding = (response.headers.get("Content-Encoding") or "").lower()
        compressed = any(value.strip() in {"gzip", "x-gzip", "deflate", "br", "zstd"}
                         for value in content_encoding.split(","))
        received_bytes = 0

        def report_progress(chunk_size=0):
            nonlocal received_bytes
            _check_download_cancelled(should_cancel)
            received_bytes += chunk_size
            if progress_callback is not None:
                progress_callback(resume_from + received_bytes, progress_total)
        # requests 会自动解压；压缩 206 无法按 Content-Range 安全拼接。
        # 压缩 200 可写入，但 Content-Length 不再对应解压后的字节数。
        if response.status_code == 206:
            content_range = _parse_content_range(response.headers.get("Content-Range"))
            if content_range is None or content_range[0] != resume_from:
                raise RuntimeError("下载范围无效，已保留断点续传记录")
            range_start, range_end, range_total = content_range
            if range_end <= range_start or range_end > range_total or range_end != range_total:
                raise RuntimeError("下载范围未覆盖文件末尾，已保留断点续传记录")
            if compressed:
                raise RuntimeError("压缩的断点续传响应无法安全拼接")

            progress_total = range_total
            report_progress()

            # 先校验临时片段，避免错误范围或短流污染既有 .part。
            chunk_path: Path | None = None
            try:
                with tempfile.NamedTemporaryFile(
                    mode="wb", dir=directory, prefix=".xmu-download-", suffix=".chunk", delete=False,
                ) as chunk_file:
                    chunk_path = Path(chunk_file.name)
                    for chunk in response.iter_content(chunk_size=1024 * 256):
                        _check_download_cancelled(should_cancel)
                        if chunk:
                            chunk_file.write(chunk)
                            report_progress(len(chunk))
                received = chunk_path.stat().st_size
                expected_chunk = range_end - range_start
                expected_length = str(response.headers.get("Content-Length") or "")
                if received != expected_chunk or (expected_length.isdigit() and int(expected_length) != expected_chunk):
                    raise RuntimeError(
                        f"下载不完整（收到 {received}/{expected_chunk} 字节），已保留断点续传记录"
                    )
                if resource_key is not None and resume_from == 0:
                    _write_resume_metadata(partial, resource_key, _strong_etag(response.headers.get("ETag")))
                with partial.open("ab" if resume_from > 0 else "wb") as file, chunk_path.open("rb") as chunk_file:
                    for chunk in iter(lambda: chunk_file.read(1024 * 256), b""):
                        _check_download_cancelled(should_cancel)
                        file.write(chunk)
            finally:
                if chunk_path is not None:
                    chunk_path.unlink(missing_ok=True)
        else:
            # 200 是全量响应，压缩体跳过 Content-Length 校验。
            replacing_existing = restarting_rejected_range or (resource_key is not None and partial.exists() and partial.stat().st_size > 0)
            resume_from = 0
            length = str(response.headers.get("Content-Length") or "")
            progress_total = int(length) if not compressed and length.isdigit() else None
            report_progress()
            full_path = partial
            try:
                if replacing_existing:
                    # 失效断点恢复完成前保留原文件；短流/断网不应破坏它。
                    with tempfile.NamedTemporaryFile(
                        dir=directory, prefix=".xmu-download-", suffix=".chunk", delete=False,
                    ) as full_file:
                        full_path = Path(full_file.name)
                if resource_key is not None and full_path == partial:
                    _write_resume_metadata(partial, resource_key, None if compressed else _strong_etag(response.headers.get("ETag")))
                with full_path.open("wb") as file:
                    for chunk in response.iter_content(chunk_size=1024 * 256):
                        _check_download_cancelled(should_cancel)
                        if chunk:
                            file.write(chunk)
                            report_progress(len(chunk))
                expected_total = str(response.headers.get("Content-Length") or "")
                if not compressed and expected_total.isdigit():
                    received = full_path.stat().st_size
                    if received != int(expected_total):
                        raise RuntimeError(
                            f"下载不完整（收到 {received}/{expected_total} 字节），已保留断点续传记录"
                        )
                if full_path != partial:
                    # 先撤销旧版本续传资格，再提升新字节；任何一步失败都不能
                    # 留下“旧 validator + 新内容”的可拼接组合。
                    if resource_key is not None:
                        _write_resume_metadata(partial, resource_key, None)
                    os.replace(full_path, partial)
                    if resource_key is not None:
                        _write_resume_metadata(partial, resource_key, None if compressed else _strong_etag(response.headers.get("ETag")))
            finally:
                if full_path != partial:
                    full_path.unlink(missing_ok=True)
        _check_download_cancelled(should_cancel)
        os.replace(partial, target)
        if resource_key is not None:
            try:
                _resume_metadata_path(partial).unlink(missing_ok=True)
            except OSError:
                pass  # 成品已完整落盘；残留元数据不影响后续资源身份判断。
        return target
    finally:
        if response is not None:
            response.close()
        # 失败时刻意保留 .part：已下载的字节是断点续传的依据。
        # 所有失败分支都在写文件之前抛出（流式探测不消费 body），
        # 或写入了合法的前缀字节，保留均安全；成功路径已 os.replace 不存在。


def _parse_content_range(value: str | None) -> tuple[int, int, int] | None:
    match = re.fullmatch(r"bytes\s+(\d+)-(\d+)/(\d+)", str(value or "").strip(), re.IGNORECASE)
    if not match:
        return None
    start, end, total = (int(part) for part in match.groups())
    return (start, end + 1, total) if end >= start and total > end else None
