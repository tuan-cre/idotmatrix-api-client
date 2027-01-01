package com.tuancr.idotmatrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import kotlin.math.sqrt
import kotlin.random.Random

class DoomGameTest {

    private fun emptyMap(exit: String = "#X.........#"): List<String> = listOf(
        "############",
        "#P.........#",
        "#..........#",
        "#..........#",
        "#..........#",
        "#..........#",
        "#..........#",
        "#..........#",
        "#..........#",
        "#..........#",
        exit,
        "############",
    )

    private fun gameWith(rows: List<String>, seed: Int = 1) =
        DoomGame(32, 32, Random(seed), levels = listOf(rows))

    @Test
    fun initialState() {
        val g = DoomGame(32, 32, Random(1))
        assertEquals(32 * 32, g.frame().size)
        assertEquals(1, g.level)
        assertEquals(3, g.levelCount)
        assertEquals(DoomGame.START_HEALTH, g.health)
        assertEquals(DoomGame.START_AMMO, g.ammo)
        assertFalse(g.finished)
        assertFalse(g.won)
        assertEquals(4, g.enemiesLeft())
        assertEquals(4, g.pickups.size)
        assertEquals(1.5f, g.playerX, 0.001f)
        assertEquals(1.5f, g.playerY, 0.001f)
        assertEquals(0f, g.angle, 0.001f)
        assertEquals(0, g.kills)
    }

