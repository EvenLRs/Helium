package com.hai.helium.action

import android.content.ActivityNotFoundException
import com.hai.helium.exec.ChannelManager
import com.hai.helium.exec.PrivilegedExecutor
import com.hai.helium.managed.AppliedState
import com.hai.helium.managed.ManagedEntry
import com.hai.helium.platform.AppStateReader
import com.hai.helium.platform.PackageState
import java.util.function.BooleanSupplier

/**
 * 解冻并打开用例（T4.5 / A-T06 / A-T08 / N-R02）。
 */
class ThawAndOpen(
    private val engine: FreezeEngine,
    private val stateReader: AppStateReader,
    private val entryResolver: EntryResolver,
    private val launcher: AppLauncher,
    clock: OperationCoordinator.Clock?,
    sleeper: Sleeper?,
) {
    private val clock: OperationCoordinator.Clock = clock ?: OperationCoordinator.Clock { System.currentTimeMillis() }
    private val sleeper: Sleeper = sleeper ?: Sleeper { ms -> Thread.sleep(ms) }

    enum class Origin {
        HOME,
        SHORTCUT,
    }

    enum class Status {
        OPENED,
        THAW_FAILED,
        NO_ENTRY_AFTER_THAW,
        LAUNCH_FAILED,
        TARGET_MISSING,
        CHANNEL_UNAVAILABLE,
        CANCELLED,
    }

    fun interface EntryResolver {
        /** 解析显式启动入口；未就绪返回 null。 */
        fun resolveComponent(pkg: String, userId: Int): String?
    }

    fun interface AppLauncher {
        /** 启动目标组件；成功返回 true。 */
        fun launch(pkg: String, component: String, userId: Int): Boolean
    }

    fun interface Sleeper {
        @Throws(InterruptedException::class)
        fun sleep(ms: Long)
    }

    class Outcome @JvmOverloads constructor(
        @JvmField val status: Status,
        @JvmField val thawResult: ActionResult?,
        @JvmField val launchedComponent: String?,
        @JvmField val message: String?,
        @JvmField val channelRejection: ChannelManager.UndoRejection? = null,
    )

    fun execute(
        entry: ManagedEntry?,
        userId: Int,
        origin: Origin,
        executor: PrivilegedExecutor?,
        cancelled: BooleanSupplier?,
    ): Outcome {
        if (entry == null) {
            return Outcome(Status.TARGET_MISSING, null, null, "Entry is null")
        }
        val deadlineMs = clock.nowMs() + TOTAL_TIMEOUT_MS
        val pkg = entry.packageName

        val skipPrivilegedThaw = entry.applied == AppliedState.EXTERNALLY_THAWED ||
            entry.applied == AppliedState.UNKNOWN

        var method = entry.frozenBy
        if (!skipPrivilegedThaw && entry.frozen && method == null && !entry.thawed) {
            val real = stateReader.read(pkg, userId, executor)
            if (real.exists == PackageState.Exists.MISSING) {
                return Outcome(Status.TARGET_MISSING, null, null, "Package missing")
            }
            if (real.activeFreezeKinds.isNotEmpty()) {
                method = real.activeFreezeKinds.iterator().next()
            }
        }
        var thawResult: ActionResult? = null
        if (!skipPrivilegedThaw && entry.frozen && method != null) {
            if (executor == null) {
                return Outcome(Status.CHANNEL_UNAVAILABLE, null, null, "No executor")
            }
            if (cancelled != null && cancelled.asBoolean) {
                return Outcome(Status.CANCELLED, null, null, "Cancelled")
            }
            thawResult = engine.undo(pkg, userId, method, entry, executor, true)
            if (!thawResult.isSuccess) {
                val st = if (thawResult.status == ActionStatus.TARGET_MISSING) {
                    Status.TARGET_MISSING
                } else {
                    Status.THAW_FAILED
                }
                return Outcome(st, thawResult, null, thawResult.message)
            }
        }

        // Recheck while the thaw becomes visible, including when an alias changes during launch.
        var rejectedComponent: String? = null
        for (attempt in 0 until RESOLVE_RETRIES) {
            if (cancelled != null && cancelled.asBoolean) {
                return Outcome(Status.CANCELLED, thawResult, null, "Cancelled")
            }
            if (clock.nowMs() >= deadlineMs) {
                break
            }
            val component = entryResolver.resolveComponent(pkg, userId)
            if (component != null) {
                try {
                    if (launcher.launch(pkg, component, userId)) {
                        return Outcome(Status.OPENED, thawResult, component, null)
                    }
                    return Outcome(Status.LAUNCH_FAILED, thawResult, component, "Launch failed")
                } catch (_: ActivityNotFoundException) {
                    rejectedComponent = component
                } catch (_: SecurityException) {
                    rejectedComponent = component
                } catch (_: RuntimeException) {
                    return Outcome(Status.LAUNCH_FAILED, thawResult, component, "Launch failed")
                }
            }
            if (attempt + 1 < RESOLVE_RETRIES) {
                try {
                    sleeper.sleep(RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return Outcome(Status.CANCELLED, thawResult, null, "Interrupted")
                }
            }
        }

        if (rejectedComponent != null) {
            return Outcome(Status.LAUNCH_FAILED, thawResult, rejectedComponent, "Launch failed")
        }
        if (entry.applied == AppliedState.UNKNOWN) {
            return Outcome(Status.THAW_FAILED, null, null, "State unconfirmed")
        }
        return Outcome(Status.NO_ENTRY_AFTER_THAW, thawResult, null, "No launch entry")
    }

    companion object {
        const val TOTAL_TIMEOUT_MS = 8_000L
        const val RESOLVE_RETRIES = 3
        const val RETRY_DELAY_MS = 150L
    }
}
