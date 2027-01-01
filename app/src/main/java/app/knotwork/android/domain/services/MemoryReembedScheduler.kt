package app.knotwork.android.domain.services

/**
 * Domain seam for scheduling a background re-embedding pass over the memory
 * chunks flagged `needsReembedding` (those imported under a different embedding
 * provider, and those embedded by a model the app no longer has).
 *
 * Keeping this an interface lets the domain ([app.knotwork.android.domain.usecases.MemoryImportUseCase])
 * request the repair without depending on Android / WorkManager. The data-layer
 * implementation enqueues a `WorkManager` job that runs
 * [app.knotwork.android.domain.usecases.RecomputePendingEmbeddingsUseCase] off the
 * hot path, with the framework's own retry/backoff — so a large or
 * temporarily-failing re-embed never blocks a retrieval.
 */
interface MemoryReembedScheduler {

    /**
     * Enqueues a one-off background re-embedding pass. Idempotent: implementations
     * coalesce so a pass already queued (or running) is not duplicated.
     */
    suspend fun schedule()

    /**
     * Flags the chunks an app update or a restored backup left with vectors of a
     * model the app no longer has, then re-arms the re-embed pass iff chunks are
     * flagged `needsReembedding`. That also heals a one-off pass that was lost
     * (process killed before WorkManager persisted the enqueue) or exhausted its
     * retries.
     *
     * Owning this check here (rather than in a single UI entry point) keeps
     * recovery independent of which surface — `MainActivity`, the foreground
     * service, a background run, … — happens to start the process. Cheap (two
     * queries, nothing enqueued) when nothing is pending. Never throws but for
     * cancellation: a failure is logged and the next call tries again.
     */
    suspend fun rearmIfPending()
}
