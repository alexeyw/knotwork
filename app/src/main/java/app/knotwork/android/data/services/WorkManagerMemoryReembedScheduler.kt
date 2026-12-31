package app.knotwork.android.data.services

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.knotwork.android.domain.backup.BackupRestorer
import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import app.knotwork.android.domain.services.MemoryReembedScheduler
import app.knotwork.android.domain.usecases.FlagOutdatedEmbeddingsUseCase
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WorkManager-backed [MemoryReembedScheduler]: enqueues a one-off
 * [MemoryReembedWorker] to repair flagged chunks off the hot path.
 *
 * Until the pass has run, no search finds the flagged chunks, so it waits for as
 * little as possible: for nothing with the on-device model, which embeds a chunk
 * in milliseconds, and for a battery that is not low with a provider over the
 * network. Exponential backoff lets a transient provider
 * failure retry without hammering.
 *
 * [schedule] uses [ExistingWorkPolicy.APPEND_OR_REPLACE] (not `KEEP`): if a pass is already
 * running, `KEEP` would drop a second import's enqueue, and that running pass —
 * which snapshotted the pending set before the second import — would never see
 * the newly-flagged chunks, stranding them. `APPEND_OR_REPLACE` instead chains a
 * fresh drain after the current pass (and runs immediately if the previous run
 * had failed/cancelled), so every import is guaranteed a pass that sees its
 * chunks. [rearmIfPending] does the same for chunks it has just flagged; for
 * those flagged earlier an unfinished pass is enough, and it keeps that one.
 *
 * @property workManager The WorkManager instance the pass is enqueued on.
 * @property memoryRepository Source of the pending-chunk count for [rearmIfPending].
 * @property embeddingProviderResolver Tells whether the pass will run on the device.
 * @property flagOutdatedEmbeddings Finds the chunks a replaced model embedded.
 * @property backupRestorer Completes a restore before [rearmIfPending] asks which provider is in use.
 */
@Singleton
class WorkManagerMemoryReembedScheduler @Inject constructor(
    private val workManager: WorkManager,
    private val memoryRepository: MemoryRepository,
    private val embeddingProviderResolver: EmbeddingProviderResolver,
    private val flagOutdatedEmbeddings: FlagOutdatedEmbeddingsUseCase,
    private val backupRestorer: BackupRestorer,
) : MemoryReembedScheduler {

    override suspend fun schedule() = enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE)

    private suspend fun enqueue(policy: ExistingWorkPolicy) {
        val onDevice = embeddingProviderResolver.resolve().id == EmbeddingProvider.ID_MUSE
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(!onDevice)
            .build()

        val request = OneTimeWorkRequestBuilder<MemoryReembedWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            MemoryReembedWorker.UNIQUE_NAME,
            policy,
            request,
        )
        Timber.tag(TAG).d("Scheduled background memory re-embed pass")
    }

    override suspend fun rearmIfPending() {
        // Best-effort self-heal, launched where no UI could show a failure. At start-up these are
        // the first database accesses: when the DB cannot be opened (e.g. the SQLCipher passphrase
        // is unavailable and the splash recovery screen is about to handle it), crashing the
        // process here would preempt that recovery — skip the re-arm instead.
        try {
            // Until a restore has put the user's API key back, OpenAI looks unavailable and the
            // on-device model stands in for it. Chunks flagged then would be sent to OpenAI as soon
            // as the key is there.
            backupRestorer.finishPending()
            val justFlagged = flagOutdatedEmbeddings()
            if (memoryRepository.countMemoriesNeedingReembedding() == 0) return
            Timber.tag(TAG).d("Pending re-embed chunks found; re-arming the pass")
            // A pass that is waiting or retrying will see every chunk flagged before. Each background
            // run re-arms, so chaining one more every time would pile them up behind a server that is
            // switched off.
            enqueue(if (justFlagged > 0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "The memory re-embed pass could not be re-armed; the next start tries again")
        }
    }

    private companion object {
        const val TAG = "MemoryReembed"

        /** Initial exponential-backoff delay between worker retries. */
        const val BACKOFF_SECONDS = 30L
    }
}
