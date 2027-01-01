package app.knotwork.android.buildtools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ClassFileVersionTest {

    @Test
    fun `given a class for a newer Java when lowered then only its version changes`() {
        val source = classFile(major = 69)

        val (count, entries) = lower("a/New.class" to source)

        assertEquals(1, count)
        assertArrayEquals(classFile(major = 65), entries.getValue("a/New.class"))
    }

    @Test
    fun `given classes the JVM already loads when lowered then they are copied as they are`() {
        val same = classFile(major = 65)
        val older = classFile(major = 61)

        val (count, entries) = lower("Same.class" to same, "Older.class" to older)

        assertEquals(0, count)
        assertArrayEquals(same, entries.getValue("Same.class"))
        assertArrayEquals(older, entries.getValue("Older.class"))
    }

    @Test
    fun `given a mixed jar when lowered then every entry stays, in order, and only newer classes count`() {
        val resource = classFile(major = 69)

        val (count, entries) = lower(
            "META-INF/library.kotlin_module" to resource,
            "New.class" to classFile(major = 69),
            "Old.class" to classFile(major = 61),
        )

        assertEquals(1, count)
        assertEquals(listOf("META-INF/library.kotlin_module", "New.class", "Old.class"), entries.keys.toList())
        assertArrayEquals(resource, entries.getValue("META-INF/library.kotlin_module"))
    }

    @Test
    fun `given the same jar twice when lowered then the outputs are identical`() {
        val jar = jarOf("New.class" to classFile(major = 69))

        val outputs = List(2) {
            ByteArrayOutputStream().also { ClassFileVersion.lowerJar(ByteArrayInputStream(jar), 21, it) }.toByteArray()
        }

        assertArrayEquals(outputs[0], outputs[1])
    }

    @Test
    fun `given a class compiled with preview features when lowered then it is refused`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            lower("Preview.class" to classFile(major = 69, minor = 0xFFFF))
        }

        assertEquals(
            "Preview.class was compiled with preview features and loads only on the JDK that compiled it.",
            error.message,
        )
    }

    @Test
    fun `given an entry that only looks like a class when lowered then it is refused`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            lower("Fake.class" to "not a class file".toByteArray())
        }

        assertEquals("Fake.class is not a class file.", error.message)
    }

    /** Lowers a jar of [entries] to Java 21; returns the count and the entries of the result. */
    private fun lower(vararg entries: Pair<String, ByteArray>): Pair<Int, Map<String, ByteArray>> {
        val output = ByteArrayOutputStream()
        val count = ClassFileVersion.lowerJar(ByteArrayInputStream(jarOf(*entries)), 21, output)
        val result = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { result[it.name] = zip.readBytes() }
        }
        return count to result
    }

    private fun jarOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    /** A class file's header with the given version, and a body the rewriting must not touch. */
    private fun classFile(major: Int, minor: Int = 0): ByteArray =
        byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()) +
            byteArrayOf((minor shr 8).toByte(), minor.toByte(), (major shr 8).toByte(), major.toByte()) +
            byteArrayOf(0, 69, 0, 69)
}
