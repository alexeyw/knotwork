package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.repositories.LocalModelRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Covers the deletion of a model: the engine is told which file went, after it went, and a
 * deletion that has begun is finished.
 */
class DeleteModelUseCaseTest {

    private val repository = mockk<LocalModelRepository>()
    private val engine = mockk<LlmInferenceEngine>(relaxed = true)
    private val deleteModel = DeleteModelUseCase(repository, engine)

    @Test
    fun `given an installed model when deleted then the engine is told once its file is gone`() = runTest {
        coEvery { repository.deleteModelById(7) } returns PATH

        deleteModel(7)

        coVerifyOrder {
            repository.deleteModelById(7)
            engine.onModelFileChanged(PATH)
        }
    }

    @Test
    fun `given no such model when deleted then the engine is not told anything`() = runTest {
        coEvery { repository.deleteModelById(7) } returns null

        deleteModel(7)

        coVerify(exactly = 0) { engine.onModelFileChanged(any()) }
    }

    @Test
    fun `given the user leaves the screen while the file is being deleted when it ends then the engine is told`() =
        runTest {
            val fileDeleted = CompletableDeferred<Unit>()
            coEvery { repository.deleteModelById(7) } coAnswers {
                fileDeleted.await()
                PATH
            }
            val screen = launch { deleteModel(7) }
            runCurrent()

            screen.cancel()
            fileDeleted.complete(Unit)
            screen.join()

            coVerify(exactly = 1) { engine.onModelFileChanged(PATH) }
        }

    private companion object {
        const val PATH = "/models/gemma.litertlm"
    }
}