    @Test
    fun defaultLevelsAreWellFormedAndReachable() {
        assertEquals(3, DoomGame.DEFAULT_LEVELS.size)
        for ((index, rows) in DoomGame.DEFAULT_LEVELS.withIndex()) {
            assertEquals("level $index height", 16, rows.size)
            assertTrue("level $index rows", rows.all { it.length == 16 })
            assertEquals("level $index border", 16, rows.first().count { it == '#' })
            assertEquals("level $index border", 16, rows.last().count { it == '#' })
            assertTrue("level $index side border", rows.all { it.first() == '#' && it.last() == '#' })

            val open = mutableSetOf<Pair<Int, Int>>()
            var player: Pair<Int, Int>? = null
            var exits = 0
            var demons = 0
            for (y in rows.indices) {
                for (x in rows[y].indices) {
                    val c = rows[y][x]
                    if (c != '#') open.add(x to y)
                    if (c == 'P') player = x to y
                    if (c == 'X') exits++
                    if (c == 'E') demons++
                }
            }
            assertEquals("level $index spawn", 1, rows.sumOf { row -> row.count { it == 'P' } })
            assertEquals("level $index exit", 1, exits)
            assertTrue("level $index demons", demons >= 1)
            val start = requireNotNull(player)
            val seen = mutableSetOf(start)
            val queue = ArrayDeque<Pair<Int, Int>>()
            queue.add(start)
            while (queue.isNotEmpty()) {
                val (x, y) = queue.removeFirst()
                for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val next = (x + dx) to (y + dy)
                    if (next in open && seen.add(next)) queue.add(next)
                }
            }
            assertEquals("level $index unreachable tiles", open, seen)
        }
    }

    @Test
    fun frameUsesLimitedPaletteAtEveryPanelSize() {
        for ((w, h) in listOf(16 to 16, 32 to 32, 64 to 64, 24 to 48)) {
            val g = DoomGame(w, h, Random(1))
            val frame = g.frame()
            assertEquals(w * h, frame.size)
            val colors = frame.toSet()
            assertTrue("unexpected colours at ${w}x$h: ${colors - DoomGame.PALETTE}", DoomGame.PALETTE.containsAll(colors))
            assertTrue("frame too empty at ${w}x$h", colors.size >= 5)
            assertTrue(DoomGame.GREEN in colors)
            assertTrue(DoomGame.YELLOW in colors)
            assertEquals(w * h, frame.size)
        }
    }

    @Test
    fun walkingMovingForwardAndTurningWorksAndSlidesAlongWalls() {
        val g = gameWith(emptyMap())
        val startX = g.playerX
        assertTrue(g.moveForward())
        assertTrue(g.playerX > startX)
        assertEquals(1.5f, g.playerY, 0.01f)

        g.turnRight()
        assertTrue(g.angle > 0f)
        val beforeY = g.playerY
        assertTrue(g.moveForward())
        assertTrue(g.playerY > beforeY)

        // Wall collision: walking east forever stops just before the border wall (tile 11).
        while (g.angle > 0f) g.turnLeft()
        while (g.moveForward()) {
            // stop when blocked
        }
        assertTrue(g.playerX < 11f)
        assertTrue(g.playerX > 10f)
        assertTrue(g.playerX + DoomGame.BODY_RADIUS <= 11f + 0.001f)
    }

    @Test
    fun turningBackAndForthRoundTripsTheView() {
        val g = gameWith(emptyMap())
        val before = g.frame()
        repeat(4) { g.turnRight() }
        assertFalse(before.contentEquals(g.frame()))
        repeat(4) { g.turnLeft() }
        assertEquals(0f, g.angle, 0.0001f)
        assertTrue(before.contentEquals(g.frame()))
    }

    @Test
    fun frameStaysWithinCommandBudgetWhenTurning() {
        val g = DoomGame(32, 32, Random(1))
        val before = g.frame()
        g.turnRight()
        val after = g.frame()
        val diff = GameDiff.diff(before, after, g.width, g.height)
        assertTrue("too many colour groups: ${diff.keys.size}", diff.keys.size <= 6)
        assertTrue(diff.isNotEmpty())
    }

    @Test
    fun firingKillsDemonInTwoHitsAndRendersItRed() {
        val rows = emptyMap().toMutableList()
        // Row 2: player at (1,2) facing east, demon at (4,2) straight ahead.
        rows[2] = "#P..E......#"
        val g = gameWith(rows)
        val frameWithDemon = g.frame()
        assertTrue(DoomGame.RED in frameWithDemon.toSet())
        assertEquals(1, g.enemiesLeft())
        assertEquals(DoomGame.START_AMMO, g.ammo)

        assertTrue(g.fire())
        assertEquals(DoomGame.START_AMMO - 1, g.ammo)
        assertEquals(1, g.shotsFired)
        assertTrue(g.muzzleFlash)
        assertEquals(DoomGame.ENEMY_HP - DoomGame.DAMAGE, g.enemies[0].hp)
        assertEquals(1, g.enemiesLeft())
        assertTrue(g.fire())
        assertEquals(0, g.enemiesLeft())
        assertEquals(1, g.kills)
        assertEquals(DoomGame.START_AMMO - 2, g.ammo)

        // The dead demon disappears from the rendered frame.
        val after = g.frame()
        assertFalse(DoomGame.RED in after.toSet())
    }

    @Test
    fun firingWithoutAmmoFailsAndEmptyShotsDoNotKill() {
        val rows = emptyMap().toMutableList()
        rows[2] = "#P.........#"
        val g = gameWith(rows)
        repeat(DoomGame.START_AMMO) { assertTrue(g.fire()) }
        assertEquals(0, g.ammo)
        assertFalse(g.fire())
        assertEquals(DoomGame.START_AMMO, g.shotsFired)
        assertEquals(0, g.kills)
    }

    @Test
    fun wallsBlockShotsAndLineOfSight() {
        val rows = emptyMap().toMutableList()
        rows[2] = "#P..#...E..#"
        val g = gameWith(rows)
        assertEquals(1, g.enemiesLeft())
        val enemy = g.enemies[0]
        val startX = enemy.x
        val startY = enemy.y
        assertTrue(g.fire())
        assertEquals(DoomGame.ENEMY_HP, enemy.hp)
        assertEquals(1, g.enemiesLeft())
        assertEquals(DoomGame.START_AMMO - 1, g.ammo)
        repeat(40) { g.step() }
        assertEquals(startX, enemy.x, 0.0001f)
        assertEquals(startY, enemy.y, 0.0001f)
        assertEquals(DoomGame.START_HEALTH, g.health)
    }

    @Test
    fun demonsApproachAttackAndCanKillThePlayer() {
        val rows = emptyMap().toMutableList()
        rows[2] = "#P...E.....#"
        val g = gameWith(rows, seed = 3)
        val enemy = g.enemies[0]
        val startDistance = sqrt(
            (enemy.x - g.playerX) * (enemy.x - g.playerX) + (enemy.y - g.playerY) * (enemy.y - g.playerY)
        )
        g.step()
        val afterOneTick = sqrt(
            (enemy.x - g.playerX) * (enemy.x - g.playerX) + (enemy.y - g.playerY) * (enemy.y - g.playerY)
        )
        assertTrue(afterOneTick < startDistance)

        var damaged = false
        repeat(300) {
            g.step()
            if (g.health < DoomGame.START_HEALTH) damaged = true
        }
        assertTrue("enemy never attacked", damaged)
        assertTrue("player should be dead after enough attacks", g.finished)
        assertFalse(g.won)
        assertEquals(0, g.health)
        // Once finished the game ignores further ticks and input.
        val angle = g.angle
        g.turnRight()
        g.step()
        assertEquals(angle, g.angle, 0.0001f)
    }

    @Test
    fun pickupsAreOnlyCollectedWhenUseful() {
        // Player at (4,2), health crate to the west at (3,2), demon to the east at (8,2).
        val healthRows = emptyMap().toMutableList()
        healthRows[2] = "#..HP...E..#"
        val g = gameWith(healthRows, seed = 2)
        val healthPickup = g.pickups.first { it.kind == DoomGame.PickupKind.HEALTH }
        // Full health: walking over the health crate leaves it there.
        g.moveBackward()
        assertFalse(healthPickup.taken)
        assertEquals(DoomGame.START_HEALTH, g.health)

        // Let the demon hurt us, then walk back over the crate to heal.
        for (i in 0 until 400) {
            if (g.health < DoomGame.MAX_HEALTH) break
            g.step()
        }
        val hurtHealth = g.health
        assertTrue(hurtHealth < DoomGame.MAX_HEALTH)
        g.moveBackward()
        g.moveBackward()
        g.moveBackward()
        assertTrue(healthPickup.taken)
        assertTrue(g.health > hurtHealth)
    }

    @Test
    fun ammoCrateRefillsAfterShooting() {
        // Player at (4,2) facing east; ammo crate behind at (3,2); empty corridor ahead.
        val rows = emptyMap().toMutableList()
        rows[2] = "#..AP......#"
        val g = gameWith(rows)
        val ammoPickup = g.pickups.first { it.kind == DoomGame.PickupKind.AMMO }
        repeat(5) { g.fire() }
        assertEquals(DoomGame.START_AMMO - 5, g.ammo)
        g.moveBackward()
        while (!ammoPickup.taken) g.moveBackward()
        assertEquals(DoomGame.START_AMMO - 5 + DoomGame.AMMO_PICKUP, g.ammo)
        assertTrue(ammoPickup.taken)
    }

    @Test
    fun exitIsLockedUntilDemonsAreClearedThenAdvancesAndWins() {
        // Two tiny maps: exit before a demon in the first, a clear path to the exit in the second.
        val first = emptyMap("#P.X.E.....#")
        val second = emptyMap("#P..X......#")
        val g = DoomGame(32, 32, Random(1), levels = listOf(first, second))
        // Walk onto the exit while the demon is alive: nothing happens.
        while (!g.isAtExit()) {
            assertTrue(g.moveForward())
        }
        assertEquals(1, g.level)
        assertFalse(g.finished)
        assertTrue(g.enemiesLeft() > 0)

        // Kill the demon while standing on the exit: the map now advances.
        assertTrue(g.fire())
        assertTrue(g.fire())
        assertEquals(0, g.enemiesLeft())
        assertEquals(1, g.levelsCleared)
        assertEquals(2, g.level)
        assertFalse(g.finished)
        assertFalse(g.won)

        // Walk onto the second exit with no demons left: the run is won.
        while (!g.isAtExit()) {
            assertTrue(g.moveForward())
        }
        assertEquals(2, g.levelsCleared)
        assertTrue(g.finished)
        assertTrue(g.won)
    }

    @Test
    fun levelTransitionCarriesHealthAmmoAndKills() {
        val first = listOf(
            "############",
            "#P.E.X.....#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "############",
        )
        val second = listOf(
            "############",
            "#P....X....#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "#..........#",
            "############",
        )
        val g = DoomGame(32, 32, Random(1), levels = listOf(first, second))
        g.fire()
        g.fire()
        assertEquals(1, g.kills)
        val ammoAfterKills = g.ammo
        assertTrue(g.moveForward())
        // Walk onto the first exit at x=5; the next map must start with the carried stats.
        while (g.level == 1) assertTrue(g.moveForward())
        assertEquals(2, g.level)
        assertEquals(1, g.levelsCleared)
        assertEquals(1, g.kills)
        assertEquals(ammoAfterKills, g.ammo)
        assertFalse(g.finished)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPanelSmallerThanTwelve() {
        DoomGame(10, 10, Random(1))
    }
}
