package app.knotwork.android.domain.repositories

import app.knotwork.android.domain.models.ActiveModelMeta
import app.knotwork.android.domain.models.LocalModel
import app.knotwork.android.domain.models.ModelFileHash
import app.knotwork.android.domain.models.ModelFileStatus
import kotlinx.coroutines.flow.Flow

/**
 * Repository interface for managing downloaded LLM models metadata.
 */
interface LocalModelRepository {
    /**
     * Retrieves all saved models as a Flow.
     *
     * @return Flow containing a list of [LocalModel].
     */
    fun getAllModels(): Flow<List<LocalModel>>

    /**
     * Retrieves the currently active model if one exists.
     *
     * @return The active [LocalModel] or null.
     */
    suspend fun getActiveModel(): LocalModel?

    /**
     * Inserts a new model record.
     *
     * @param model The [LocalModel] to insert.
     * @return The row ID of the newly inserted item.
     */
    suspend fun insertModel(model: LocalModel): Long

    /**
     * Updates an existing model record.
     *
     * @param model The [LocalModel] to update.
     */
    suspend fun updateModel(model: LocalModel)

    /**
     * Deletes a model: its file, its performance history and its record.
     *
     * Whatever the runtime made from the file stays — the caller that deletes a model for
     * the user is [app.knotwork.android.domain.usecases.DeleteModelUseCase].
     *
     * @param id The ID of the model to delete.
     * @return The path the model's file was at, or `null` when no model has this ID.
     */
    suspend fun deleteModelById(id: Long): String?

    /**
     * Sets a specific model as the active one, unsetting any previously active models.
     *
     * @param id The ID of the model to activate.
     */
    suspend fun setActiveModel(id: Long)

    /**
     * Sets the manual vision-capability flag of the model with the given [id].
     * Backs the "this model can read images" toggle on the model screen; the
     * multimodal pre-flight send guard reads the resulting
     * [LocalModel.supportsVision] to decide whether an image message may run
     * against the active model.
     *
     * @param id The ID of the model to update.
     * @param enabled `true` to mark the model vision-capable, `false` otherwise.
     */
    suspend fun setVisionSupport(id: Long, enabled: Boolean)

    /**
     * Sets the manual audio-capability flag of the model with the given [id].
     * Backs the "this model can transcribe audio" toggle on the model screen;
     * the voice-input transcription pre-flight reads the resulting
     * [LocalModel.supportsAudio] to decide whether the active model may
     * transcribe a recorded/picked clip.
     *
     * @param id The ID of the model to update.
     * @param enabled `true` to mark the model audio-capable, `false` otherwise.
     */
    suspend fun setAudioSupport(id: Long, enabled: Boolean)

    /**
     * Live snapshot of the currently active model enriched with on-device
     * metadata (file size, parsed quantization marker, downloaded
     * timestamp). Emits `null` when no model has been activated yet —
     * the Settings → Local model card then renders an empty state with a
     * primary "Browse models" CTA.
     */
    fun observeActiveModelMeta(): Flow<ActiveModelMeta?>

    /**
     * Returns `true` when a model named [fileName] is registered **and its
     * file is on this phone**. A row whose file is gone — a model a restore
     * listed but did not bring, or a file deleted outside the app — is not
     * installed: Discover offers it again, and installing it re-points that
     * row ([app.knotwork.android.domain.usecases.RegisterDownloadedModelUseCase]
     * finds it by name).
     *
     * Matching is performed against [LocalModel.name] — the name the model
     * was downloaded under, a repository path for a file in a sub-folder —
     * case-sensitive; the file is looked for at the row's [LocalModel.path].
     */
    suspend fun isInstalled(fileName: String): Boolean

    /**
     * Returns the [LocalModel] whose on-disk name matches [fileName]
     * exactly, or `null` when no such row exists. Independent of the
     * `isActive` flag — the onboarding flow needs the path of the row
     * the user *picked*, not the row currently selected as active.
     */
    suspend fun findByFileName(fileName: String): LocalModel?

    /**
     * Returns the [LocalModel] whose file is [path], or `null` when no row points
     * at it. A file downloaded from a repository sub-folder is registered under
     * its repository name but stored under a flattened one, so the path is what
     * names the file.
     *
     * @param path Absolute path of the model file.
     */
    suspend fun findByPath(path: String): LocalModel?

    /**
     * Returns the SHA-256 of the model file at [path] — only when the registry
     * holds one and it still describes the file on disk.
     *
     * The hash is computed once and cached (see [ModelFileHash]); this is the
     * read that checks the cached value against the file's current size and
     * modification time, so a file replaced since it was hashed answers `null`
     * rather than a hash of other bytes. A run records what this returns as the
     * identity of the model it ran on.
     *
     * @param path Absolute path of the model file.
     * @return The lowercase hex SHA-256, or `null` when no row names the file,
     *   the file has not been hashed yet, it changed since, it is gone, or the
     *   registry cannot be read — never a failure, since a run asks on its path.
     */
    suspend fun currentFileHash(path: String): String?

    /**
     * Returns the registered models whose file exists and has no current hash:
     * never hashed, or changed on disk since it was. The background hashing pass
     * works through this list.
     *
     * @return The models still to hash; empty when every file is covered.
     */
    suspend fun modelsNeedingFileHash(): List<LocalModel>

    /**
     * Where the model file at [path] stands: missing, present without a current
     * checksum, or present with one. Unlike [currentFileHash], which a run reads
     * and which folds every "not known" into `null`, this keeps the three apart —
     * a check of a past run names a different reason for each.
     *
     * @param path Absolute path of the model file.
     * @return The file's status.
     */
    suspend fun fileStatus(path: String): ModelFileStatus

    /**
     * Stores the hash of the model with the given [id]. A targeted write: it
     * leaves every other column of the row as it is.
     *
     * @param id The ID of the model the file belongs to.
     * @param hash The file's SHA-256 with the stamp it was computed from.
     */
    suspend fun recordFileHash(id: Long, hash: ModelFileHash)
}
