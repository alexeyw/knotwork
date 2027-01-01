package app.knotwork.android.domain.models

import java.util.concurrent.ConcurrentHashMap

/**
 * Which cloud providers a run has already told the chat about for stopping an answer at a length
 * limit.
 *
 * Shared by the whole run tree, so a queue that asks the same provider once per item — or a
 * sub-pipeline asked by its parent — leaves one row in the chat instead of one per answer. Each
 * stopped answer still has its own console line.
 *
 * Live-only: a run resumed after a pause starts with none, and may tell the chat a second time.
 */
class RunLengthLimitNotices {

    private val told: MutableSet<CloudProvider> = ConcurrentHashMap.newKeySet()

    /**
     * Claims the one notice about [provider].
     *
     * @param provider The provider whose answer reached a length limit.
     * @return `true` for the first call about this provider in the run tree, `false` afterwards.
     */
    fun claim(provider: CloudProvider): Boolean = told.add(provider)
}
