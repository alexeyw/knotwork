package app.knotwork.android.buildtools

import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Rewrites the version a compiled class declares, so a JVM older than the one
 * the class was compiled for agrees to load it.
 *
 * A JVM refuses a class by the version in its header alone, before it looks at
 * the code. Lowering that number is therefore enough for a class whose code
 * needs nothing newer than the older JVM has. It proves nothing about that code:
 * a call into a newer JDK class still fails, at the call. That is why the result
 * is meant for a test classpath, where the tests make those calls, and never for
 * the app.
 */
object ClassFileVersion {

    /**
     * Lowers every class in a jar that declares a newer Java than [javaVersion].
     * All other entries, classes included, are copied byte for byte.
     *
     * @param jar The jar to read; not closed here.
     * @param javaVersion The newest Java the result may ask for, e.g. `21`.
     * @param output Receives the rewritten jar; not closed here.
     * @return How many classes were lowered.
     */
    fun lowerJar(jar: InputStream, javaVersion: Int, output: OutputStream): Int {
        var lowered = 0
        val source = ZipInputStream(jar)
        val target = ZipOutputStream(output)
        generateSequence { source.nextEntry }.forEach { entry ->
            val bytes = source.readBytes()
            val result = if (entry.name.endsWith(CLASS_SUFFIX)) lowerClass(entry.name, bytes, javaVersion) else bytes
            if (result !== bytes) lowered++
            // A fixed time keeps the jar a function of its input.
            target.putNextEntry(ZipEntry(entry.name).apply { time = 0L })
            target.write(result)
            target.closeEntry()
        }
        target.finish()
        return lowered
    }

    /**
     * Lowers one class.
     *
     * @param name The entry's name, for the error message.
     * @param bytes The class file.
     * @param javaVersion The newest Java the result may ask for.
     * @return [bytes] itself when the class already loads there, otherwise a copy with a lower version.
     * @throws IllegalArgumentException when [bytes] is not a class file, or was compiled with preview
     *   features, which only the exact JDK that compiled it can load.
     */
    private fun lowerClass(name: String, bytes: ByteArray, javaVersion: Int): ByteArray {
        require(bytes.size > HEADER_SIZE && MAGIC.indices.all { bytes[it] == MAGIC[it] }) {
            "$name is not a class file."
        }
        val newest = javaVersion + MAJOR_VERSION_OF_JAVA_0
        if (unsignedShort(bytes, MAJOR_OFFSET) <= newest) return bytes
        require(unsignedShort(bytes, MINOR_OFFSET) != PREVIEW_MINOR) {
            "$name was compiled with preview features and loads only on the JDK that compiled it."
        }
        return bytes.copyOf().also {
            it[MAJOR_OFFSET] = (newest shr Byte.SIZE_BITS).toByte()
            it[MAJOR_OFFSET + 1] = newest.toByte()
        }
    }

    private fun unsignedShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and BYTE_MASK shl Byte.SIZE_BITS) or (bytes[offset + 1].toInt() and BYTE_MASK)

    private const val CLASS_SUFFIX = ".class"

    /** The four bytes every class file starts with. */
    private val MAGIC = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
    private const val MINOR_OFFSET = 4
    private const val MAJOR_OFFSET = 6
    private const val HEADER_SIZE = 8

    /** Java N compiles to class file version N + 44. */
    private const val MAJOR_VERSION_OF_JAVA_0 = 44

    /** The minor version that marks a class compiled with `--enable-preview`. */
    private const val PREVIEW_MINOR = 0xFFFF
    private const val BYTE_MASK = 0xFF
}
