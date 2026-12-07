package com.xmu.assistant

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [CoursewareMediaStoreRegressionTest.ExactResolverShadow::class])
class CoursewareMediaStoreRegressionTest {
    @Implements(ContentResolver::class)
    class ExactResolverShadow : ShadowContentResolver() {
        @Implementation
        public override fun openOutputStream(uri: Uri): OutputStream? = super.openOutputStream(uri, "w")
    }

    private class DownloadsProvider(private val output: File) : ContentProvider() {
        var insertFailure: RuntimeException? = null
        var returnNull = false
        var openFailure = false
        var publishFailure = false
        val inserted = mutableListOf<ContentValues>()
        val published = mutableListOf<ContentValues>()
        val deleted = mutableListOf<Uri>()
        var opened = 0
        val downloadUri: Uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "88")

        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/pdf"
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            inserted += ContentValues(values)
            insertFailure?.let { throw it }
            return if (returnNull) null else downloadUri
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            published += ContentValues(values)
            if (publishFailure) throw SecurityException("fixture publish denied")
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleted += uri
            output.delete()
            return 1
        }
    }

    private class Fixture {
        val context: Context = RuntimeEnvironment.getApplication()
        val sourceFile = File.createTempFile("courseware-src-", ".pdf", context.cacheDir).apply {
            writeText("%PDF-courseware")
        }
        val output = File.createTempFile("courseware-media-", ".pdf", context.cacheDir)
        val provider = DownloadsProvider(output).also {
            it.attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
            ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, it)
            shadowOf(context.contentResolver).registerOutputStreamSupplier(it.downloadUri) {
                it.opened += 1
                if (it.openFailure) throw FileNotFoundException("fixture storage unavailable")
                FileOutputStream(output)
            }
        }

        fun publish(): Uri? = publishCoursewareToMediaStoreDownloads(context, sourceFile, "数据结构与算法")
    }

    @Test
    fun `successful publish writes bytes stays pending until update and sets course subfolder`() {
        val fixture = Fixture()
        val uri = fixture.publish()
        assertEquals(fixture.provider.downloadUri, uri)
        assertEquals("%PDF-courseware", fixture.output.readText())
        val insertValues = fixture.provider.inserted.single()
        assertEquals(1, insertValues.getAsInteger(MediaStore.Downloads.IS_PENDING))
        assertEquals("Download/xmu助手课件/数据结构与算法", insertValues.getAsString(MediaStore.Downloads.RELATIVE_PATH))
        assertEquals("application/pdf", insertValues.getAsString(MediaStore.Downloads.MIME_TYPE))
        assertEquals(0, fixture.provider.published.single().getAsInteger(MediaStore.Downloads.IS_PENDING))
        assertTrue(fixture.provider.deleted.isEmpty())
    }

    @Test
    fun `insert failure returns null cleanly without throwing`() {
        val fixture = Fixture()
        fixture.provider.insertFailure = SecurityException("denied")
        assertNull(fixture.publish())
        assertEquals(0, fixture.provider.opened)
        assertTrue(fixture.provider.deleted.isEmpty())
    }

    @Test
    fun `open or publish failure cleans up pending media entry`() {
        val openFail = Fixture().apply { provider.openFailure = true }
        assertNull(openFail.publish())
        assertEquals(listOf(openFail.provider.downloadUri), openFail.provider.deleted)

        val publishFail = Fixture().apply { provider.publishFailure = true }
        assertNull(publishFail.publish())
        assertEquals(listOf(publishFail.provider.downloadUri), publishFail.provider.deleted)
        assertFalse(publishFail.output.exists())

        val nullInsert = Fixture().apply { provider.returnNull = true }
        assertNull(nullInsert.publish())
        assertNotNull(nullInsert.provider.inserted.single())
    }
}
