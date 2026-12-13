package org.openedx.course.data.storage

import org.junit.Assert.assertEquals
import org.junit.Test
import org.openedx.core.data.model.SharedArchive

class CourseConverterTest {

    private val converter = CourseConverter()

    @Test
    fun `shared archives and a block's recorded ids survive the cache`() {
        val archives = listOf(SharedArchive("a87e", "https://example.com/shared_archives/a87e", 3))

        assertEquals(archives, converter.toSharedArchives(converter.fromSharedArchives(archives)))
        assertEquals(listOf("a87e"), converter.toListOfString(converter.fromListOfString(listOf("a87e"))))
    }
}
