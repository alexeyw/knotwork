package app.knotwork.android.data.services

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.knotwork.android.data.engine.LiteRtModelCache
import app.knotwork.android.domain.services.TransientCacheSweeper
import app.knotwork.android.domain.usecases.CleanupOrphanAttachmentsUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Background worker that runs the daily file-maintenance pass: orphaned
 * attachments first, then the transient handoff directories in the cache, then
 * what the on-device runtime cached for models that are no longer installed.
 *
 * Scheduled by [AttachmentOrphanCleanupScheduler] as a daily periodic job in
 * the same charging + idle maintenance window as [RunRetentionWorker]. Like the
 * other maintenance workers it is deliberately thin: the policies live in
 * [CleanupOrphanAttachmentsUseCase], [TransientCacheSweeper] and [LiteRtModelCache],
 * and this only translates the outcome into a WorkManager result. The class keeps its name
 * because WorkManager persists it with the enqueued periodic work.
 *
 * No agent-busy gate is needed: the first pass only deletes files no message
 * references, the second only entries older than the transient retention, and
 * the third only files of models that are gone, so none can race a live
 * attachment, capture, share or model.
 *
 * @property cleanupOrphanAttachmentsUseCase The orphan-attachment pass.
 * @property transientCacheSweeper The transient-cache pass (camera captures,
 *   share copies, journal exports, voice clips).
 * @property modelCache The runtime-cache pass (files cached for deleted models).
 */
@HiltWorker
class AttachmentOrphanCleanupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val cleanupOrphanAttachmentsUseCase: CleanupOrphanAttachmentsUseCase,
    private val transientCacheSweeper: TransientCacheSweeper,
    private val modelCache: LiteRtModelCache,
) : CoroutineWorker(context, workerParams) {

    /**
     * Runs the orphan-cleanup pass, the transient-cache sweep and the
     * runtime-cache sweep. They are independent — only the first reads the
     * database — so a failing pass does not skip the next.
     *
     * @return [Result.success] when every pass completes; [Result.retry] when
     *   any throws unexpectedly, so WorkManager re-attempts the job under the
     *   same constraints.
     */
    override suspend fun doWork(): Result {
        val orphansCleaned = try {
            val deleted = cleanupOrphanAttachmentsUseCase()
            Timber.tag(TAG).d("Attachment orphan cleanup finished: %d file(s) deleted", deleted)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Attachment orphan cleanup pass failed")
            false
        }
        val cacheSwept = try {
            val swept = transientCacheSweeper.sweepExpired()
            Timber.tag(TAG).d("Transient cache sweep finished: %d entr(ies) removed", swept)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the type: a filesystem exception's message can quote a cache path.
            Timber.tag(TAG).e("Transient cache sweep failed (%s)", e.javaClass.simpleName)
            false
        }
        val modelCacheSwept = try {
            val deleted = modelCache.sweepOrphans()
            Timber.tag(TAG).d("Runtime cache of deleted models: %d file(s) deleted", deleted)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the type, as above.
            Timber.tag(TAG).e("Runtime cache sweep failed (%s)", e.javaClass.simpleName)
            false
        }
        return if (orphansCleaned && cacheSwept && modelCacheSwept) Result.success() else Result.retry()
    }

    companion object {
        private const val TAG = "AttachmentCleanup"

        /** Unique work name for the daily periodic orphan-cleanup job. */
        const val UNIQUE_PERIODIC_NAME = "attachment-orphan-cleanup-periodic"
    }
}
