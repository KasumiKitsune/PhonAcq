package com.example.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopProjectImagePathsTest {

    @Test
    fun `DesktopAppDatabase getAllProjectImagePaths and getAllProjectImagePathsMap match Android SQLite semantics`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_desktop_img_paths_test").toFile()
        val dbFile = File(tempDir, "test.db")
        val db = AppDatabase.createForTest(dbFile)
        try {
            val repo = ProjectRepository(db)
            val p1 = db.projectDao().insertProject(Project(name = "DesktopImg1"))
            val p2 = db.projectDao().insertProject(Project(name = "DesktopImg2"))
            val p3 = db.projectDao().insertProject(Project(name = "DesktopImgBlankOnly"))

            db.wordDao().insertWords(
                listOf(
                    Word(projectId = p1, text = "天", originalIndex = 0, imagePath = "sky.jpg"),
                    Word(projectId = p1, text = "空", originalIndex = 1, imagePath = "sky.jpg"), // duplicate
                    Word(projectId = p1, text = "云", originalIndex = 2, imagePath = " cloud.png "), // valid untrimmed
                    Word(projectId = p1, text = "风", originalIndex = 3, imagePath = ""),
                    Word(projectId = p1, text = "雨", originalIndex = 4, imagePath = "   "),
                    Word(projectId = p2, text = "山", originalIndex = 0, imagePath = "sky.jpg"),
                    Word(projectId = p2, text = "水", originalIndex = 1, imagePath = "water.webp"),
                    Word(projectId = p3, text = "木", originalIndex = 0, imagePath = ""),
                    Word(projectId = p3, text = "林", originalIndex = 1, imagePath = " \t ")
                )
            )

            // Verify raw DAO projection returns distinct non-empty tuples (including whitespace-only, matching Room SQL)
            val tuples = db.wordDao().getAllProjectImagePaths()
            val expectedTuples = setOf(
                ProjectImagePathTuple(p1, "sky.jpg"),
                ProjectImagePathTuple(p1, " cloud.png "),
                ProjectImagePathTuple(p1, "   "),
                ProjectImagePathTuple(p2, "sky.jpg"),
                ProjectImagePathTuple(p2, "water.webp"),
                ProjectImagePathTuple(p3, " \t ")
            )
            assertEquals(expectedTuples.size, tuples.size)
            assertEquals(expectedTuples, tuples.toSet())

            // Verify repository map filters whitespace-only without trimming valid filenames
            val map = repo.getAllProjectImagePathsMap()
            assertEquals(
                mapOf(
                    p1 to setOf("sky.jpg", " cloud.png "),
                    p2 to setOf("sky.jpg", "water.webp")
                ),
                map
            )
            assertFalse(map.containsKey(p3))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
