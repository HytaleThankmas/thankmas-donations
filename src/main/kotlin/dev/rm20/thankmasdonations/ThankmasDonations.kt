package dev.rm20.thankmasdonations

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.melodic.thankmasnet.ThankmasNet
import dev.rm20.tiltify.iEvent.TiltifyDonationEvent
import redis.clients.jedis.params.SetParams
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.logging.Level

class ThankmasDonations(init: JavaPluginInit) : JavaPlugin(init) {

    companion object {
        val LOGGER: HytaleLogger = HytaleLogger.forEnclosingClass()
        private const val DEDUP_TTL_SECONDS = 3600L
    }

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ThankmasDonations-Stars").apply { isDaemon = true }
    }

    val meteorShowerService = MeteorShowerService()

    override fun setup() {
        LOGGER.at(Level.INFO).log("Setting up ThankmasDonations...")
        commandRegistry.registerCommand(DonationsCommand(meteorShowerService))
    }

    override fun start() {
        LOGGER.at(Level.INFO).log("Starting ThankmasDonations...")
        eventRegistry.registerGlobal(TiltifyDonationEvent::class.java) { event ->
            handleDonation(event)
        }
        runCatching { ThankmasNet.get() }.getOrNull()?.let { net ->
            net.core().bus().subscribe(MeteorShowerService.FORCE_BUS_TOPIC) { _ ->
                meteorShowerService.forceFlushLocal()
            }
            net.core().ioExecutor().execute {
                meteorShowerService.initPersistence(StarsPersistence(net.core().db()))
            }
        }
        meteorShowerService.start(scheduler)
    }

    override fun shutdown() {
        LOGGER.at(Level.INFO).log("Shutting down ThankmasDonations...")
        meteorShowerService.stop()
        scheduler.shutdownNow()
    }

    private fun handleDonation(event: TiltifyDonationEvent) {
        val net = runCatching { ThankmasNet.get() }
            .onFailure { ex -> LOGGER.at(Level.WARNING).withCause(ex).log("ThankmasNet unavailable for donation broadcast") }
            .getOrNull() ?: return

        if (event.id.isNotBlank()) {
            val guardKey = net.core().key("thankmasdonations:broadcast:${event.id}")
            val claimed = runCatching {
                "OK" == net.core().redis().set(guardKey, "1", SetParams.setParams().nx().ex(DEDUP_TTL_SECONDS))
            }.onFailure { ex ->
                LOGGER.at(Level.WARNING).withCause(ex).log("Redis dedup check failed for donation ${event.id}")
            }.getOrDefault(false)

            if (!claimed) {
                return
            }
        }

        meteorShowerService.queueDonationAmount(event.totalAmount, event.id)
        broadcastDonation(net, event.donorName, event.totalAmount, event.currency)
    }

    private fun broadcastDonation(
        net: ThankmasNet,
        donorName: String?,
        amount: Double,
        currency: String?
    ) {
        val message = DonationMessageFormatter.format(donorName, amount, currency)
        net.broadcast(message, null)
    }
}
