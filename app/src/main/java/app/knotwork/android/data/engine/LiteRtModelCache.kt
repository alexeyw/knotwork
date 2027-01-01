package app.knotwork.android.data.engine

import android.content.Context
import app.knotwork.android.di.IoDispatcher
import app.knotwork.android.domain.constants.ModelDiscoveryConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * The files LiteRT-LM caches for the models it loads: weights repacked for the CPU, and
 * programs and weights compiled for the GPU.
 *
 * They hold nothing of the user's, and a missing one costs a slower load. But a CPU cache is as
 * large as the model — 721 MB for LFM2.5 1.2B, 788 MB for Gemma 4 E2B on a Galaxy S25 Ultra —
 * and LiteRT-LM removes an old one only while it loads a model of the same name. So the app
 * deletes what belonged to a model that was deleted or replaced ([deleteFor]), and once a day
 * whatever has no model left ([sweepOrphans]).
 *
 * A cached file is named after the model's file: `<model file><_ or .><the rest>`, where the
 * rest never contains the model extension. The name up to the last extension is therefore the
 * model the file belongs to, also when one model's name begins with another's.
 *
 * @property context Application context, used to locate the cache and the model directories.
 * @property ioDispatcher Dispatcher for the directory walks and the deletions.
 */
class LiteRtModelCache @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** Where LiteRT-LM is told to keep its files: the root of the app's cache directory. */
    val directory: File get() = context.cacheDir

    /**
     * Deletes every file cached for the model at [modelPath], whichever version of the file it
     * was made from. A file the engine still has open keeps its space until the engine closes it.
     *
     * @param modelPath Path of the model's file; only its name matters, the file may be gone.
     * @return How many files were deleted.
     */
    suspend fun deleteFor(modelPath: String): Int = withContext(ioDispatcher) {
        val modelFileName = File(modelPath).name
        cachedFiles().count { modelFileNameOf(it) == modelFileName && it.delete() }
    }

    /**
     * Deletes the files cached for models whose file is no longer in the models directory: left
     * by a version of the app that did not delete them, or by a deletion that was interrupted.
     *
     * Does nothing when the models directory cannot be read — that does not mean the models
     * are gone.
     *
     * @return How many files were deleted.
     */
    suspend fun sweepOrphans(): Int = withContext(ioDispatcher) {
        // The cache first: a model installed and loaded in between is then not taken for a deleted one.
        val cached = cachedFiles()
        val onDisk = context.getExternalFilesDir(null)?.list()?.toSet() ?: return@withContext 0
        cached.count { modelFileNameOf(it) !in onDisk && it.delete() }
    }

    /** The files in [directory] that LiteRT-LM cached for a model. */
    private fun cachedFiles(): List<File> =
        directory.listFiles().orEmpty().filter { it.isFile && modelFileNameOf(it) != null }

    /** The name of the model file [cached] was made from, or `null` when it is no cached file. */
    private fun modelFileNameOf(cached: File): String? {
        val extension = ModelDiscoveryConstants.LITERTLM_EXTENSION
        val end = cached.name.lastIndexOf(extension, ignoreCase = true) + extension.length
        val belongsToModel = end >= extension.length && cached.name.getOrNull(end) in SEPARATORS
        return if (belongsToModel) cached.name.take(end) else null
    }

    private companion object {
        /** What LiteRT-LM puts between the model's file name and the rest of the cached file's name. */
        val SEPARATORS = setOf('_', '.')
    }
}
