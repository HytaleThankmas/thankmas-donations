package dev.rm20.thankmasdonations

import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.AbstractCommand
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractCommandCollection
import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider
import java.util.concurrent.CompletableFuture
import javax.annotation.Nonnull

class DonationsCommand(
    private val meteorShowerService: MeteorShowerService
) : AbstractCommandCollection("donations", "Manage Tiltify donations and shooting stars") {

    init {
        setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
        addSubCommand(StarsSubCommand())
    }

    private inner class StarsSubCommand :
        AbstractCommandCollection("stars", "Manage shooting star showers") {

        init {
            setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            addSubCommand(QueueSubCommand())
            addSubCommand(ForceSubCommand())
            addSubCommand(AddSubCommand())
            addSubCommand(PauseSubCommand())
            addSubCommand(ResumeSubCommand())
        }

        private inner class QueueSubCommand :
            AbstractCommand("queue", "Check how many shooting stars are currently queued") {

            init {
                addAliases("status", "count")
                setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            }

            override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
                val queued = meteorShowerService.getQueuedStars()
                val systems = MeteorShowerService.decomposeStarCount(queued).sumOf { it.second }
                val state = if (meteorShowerService.isPaused()) "PAUSED" else "ACTIVE"
                context.sendMessage(
                    Message.raw("[Stars] [$state] Queued: $queued shooting stars.")
                        .color(if (meteorShowerService.isPaused()) "#FFAA00" else "#55FFFF")
                )
                return CompletableFuture.completedFuture(null)
            }
        }

        private inner class ForceSubCommand :
            AbstractCommand("force", "Force a batch (up to 25 particle systems) are sent out") {

            init {
                addAliases("start", "flush")
                setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            }

            override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
                val triggered = meteorShowerService.requestForceFlush()
                if (triggered <= 0) {
                    context.sendMessage(
                        Message.raw("[Stars] No shooting stars are currently queued.")
                            .color("#FFAA00")
                    )
                } else {
                    val systems = MeteorShowerService.decomposeStarCount(triggered).sumOf { it.second }
                    context.sendMessage(Message.raw("[Stars] launched $triggered shooting stars").color("#55FF55"))
                }
                return CompletableFuture.completedFuture(null)
            }
        }

        private inner class AddSubCommand :
            AbstractCommand("add", "Queue shooting stars to be paced over the night") {

            private val countArg = withRequiredArg("count", "Number of shooting stars to queue", ArgTypes.INTEGER)

            init {
                addAliases("spawn")
                setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            }

            override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
                val count = countArg.get(context).coerceAtLeast(1)
                meteorShowerService.queueStars(count)
                val totalQueued = meteorShowerService.getQueuedStars()
                context.sendMessage(
                    Message.raw("[Stars] Queued $count shooting stars ($totalQueued total queued).")
                        .color("#55FF55")
                )
                return CompletableFuture.completedFuture(null)
            }
        }

        private inner class PauseSubCommand :
            AbstractCommand("pause", "Pause or resume shooting star spawning") {

            init {
                addAliases("toggle")
                setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            }

            override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
                val nowPaused = meteorShowerService.togglePaused()
                val queued = meteorShowerService.getQueuedStars()
                if (nowPaused) {
                    context.sendMessage(
                        Message.raw("[Stars] Shooting stars PAUSED ($queued star(s) held in queue).")
                            .color("#FFAA00")
                    )
                } else {
                    context.sendMessage(
                        Message.raw("[Stars] Shooting stars RESUMED ($queued star(s) in queue).")
                            .color("#55FF55")
                    )
                }
                return CompletableFuture.completedFuture(null)
            }
        }

        private inner class ResumeSubCommand :
            AbstractCommand("resume", "Resume shooting star spawning") {

            init {
                addAliases("unpause")
                setPermissionGroups(HytalePermissionsProvider.GROUP_ADMIN)
            }

            override fun execute(@Nonnull context: CommandContext): CompletableFuture<Void> {
                meteorShowerService.setPaused(false)
                val queued = meteorShowerService.getQueuedStars()
                context.sendMessage(
                    Message.raw("[Stars] Shooting stars RESUMED ($queued star(s) in queue).")
                        .color("#55FF55")
                )
                return CompletableFuture.completedFuture(null)
            }
        }
    }
}
