package app.knotwork.android.buildtools

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.VerificationException
import java.util.zip.ZipFile

/**
 * Writes a copy of an AAR's classes that the JVM running the unit tests can
 * load, for a library compiled for a newer Java than that JVM. The rewriting is
 * [ClassFileVersion]'s. The app is built from the untouched library.
 *
 * It fails once no class needs lowering: the library was released for an older
 * Java, or the build moved to a newer JDK, and the workaround has to go.
 *
 * @property aar The library, a single AAR.
 * @property javaVersion The Java version of the JVM that runs the tests, e.g. `21`.
 * @property loweredJar The AAR's `classes.jar` with the lowered classes.
 */
@CacheableTask
abstract class LowerClassFileVersionTask : DefaultTask() {

    @get:Classpath
    abstract val aar: ConfigurableFileCollection

    @get:Input
    abstract val javaVersion: Property<Int>

    @get:OutputFile
    abstract val loweredJar: RegularFileProperty

    /** Rewrites the AAR's classes into [loweredJar]. */
    @TaskAction
    fun lower() {
        val library = aar.singleFile
        val lowered = ZipFile(library).use { zip ->
            val classes = zip.getEntry(CLASSES_JAR)
                ?: throw VerificationException("${library.name} holds no $CLASSES_JAR.")
            zip.getInputStream(classes).use { input ->
                loweredJar.get().asFile.outputStream().use { output ->
                    ClassFileVersion.lowerJar(input, javaVersion.get(), output)
                }
            }
        }
        if (lowered == 0) {
            throw VerificationException(
                "Every class of ${library.name} already loads on Java ${javaVersion.get()}. " +
                    "Remove `$name` and the test classpath entry it feeds.",
            )
        }
        logger.info("Lowered {} classes of {} to Java {}.", lowered, library.name, javaVersion.get())
    }

    private companion object {
        const val CLASSES_JAR = "classes.jar"
    }
}
