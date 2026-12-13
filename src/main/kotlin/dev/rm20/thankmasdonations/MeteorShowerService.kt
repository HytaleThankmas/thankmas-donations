package dev.rm20.thankmasdonations

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent
import com.hypixel.hytale.server.core.modules.time.WorldTimeResource
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.ParticleUtil
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.melodic.thankmasnet.ThankmasNet
import dev.rm20.thankmasdonations.ThankmasDonations.Companion.LOGGER
import redis.clients.jedis.params.SetParams
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

class MeteorShowerService {
    companion object {
        const val COST_PER_SHOOTING_STAR = 1.0
        const val TARGET_WORLD_NAME = "Lobby"
        const val NIGHT_START_HOUR = 19
        const val NIGHT_END_HOUR = 5
        const val MIDNIGHT_HOUR = 0
        const val MAX_SYSTEMS_PER_BATCH = 25
        const val FORCE_BUS_TOPIC = "thankmasdonations.stars.force"
        private const val REDIS_PENDING_KEY = "thankmasdonations:stars:pending"
        private const val REDIS_PAUSED_KEY = "thankmasdonations:stars:paused"

        private const val CLAIM_STARS_LUA =
            "local cur = tonumber(redis.call('get', KEYS[1]) or '0') " +
            "if cur <= 0 then return 0 end " +
            "local take = math.min(cur, tonumber(ARGV[1])) " +
            "redis.call('decrby', KEYS[1], take) " +
            "return take"

        private const val TICK_INTERVAL_SECONDS = 3L
        private const val STAGGER_MS = 50L
        private const val MIN_SHOWER_BATCH_STARS = 12
        private const val ESTIMATED_NIGHT_TICKS = 60.0
        private const val ESTIMATED_MIDNIGHT_TICKS = 12.0

        private const val NIGHT_START_PROGRESS = NIGHT_START_HOUR / 24.0
        private const val NIGHT_END_PROGRESS = NIGHT_END_HOUR / 24.0
        private const val NIGHT_SPAN_PROGRESS = (24 - NIGHT_START_HOUR + NIGHT_END_HOUR) / 24.0
        private const val MIDNIGHT_SPAN_PROGRESS = 1.0 / 24.0

        private val TIERS = listOf(
            1000 to "Thankmas_Hub_Stars_Meteor_1000",
            100 to "Thankmas_Hub_Stars_Meteor_100",
            10 to "Thankmas_Hub_Stars_Meteor_10",
            1 to "Thankmas_Hub_Stars_Meteor_1"
        )


        fun decomposeStarCount(starCount: Int): List<Pair<String, Int>> {
            if (starCount <= 0) return emptyList()
            var remaining = starCount
            val result = mutableListOf<Pair<String, Int>>()
            for ((value, systemId) in TIERS) {
                val count = remaining / value
                if (count > 0) {
                    result.add(systemId to count)
                    remaining %= value
                }
            }
            return result
        }


        fun expandSystemsForBatch(starCount: Int, maxSystems: Int = MAX_SYSTEMS_PER_BATCH): List<Pair<String, Int>> {
            if (starCount <= 0 || maxSystems <= 0) return emptyList()
            val counts = IntArray(TIERS.size)
            var remaining = starCount
            for (i in TIERS.indices) {
                val value = TIERS[i].first
                counts[i] = remaining / value
                remaining %= value
            }

            var totalSystems = counts.sum()
            while (totalSystems + 9 <= maxSystems) {
                var split = false
                for (i in 0 until TIERS.lastIndex) {
                    if (counts[i] > 0) {
                        counts[i]--
                        counts[i + 1] += 10
                        totalSystems += 9
                        split = true
                        break
                    }
                }
                if (!split) break
            }

            val result = mutableListOf<Pair<String, Int>>()
            for (i in TIERS.indices) {
                if (counts[i] > 0) {
                    result.add(TIERS[i].second to counts[i])
                }
            }
            return result
        }


        fun capStarsToMaxSystems(starCount: Int, maxSystems: Int = MAX_SYSTEMS_PER_BATCH): Int {
            if (starCount <= 0 || maxSystems <= 0) return 0
            var remaining = starCount
            var systemsLeft = maxSystems
            var accepted = 0
            for ((value, _) in TIERS) {
                if (systemsLeft <= 0 || remaining < value) continue
                val canTake = minOf(remaining / value, systemsLeft)
                if (canTake > 0) {
                    accepted += canTake * value
                    remaining -= canTake * value
                    systemsLeft -= canTake
                }
            }
            return accepted
        }

        fun isNightHour(hour: Int, startHour: Int = NIGHT_START_HOUR, endHour: Int = NIGHT_END_HOUR): Boolean {
            return if (startHour > endHour) {
                hour >= startHour || hour < endHour
            } else {
                hour in startHour until endHour
            }
        }

        fun remainingNightFraction(dayProgress: Float): Double {
            val p = dayProgress.toDouble().coerceIn(0.0, 1.0)
            val elapsed = when {
                p >= NIGHT_START_PROGRESS -> p - NIGHT_START_PROGRESS
                p < NIGHT_END_PROGRESS -> (1.0 - NIGHT_START_PROGRESS) + p
                else -> return 0.0
            }
            return ((NIGHT_SPAN_PROGRESS - elapsed) / NIGHT_SPAN_PROGRESS).coerceIn(0.0, 1.0)
        }
    }

