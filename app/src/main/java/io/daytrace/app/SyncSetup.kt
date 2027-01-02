package io.daytrace.app

import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncProblem
import io.daytrace.app.sync.SyncReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** A failed engine report and a thrown adapter error must follow the same policy.
 * Never start another space on a local failure, expired login, or network timeout. */
internal suspend fun firstPlainSync(
    merge: Boolean,
    prepare: suspend (fresh: Boolean) -> Unit,
    synchronize: suspend (mergeFirst: Boolean) -> SyncReport?,
    pause: suspend (Long) -> Unit = { delay(it) }
): SyncReport {
    var fresh = !merge
    while (true) {
        try {
            prepare(fresh)
        } catch (e: IncompleteSpace) {
            if (fresh) throw e
            fresh = true
            continue
        }
        for (attempt in 0..2) {
            val report = try {
                synchronize(!fresh) ?: throw SyncException.Permanent("同步未开启")
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncException) {
                val problem = SyncProblem.from(e)
                if (!fresh && problem.incompleteRemote) break
                if (!fresh || !problem.retryable || attempt == 2) throw e
                pause(800L * (attempt + 1))
                continue
            }
            if (report.succeeded) return report
            val problem = report.problem
            if (!fresh && problem?.incompleteRemote == true) break
            if (!fresh || problem?.retryable != true || attempt == 2) return report
            pause(800L * (attempt + 1))
        }
        check(!fresh)
        fresh = true
    }
}

internal class IncompleteSpace(cause: Exception? = null) : Exception("旧网盘数据不完整", cause)
