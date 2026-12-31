package app.knotwork.android.data.services

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import app.knotwork.android.domain.backup.BackupRestorer
import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import app.knotwork.android.domain.usecases.FlagOutdatedEmbeddingsUseCase
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkManagerMemoryReembedSchedulerTest {

    private val workManager = mockk<WorkManager>(relaxed = true)
    private val memoryRepository = mockk<MemoryRepository>()

    private val resolver = mockk<EmbeddingProviderResolver>()
    private val flagOutdatedEmbeddings = mockk<FlagOutdatedEmbeddingsUseCase> { coEvery { this@mockk() } returns 0 }

    private val backupRestorer = mockk<BackupRestorer>(relaxed = true)

    private fun scheduler() = WorkManagerMemoryReembedScheduler(
        workManager,
        memoryRepository,
        resolver,
        flagOutdatedEmbeddings,
        backupRestorer,
    )

    @Before
    fun setUp() = resolveTo(EmbeddingProvider.ID_MUSE)

    private fun resolveTo(providerId: String) {
        coEvery { resolver.resolve() } returns mockk { every { id } returns providerId }
    }

    @Test
    fun `given the on-device model when scheduled then the pass waits for no battery level`() = runTest {
        assertFalse(scheduledRequest().workSpec.constraints.requiresBatteryNotLow())
    }

    @Test
    fun `given a provider over the network when scheduled then the pass waits for a battery that is not low`() =
        runTest {
            listOf(EmbeddingProvider.ID_OPENAI_3_SMALL, EmbeddingProvider.ID_OLLAMA).forEach { id ->
                resolveTo(id)

                assertTrue(id, scheduledRequest().workSpec.constraints.requiresBatteryNotLow())
            }
        }

    private suspend fun scheduledRequest(): OneTimeWorkRequest {
        val request = slot<OneTimeWorkRequest>()
        every { workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), capture(request)) } returns
            mockk(relaxed = true)
        scheduler().schedule()
        return request.captured
    }

    @Test
    fun `given chunks of a replaced model when re-armed then they are flagged before the pending ones are counted`() =
        runTest {
            coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 1

            scheduler().rearmIfPending()

            coVerifyOrder {
                flagOutdatedEmbeddings()
                memoryRepository.countMemoriesNeedingReembedding()
                workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
            }
        }

    @Test
    fun `given a restore that is not complete when re-armed then it is completed before the provider is asked for`() =
        runTest {
            // Its API key is not back yet: asked now, OpenAI would look unavailable.
            coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 0

            scheduler().rearmIfPending()

            coVerifyOrder {
                backupRestorer.finishPending()
                flagOutdatedEmbeddings()
            }
        }

    @Test
    fun `given chunks flagged earlier when re-armed then an unfinished pass is kept and none is added`() = runTest {
        // A background run re-arms every time: behind a server that is off, passes would pile up.
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 3

        assertEquals(ExistingWorkPolicy.KEEP, rearmPolicy())
    }

    @Test
    fun `given chunks flagged just now when re-armed then a pass follows the one that may be running`() = runTest {
        // The running one has read its chunks already and would never see these.
        coEvery { flagOutdatedEmbeddings() } returns 2
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 3

        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, rearmPolicy())
    }

    private suspend fun rearmPolicy(): ExistingWorkPolicy {
        val policy = slot<ExistingWorkPolicy>()
        every { workManager.enqueueUniqueWork(any(), capture(policy), any<OneTimeWorkRequest>()) } returns
            mockk(relaxed = true)
        scheduler().rearmIfPending()
        return policy.captured
    }

    @Test
    fun `given the pass cannot be enqueued when re-armed then the caller is not crashed`() = runTest {
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 1
        every { workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) } throws
            IllegalStateException("no space left")

        scheduler().rearmIfPending()
    }

    @Test
    fun `given flagging fails when re-armed then the caller is not crashed and nothing is enqueued`() = runTest {
        coEvery { flagOutdatedEmbeddings() } throws IllegalStateException("database unavailable")

        scheduler().rearmIfPending()

        verify(exactly = 0) {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `schedule enqueues a unique one-time re-embed work request that re-arms a fresh drain`() = runTest {
        val nameSlot = slot<String>()
        val policySlot = slot<ExistingWorkPolicy>()
        every {
            workManager.enqueueUniqueWork(capture(nameSlot), capture(policySlot), any<OneTimeWorkRequest>())
        } returns mockk(relaxed = true)

        scheduler().schedule()

        verify(exactly = 1) {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        }
        assertEquals(MemoryReembedWorker.UNIQUE_NAME, nameSlot.captured)
        // APPEND_OR_REPLACE (not KEEP): a second import must chain a fresh pass
        // after the current one so its newly-flagged chunks are not stranded.
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, policySlot.captured)
    }

    @Test
    fun `rearmIfPending enqueues a pass when chunks are still flagged`() = runTest {
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 3
        every {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        } returns mockk(relaxed = true)

        scheduler().rearmIfPending()

        verify(exactly = 1) {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `rearmIfPending enqueues nothing when no chunks are pending`() = runTest {
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } returns 0

        scheduler().rearmIfPending()

        verify(exactly = 0) {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `rearmIfPending swallows database failures instead of crashing the caller`() = runTest {
        // The re-arm is fire-and-forget startup work: when the DB cannot be opened (e.g.
        // SQLCipher passphrase unavailable — handled by the splash recovery screen), the
        // call must skip quietly rather than crash the unguarded launching coroutine.
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } throws
            IllegalStateException("database unavailable")

        scheduler().rearmIfPending()

        verify(exactly = 0) {
            workManager.enqueueUniqueWork(any(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `rearmIfPending rethrows cancellation`() = runTest {
        coEvery { memoryRepository.countMemoriesNeedingReembedding() } throws
            kotlinx.coroutines.CancellationException("scope cancelled")

        val thrown = runCatching { scheduler().rearmIfPending() }.exceptionOrNull()

        assertEquals(true, thrown is kotlinx.coroutines.CancellationException)
    }
}
