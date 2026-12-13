package dev.rm20.thankmasdonations

import com.melodic.thankmasnet.Db
import dev.rm20.thankmasdonations.ThankmasDonations.Companion.LOGGER
import java.util.logging.Level
import kotlin.math.floor

data class PersistedStarsState(
    val pendingStars: Int,
    val paused: Boolean
)

class StarsPersistence(private val db: Db) {

    fun ensureTables() {
        db.query { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS thankmasdonations_star_state (
                        id integer PRIMARY KEY DEFAULT 1,
                        pending_stars integer NOT NULL DEFAULT 0,
                        paused boolean NOT NULL DEFAULT false,
                        updated_at timestamptz NOT NULL DEFAULT now()
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    INSERT INTO thankmasdonations_star_state (id, pending_stars, paused)
                    VALUES (1, 0, false)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS thankmasdonations_claimed_donations (
                        donation_id text PRIMARY KEY,
                        stars_awarded integer NOT NULL,
                        claimed_at timestamptz NOT NULL DEFAULT now()
                    )
                    """.trimIndent()
                )
            }
            null
        }
    }

    fun loadState(): PersistedStarsState {
        return db.query { conn ->
            conn.prepareStatement("SELECT pending_stars, paused FROM thankmasdonations_star_state WHERE id = 1").use { ps ->
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        PersistedStarsState(
                            pendingStars = rs.getInt("pending_stars").coerceAtLeast(0),
                            paused = rs.getBoolean("paused")
                        )
                    } else {
                        PersistedStarsState(0, false)
                    }
                }
            }
        }
    }

    fun savePendingStars(pendingStars: Int) {
        db.query { conn ->
            conn.prepareStatement(
                """
                UPDATE thankmasdonations_star_state
                SET pending_stars = ?, updated_at = now()
                WHERE id = 1
                """.trimIndent()
            ).use { ps ->
                ps.setInt(1, pendingStars.coerceAtLeast(0))
                ps.executeUpdate()
            }
            null
        }
    }

    fun savePaused(paused: Boolean) {
        db.query { conn ->
            conn.prepareStatement(
                """
                UPDATE thankmasdonations_star_state
                SET paused = ?, updated_at = now()
                WHERE id = 1
                """.trimIndent()
            ).use { ps ->
                ps.setBoolean(1, paused)
                ps.executeUpdate()
            }
            null
        }
    }

    /**
     * Marks [donationId] as claimed for [starsAwarded].
     * Returns true if this call inserted the row (i.e. it was not previously claimed).
     */
    fun markDonationClaimed(donationId: String, starsAwarded: Int): Boolean {
        if (donationId.isBlank()) return true
        return db.query { conn ->
            conn.prepareStatement(
                """
                INSERT INTO thankmasdonations_claimed_donations (donation_id, stars_awarded)
                VALUES (?, ?)
                ON CONFLICT (donation_id) DO NOTHING
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, donationId)
                ps.setInt(2, starsAwarded.coerceAtLeast(0))
                ps.executeUpdate() == 1
            }
        }
    }

    /**
     * Finds any donations in `tiltify_donations` not yet recorded in `thankmasdonations_claimed_donations`,
     * marks them claimed atomically in a transaction, and returns the total new stars to queue.
     */
    fun claimUnclaimedDonations(costPerStar: Double): Int {
        if (costPerStar <= 0.0) return 0
        return runCatching {
            db.transaction { conn ->
                val tableExists = conn.prepareStatement(
                    "SELECT to_regclass('public.tiltify_donations') IS NOT NULL"
                ).use { ps ->
                    ps.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
                if (!tableExists) return@transaction 0

                val unclaimed = mutableListOf<Pair<String, Int>>()
                conn.prepareStatement(
                    """
                    SELECT d.id, d.amount
                    FROM tiltify_donations d
                    LEFT JOIN thankmasdonations_claimed_donations c ON c.donation_id = d.id
                    WHERE c.donation_id IS NULL
                    """.trimIndent()
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val id = rs.getString("id") ?: continue
                            val amount = rs.getDouble("amount")
                            val stars = floor(amount / costPerStar).toInt().coerceAtLeast(0)
                            unclaimed.add(id to stars)
                        }
                    }
                }

                if (unclaimed.isEmpty()) return@transaction 0

                var totalNewStars = 0
                conn.prepareStatement(
                    """
                    INSERT INTO thankmasdonations_claimed_donations (donation_id, stars_awarded)
                    VALUES (?, ?)
                    ON CONFLICT (donation_id) DO NOTHING
                    """.trimIndent()
                ).use { insert ->
                    for ((id, stars) in unclaimed) {
                        insert.setString(1, id)
                        insert.setInt(2, stars)
                        if (insert.executeUpdate() == 1) {
                            totalNewStars += stars
                        }
                    }
                }
                totalNewStars
            }
        }.onFailure { ex ->
            LOGGER.at(Level.WARNING).withCause(ex).log("Failed to backfill unclaimed Tiltify donations")
        }.getOrDefault(0)
    }
}
