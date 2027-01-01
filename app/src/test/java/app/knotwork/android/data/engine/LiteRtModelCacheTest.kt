package app.knotwork.android.data.engine

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Covers which cached files belong to which model: a deletion that takes too little leaves
 * hundreds of megabytes behind, one that takes too much makes another model rebuild its cache.
 *
 * The file names are the ones LiteRT-LM 0.21.0 wrote on a Galaxy S25 Ultra, plus the shorter
 * ones of LiteRT-LM 0.8 and 0.9.
 */
class LiteRtModelCacheTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var cacheDir: File
    private lateinit var modelsDir: File
    private lateinit var cache: LiteRtModelCache

    @Before
    fun setUp() {
        cacheDir = folder.newFolder("cache")
        modelsDir = folder.newFolder("models")
        context = mockk()
        every { context.cacheDir } returns cacheDir
        every { context.getExternalFilesDir(null) } returns modelsDir
        cache = LiteRtModelCache(context, Dispatchers.Unconfined)
    }

    @Test
    fun `given two cached models when one is forgotten then every file of it goes and nothing else does`() = runTest {
        val gemma = cached(
            "gemma.litertlm_1798150256_2481831936.xnnpack_cache",
            "gemma.litertlm_1798150256_2481831936.streaming_audio_encoder.xnnpack_cache",
            "gemma.litertlm_1798150256_2481831936_mldrift_program_cache.bin",
            "gemma.litertlm_1798150256_2481831936_mldrift_weight_cache.bin",
            "gemma.litertlm_1791970316_2588147712.vision_adapter.xnnpack_cache",
            "gemma.litertlm.xnnpack_cache",
            "gemma.litertlm_mldrift_program_cache.bin",
        )
        val others = cached("LFM2.5-1.2B.litertlm_1798150256_736000000.xnnpack_cache", "unrelated.bin")

        val deleted = cache.deleteFor("/models/gemma.litertlm")

        assertEquals(gemma.size, deleted)
        assertEquals(others, cachedNames())
    }

    @Test
    fun `given a name that starts with another model's name when that model is forgotten then its files stay`() =
        runTest {
            cached("model.litertlm_1_2.xnnpack_cache")
            // `model.litertlm/q8.litertlm` in a repository is `model.litertlm_q8.litertlm` on disk.
            val others = cached(
                "model.litertlm_q8.litertlm_3_4.xnnpack_cache",
                "model.litertlm.old.litertlm_mldrift_weight_cache.bin",
                "q4_model.litertlm_5_6.xnnpack_cache",
            )

            assertEquals(1, cache.deleteFor("/models/model.litertlm"))
            assertEquals(others, cachedNames())
        }

    @Test
    fun `given files the app keeps in its cache when a model is forgotten then they are not its cache`() = runTest {
        // A shared copy of a model, and a directory that happens to carry the name.
        val file = cached("gemma.litertlm")
        File(cacheDir, "gemma.litertlm_shared").mkdir()

        assertEquals(0, cache.deleteFor("/models/gemma.litertlm"))
        assertEquals(file + "gemma.litertlm_shared", cachedNames())
    }

    @Test
    fun `given caches of deleted models when swept then only those of installed models stay`() = runTest {
        installed("gemma.litertlm")
        // A download that never finished is not an installed model.
        installed("LFM2.5-1.2B.litertlm.cafe.part")
        val kept = cached("gemma.litertlm_1_2.xnnpack_cache", "gemma.litertlm_mldrift_program_cache.bin", "other.bin")
        cached("LFM2.5-1.2B.litertlm_3_4.xnnpack_cache", "gemma.litertlm_q8.litertlm_5_6.xnnpack_cache")

        assertEquals(2, cache.sweepOrphans())
        assertEquals(kept, cachedNames())
    }

    @Test
    fun `given the last model was deleted when swept then its cache goes`() = runTest {
        cached("gemma.litertlm_1_2.xnnpack_cache")

        assertEquals(1, cache.sweepOrphans())
        assertEquals(emptySet<String>(), cachedNames())
    }

    @Test
    fun `given the models directory is unavailable when swept then nothing is deleted`() = runTest {
        val kept = cached("gemma.litertlm_1_2.xnnpack_cache")

        every { context.getExternalFilesDir(null) } returns null
        assertEquals(0, cache.sweepOrphans())
        every { context.getExternalFilesDir(null) } returns File(folder.root, "unmounted")
        assertEquals(0, cache.sweepOrphans())

        // Nothing says these models are gone: the directory just cannot be read now.
        assertEquals(kept, cachedNames())
    }

    @Test
    fun `given no cache directory when asked then there is nothing to delete`() = runTest {
        cacheDir.delete()

        assertEquals(0, cache.deleteFor("/models/gemma.litertlm"))
        assertEquals(0, cache.sweepOrphans())
    }

    /** Creates empty files called [names] in the cache directory and returns their names. */
    private fun cached(vararg names: String): Set<String> = names.onEach { File(cacheDir, it).writeText("") }.toSet()

    /** Creates an empty file called [name] in the models directory. */
    private fun installed(name: String) = File(modelsDir, name).writeText("")

    private fun cachedNames(): Set<String> = cacheDir.list().orEmpty().toSet()
}
