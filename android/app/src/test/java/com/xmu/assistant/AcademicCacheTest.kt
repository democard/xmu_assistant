package com.xmu.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AcademicCacheTest {
    @Test
    fun `academic cache round trip preserves every course and courseware field`() {
        val snapshot = AcademicCacheSnapshot(
            courses = listOf(
                CourseSummary(id = "course-1", title = "fixture-one", term = "2025-1"),
                CourseSummary(id = "course-2", title = "fixture-two", term = "2025-2"),
            ),
            coursesUpdatedAtMillis = 101L,
            coursewareByCourse = mapOf(
                "course-1" to listOf(
                    CoursewareUiItem(
                        id = "item-1",
                        courseId = "course-1",
                        activityId = "activity-1",
                        title = "fixture-item",
                        filename = "fixture.pdf",
                        type = "file",
                        moduleName = "module-one",
                        referenceId = "reference-one",
                        sourceUrl = "https://fixture.invalid/file.pdf",
                        downloadStatus = COURSEWARE_STATUS_SUCCESS,
                        failureReason = "fixture-reason",
                    ),
                ),
                "course-2" to emptyList(),
            ),
            coursewareUpdatedAtMillis = mapOf("course-1" to 202L, "course-2" to 303L),
        )

        val decoded = academicCacheFromJson(academicCacheToJson(snapshot))

        assertEquals(snapshot, decoded)
    }

    @Test
    fun `academic cache preserves uploadId resourceId savedPath savedUri and normalizes downloading`() {
        val snapshot = AcademicCacheSnapshot(
            coursewareByCourse = mapOf(
                "course-1" to listOf(
                    CoursewareUiItem(
                        id = "item-1",
                        courseId = "course-1",
                        activityId = "act-1",
                        title = "讲义",
                        filename = "slides.pdf",
                        type = "资料",
                        referenceId = "ref-1",
                        resourceId = "up-1",
                        uploadId = "up-1",
                        savedPath = "/data/user/0/slides.pdf",
                        savedUri = "content://media/external/downloads/42",
                        downloadStatus = COURSEWARE_STATUS_DOWNLOADING,
                    ),
                ),
            ),
            coursewareUpdatedAtMillis = mapOf("course-1" to 999L),
        )

        val decoded = academicCacheFromJson(academicCacheToJson(snapshot))
        val item = decoded.coursewareByCourse.getValue("course-1").single()

        assertEquals("up-1", item.uploadId)
        assertEquals("up-1", item.resourceId)
        assertEquals("/data/user/0/slides.pdf", item.savedPath)
        assertEquals("content://media/external/downloads/42", item.savedUri)
        assertEquals(COURSEWARE_STATUS_AVAILABLE, item.downloadStatus)
    }

    @Test
    fun `malformed academic cache becomes an empty snapshot`() {
        assertEquals(AcademicCacheSnapshot(), academicCacheFromJson("{not-json"))
        assertEquals(AcademicCacheSnapshot(), academicCacheFromJson(""))
    }

    @Test
    fun `courseware from another course invalidates the course cache and timestamp`() {
        val decoded = academicCacheFromJson(
            """
            {
              "coursewareByCourse": {
                "course-1": [
                  {
                    "id": "wrong-course-item",
                    "courseId": "course-2",
                    "activityId": "activity-1",
                    "title": "fixture-item",
                    "filename": "fixture.pdf",
                    "type": "file"
                  }
                ],
                "course-2": []
              },
              "coursewareUpdatedAtMillis": {
                "course-1": 101,
                "course-2": 202
              }
            }
            """.trimIndent(),
        )

        assertFalse(decoded.coursewareByCourse.containsKey("course-1"))
        assertFalse(decoded.coursewareUpdatedAtMillis.containsKey("course-1"))
        assertTrue(decoded.coursewareByCourse.containsKey("course-2"))
        assertEquals(emptyList<CoursewareUiItem>(), decoded.coursewareByCourse.getValue("course-2"))
        assertEquals(202L, decoded.coursewareUpdatedAtMillis.getValue("course-2"))
    }

    @Test
    fun `courseware without a course id invalidates the course cache and timestamp`() {
        val decoded = academicCacheFromJson(
            """
            {
              "coursewareByCourse": {
                "course-1": [
                  {
                    "id": "unattributed-item",
                    "courseId": "",
                    "activityId": "activity-1",
                    "title": "fixture-item",
                    "filename": "fixture.pdf",
                    "type": "file"
                  }
                ]
              },
              "coursewareUpdatedAtMillis": {
                "course-1": 101
              }
            }
            """.trimIndent(),
        )

        assertFalse(decoded.coursewareByCourse.containsKey("course-1"))
        assertFalse(decoded.coursewareUpdatedAtMillis.containsKey("course-1"))
    }

    @Test
    fun `illegal entry invalidates its entire course cache and timestamp`() {
        val decoded = academicCacheFromJson(
            """
            {
              "coursewareByCourse": {
                "course-1": [
                  {
                    "id": "valid-item",
                    "courseId": "course-1",
                    "activityId": "activity-1",
                    "title": "fixture-item",
                    "filename": "fixture.pdf",
                    "type": "file"
                  },
                  "not-an-object"
                ],
                "course-2": []
              },
              "coursewareUpdatedAtMillis": {
                "course-1": 101,
                "course-2": 202
              }
            }
            """.trimIndent(),
        )

        assertFalse(decoded.coursewareByCourse.containsKey("course-1"))
        assertFalse(decoded.coursewareUpdatedAtMillis.containsKey("course-1"))
        assertTrue(decoded.coursewareByCourse.containsKey("course-2"))
        assertEquals(202L, decoded.coursewareUpdatedAtMillis.getValue("course-2"))
    }

    @Test
    fun `cache updates copy state and leave old snapshot unchanged`() {
        val original = AcademicCacheSnapshot(
            courses = listOf(CourseSummary("old", "old-title")),
            coursesUpdatedAtMillis = 1L,
        )
        val newCourses = listOf(CourseSummary("new", "new-title", "2026-1"))
        val item = CoursewareUiItem(
            id = "item",
            courseId = "new",
            activityId = "activity",
            title = "title",
            filename = "file.pdf",
            type = "file",
        )

        val withCourses = original.withCourses(newCourses, 2L)
        val withCourseware = withCourses.withCourseware("new", listOf(item), 3L)

        assertNotSame(original, withCourses)
        assertEquals(listOf("old"), original.courses.map { it.id })
        assertTrue(original.coursewareByCourse.isEmpty())
        assertEquals(newCourses, withCourseware.courses)
        assertEquals(listOf(item), withCourseware.coursewareByCourse.getValue("new"))
        assertEquals(3L, withCourseware.coursewareUpdatedAtMillis.getValue("new"))
    }

    @Test
    fun `older async snapshot cannot overwrite the latest revision`() {
        val gate = LatestSnapshotWriteGate()
        val first = gate.nextRevision()
        val latest = gate.nextRevision()
        var persisted = ""

        assertTrue(gate.persistIfLatest(latest) { persisted = "latest" })
        assertFalse(gate.persistIfLatest(first) { persisted = "stale" })

        assertEquals("latest", persisted)
    }

    @Test
    fun `writes are serialized and a later revision wins after an in-flight write`() {
        val gate = LatestSnapshotWriteGate()
        val first = gate.nextRevision()
        val firstStarted = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val writes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val firstWrite = executor.submit<Boolean> {
                gate.persistIfLatest(first) {
                    firstStarted.countDown()
                    check(releaseFirst.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    writes += "first"
                }
            }
            assertTrue(firstStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val latest = gate.nextRevision()
            val latestWrite = executor.submit<Boolean> {
                gate.persistIfLatest(latest) { writes += "latest" }
            }
            releaseFirst.countDown()

            assertTrue(firstWrite.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(latestWrite.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("first", "latest"), writes)
        } finally {
            executor.shutdownNow()
        }
    }
}