    private val pendingStars = AtomicInteger(0)
    private val paused = AtomicBoolean(false)
    private val accumulatorLock = Any()
    private var fractionalAccumulator = 0.0
    private var inMidnightPeak = false
    private var midnightRemainingGoal = 0
    private var persistence: StarsPersistence? = null
    private var scheduler: ScheduledExecutorService? = null
    private var flushTask: ScheduledFuture<*>? = null

    fun initPersistence(starsPersistence: StarsPersistence) {
        this.persistence = starsPersistence
        runCatching {
            starsPersistence.ensureTables()
            val saved = starsPersistence.loadState()
            val net = runCatching { ThankmasNet.get() }.getOrNull()
            if (net != null) {
                val redis = net.core().redis()
                redis.set(net.core().key(REDIS_PENDING_KEY), saved.pendingStars.toString(), SetParams.setParams().nx())
                if (saved.paused) {
                    redis.set(net.core().key(REDIS_PAUSED_KEY), "1", SetParams.setParams().nx())
                }
            } else {
                pendingStars.set(saved.pendingStars)
                paused.set(saved.paused)
            }

            val unclaimedStars = starsPersistence.claimUnclaimedDonations(COST_PER_SHOOTING_STAR)
            if (unclaimedStars > 0) {
                queueStars(unclaimedStars)
                LOGGER.at(Level.INFO).log("Backfilled $unclaimedStars shooting star(s) from unclaimed Tiltify donations.")
            }
        }.onFailure { ex ->
            LOGGER.at(Level.WARNING).withCause(ex).log("Failed to initialize shooting star persistence")
        }
    }

    fun start(scheduler: ScheduledExecutorService) {
        this.scheduler = scheduler
        flushTask = scheduler.scheduleAtFixedRate({
            if (!isPaused() && getQueuedStars() > 0) {
                tryPaceAcrossWorlds()
            }
        }, TICK_INTERVAL_SECONDS, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    fun stop() {
        flushTask?.cancel(false)
        flushTask = null
        scheduler = null
        val p = persistence ?: return
        runCatching {
            p.savePendingStars(getQueuedStars())
            p.savePaused(isPaused())
        }.onFailure { ex ->
            LOGGER.at(Level.WARNING).withCause(ex).log("Failed to save shooting star state on shutdown")
        }
    }

    fun getQueuedStars(): Int {
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            return runCatching {
                net.core().redis().get(net.core().key(REDIS_PENDING_KEY))?.toIntOrNull() ?: 0
            }.getOrElse { pendingStars.get() }
        }
        return pendingStars.get()
    }

    fun isPaused(): Boolean {
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            return runCatching {
                net.core().redis().get(net.core().key(REDIS_PAUSED_KEY)) == "1"
            }.getOrElse { paused.get() }
        }
        return paused.get()
    }

    fun setPaused(value: Boolean) {
        paused.set(value)
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            runCatching {
                val key = net.core().key(REDIS_PAUSED_KEY)
                if (value) {
                    net.core().redis().set(key, "1")
                } else {
                    net.core().redis().del(key)
                }
            }.onFailure { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to update Redis star pause state")
            }
            persistPausedAsync(net, value)
        } else {
            runCatching { persistence?.savePaused(value) }
        }
    }

    fun togglePaused(): Boolean {
        val next = !isPaused()
        setPaused(next)
        return next
    }

    fun queueDonationAmount(amount: Double, donationId: String = "") {
        if (amount <= 0.0) return
        val stars = floor(amount / COST_PER_SHOOTING_STAR).toInt()
        if (donationId.isNotBlank()) {
            val claimedNow = runCatching {
                persistence?.markDonationClaimed(donationId, stars) ?: true
            }.getOrDefault(true)
            if (!claimedNow) return
        }
        if (stars <= 0) return
        queueStars(stars)
    }

    fun queueStars(stars: Int) {
        if (stars <= 0) return
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            val updated = runCatching {
                net.core().redis().incrBy(net.core().key(REDIS_PENDING_KEY), stars.toLong()).toInt()
            }.onFailure { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to increment Redis star queue; falling back to local")
            }.getOrNull()
            if (updated != null) {
                pendingStars.set(updated)
                persistPendingAsync(net, updated)
                return
            }
        }
        val localUpdated = pendingStars.addAndGet(stars)
        runCatching { persistence?.savePendingStars(localUpdated) }
    }


    fun requestForceFlush(): Int {
        val queued = getQueuedStars()
        if (queued <= 0) return 0
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            net.core().bus().publish(FORCE_BUS_TOPIC, "force")
            return capStarsToMaxSystems(queued, MAX_SYSTEMS_PER_BATCH)
        }
        return forceFlushLocal()
    }


    fun forceFlushLocal(): Int {
        val universe = Universe.get() ?: return 0
        val lobbyWorlds = universe.worlds.values.filter { it.name.equals(TARGET_WORLD_NAME, ignoreCase = true) }
        if (lobbyWorlds.isEmpty()) return 0

        val queued = getQueuedStars()
        if (queued <= 0) return 0

        val capped = capStarsToMaxSystems(queued, MAX_SYSTEMS_PER_BATCH)
        val claimed = claimStars(capped)
        if (claimed <= 0) return 0

        for (world in lobbyWorlds) {
            world.execute {
                if (world.playerRefs.isNotEmpty()) {
                    spawnInWorld(world, claimed)
                }
            }
        }
        return claimed
    }

    private fun tryPaceAcrossWorlds() {
        val universe = Universe.get() ?: return
        val lobbyWorlds = universe.worlds.values.filter { it.name.equals(TARGET_WORLD_NAME, ignoreCase = true) }
        if (lobbyWorlds.isEmpty()) return

        for (world in lobbyWorlds) {
            world.execute {
                if (world.playerRefs.isEmpty()) return@execute

                val timeRes = world.entityStore.store.getResource(WorldTimeResource.getResourceType())
                if (!isNightHour(timeRes.currentHour)) return@execute

                val currentPending = getQueuedStars()
                if (currentPending <= 0) return@execute

                val desiredStars = nextBatchSize(currentPending, timeRes.currentHour, timeRes.dayProgress)
                if (desiredStars <= 0) return@execute

                val capped = capStarsToMaxSystems(desiredStars, MAX_SYSTEMS_PER_BATCH)
                val starsToSpawn = claimStars(capped)
                if (starsToSpawn <= 0) return@execute

                if (timeRes.currentHour == MIDNIGHT_HOUR) {
                    synchronized(accumulatorLock) {
                        midnightRemainingGoal = (midnightRemainingGoal - starsToSpawn).coerceAtLeast(0)
                    }
                }

                spawnInWorld(world, starsToSpawn)
            }
        }
    }

    private fun nextBatchSize(currentPending: Int, currentHour: Int, dayProgress: Float): Int {
        synchronized(accumulatorLock) {
            val ratePerTick = if (currentHour == MIDNIGHT_HOUR) {
                if (!inMidnightPeak) {
                    inMidnightPeak = true
                    midnightRemainingGoal = currentPending / 2
                    fractionalAccumulator = 0.0
                }
                if (midnightRemainingGoal > 0) {
                    val remainingMidnightFraction =
                        ((MIDNIGHT_SPAN_PROGRESS - dayProgress.toDouble()) / MIDNIGHT_SPAN_PROGRESS).coerceIn(0.0, 1.0)
                    val remainingMidnightTicks =
                        (remainingMidnightFraction * ESTIMATED_MIDNIGHT_TICKS).toInt().coerceAtLeast(1)
                    midnightRemainingGoal.toDouble() / remainingMidnightTicks.toDouble()
                } else {
                    normalRatePerTick(currentPending, dayProgress)
                }
            } else {
                inMidnightPeak = false
                midnightRemainingGoal = 0
                normalRatePerTick(currentPending, dayProgress)
            }

            if (currentPending >= MIN_SHOWER_BATCH_STARS) {
                fractionalAccumulator = 0.0
                return maxOf(floor(ratePerTick).toInt(), MIN_SHOWER_BATCH_STARS)
            }
            if (ratePerTick >= 1.0) {
                fractionalAccumulator = 0.0
                return floor(ratePerTick).toInt().coerceAtLeast(1)
            }
            fractionalAccumulator += ratePerTick
            val whole = floor(fractionalAccumulator).toInt()
            if (whole > 0) {
                fractionalAccumulator -= whole
            }
            return whole
        }
    }

    private fun normalRatePerTick(currentPending: Int, dayProgress: Float): Double {
        val remainingFraction = remainingNightFraction(dayProgress)
        val remainingTicks = (remainingFraction * ESTIMATED_NIGHT_TICKS).toInt().coerceAtLeast(1)
        return currentPending.toDouble() / remainingTicks.toDouble()
    }

    private fun claimStars(desired: Int): Int {
        if (desired <= 0) return 0
        val net = runCatching { ThankmasNet.get() }.getOrNull()
        if (net != null) {
            val claimed = runCatching {
                val res = net.core().redis().eval(
                    CLAIM_STARS_LUA,
                    listOf(net.core().key(REDIS_PENDING_KEY)),
                    listOf(desired.toString())
                )
                (res as? Number)?.toInt() ?: 0
            }.onFailure { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Failed to claim stars from Redis")
            }.getOrNull()
            if (claimed != null) {
                if (claimed > 0) {
                    persistPendingAsync(net, getQueuedStars())
                }
                return claimed
            }
        }
        while (true) {
            val current = pendingStars.get()
            if (current <= 0) return 0
            val take = minOf(current, desired)
            if (pendingStars.compareAndSet(current, current - take)) {
                runCatching { persistence?.savePendingStars(current - take) }
                return take
            }
        }
    }

    private fun persistPendingAsync(net: ThankmasNet, count: Int) {
        val p = persistence ?: return
        net.core().ioExecutor().execute {
            runCatching { p.savePendingStars(count) }
                .onFailure { ex -> LOGGER.at(Level.WARNING).withCause(ex).log("Failed to persist pending stars") }
        }
    }

    private fun persistPausedAsync(net: ThankmasNet, isPaused: Boolean) {
        val p = persistence ?: return
        net.core().ioExecutor().execute {
            runCatching { p.savePaused(isPaused) }
                .onFailure { ex -> LOGGER.at(Level.WARNING).withCause(ex).log("Failed to persist pause state") }
        }
    }

    private fun spawnInWorld(world: World, starsToSpawn: Int) {
        val systems = expandSystemsForBatch(starsToSpawn, MAX_SYSTEMS_PER_BATCH)
        val totalSystems = systems.sumOf { it.second }
        val activeScheduler = scheduler
        val staggerMs = if (totalSystems > 1) {
            minOf(STAGGER_MS, (TICK_INTERVAL_SECONDS * 1000L) / totalSystems)
        } else {
            0L
        }

        val rng = ThreadLocalRandom.current()
        val baseAngle = rng.nextDouble(0.0, 2.0 * PI)
        var stepIndex = 0
        for ((systemId, count) in systems) {
            repeat(count) {
                val index = stepIndex
                val delayMs = index * staggerMs
                stepIndex++
                if (delayMs == 0L || activeScheduler == null) {
                    spawnSingleSystemInWorld(world, systemId, index, totalSystems, baseAngle)
                } else {
                    activeScheduler.schedule({
                        world.execute { spawnSingleSystemInWorld(world, systemId, index, totalSystems, baseAngle) }
                    }, delayMs, TimeUnit.MILLISECONDS)
                }
            }
        }
        //LOGGER.at(Level.INFO).log("Spawned $starsToSpawn shooting star, $totalSystems system")
    }

    private fun spawnSingleSystemInWorld(
        world: World,
        systemId: String,
        index: Int,
        totalSystems: Int,
        baseAngle: Double
    ) {
        val store = world.entityStore.store
        val validRefs = ArrayList<Ref<EntityStore>>()
        var anchorPos: org.joml.Vector3d? = null

        for (pRef in world.playerRefs) {
            val ref = pRef.reference ?: continue
            if (!ref.isValid) continue
            validRefs.add(ref)
            if (anchorPos == null) {
                val transform = store.getComponent(ref, TransformComponent.getComponentType())
                if (transform != null) {
                    anchorPos = org.joml.Vector3d(transform.position)
                }
            }
        }

        val spawnPos = anchorPos ?: return
        if (validRefs.isEmpty()) return

        val rng = ThreadLocalRandom.current()
        val sectorSpan = (2.0 * PI) / totalSystems.coerceAtLeast(1)
        val angle = baseAngle + (index * sectorSpan) + rng.nextDouble(-sectorSpan * 0.25, sectorSpan * 0.25)
        val radius = rng.nextDouble(80.0, 300.0)
        val offsetX = cos(angle) * radius
        val offsetZ = sin(angle) * radius
        val offsetY = rng.nextDouble(-20.0, 40.0)

        ParticleUtil.spawnParticleEffect(
            systemId,
            spawnPos.x + offsetX,
            spawnPos.y + offsetY,
            spawnPos.z + offsetZ,
            0f,
            0f,
            0f,
            1f,
            null,
            null,
            validRefs,
            store,
            6f
        )
    }
}
