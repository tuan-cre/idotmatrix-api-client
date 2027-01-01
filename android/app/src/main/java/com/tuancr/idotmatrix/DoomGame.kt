package com.tuancr.idotmatrix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

/**
 * A compact Doom-style raycasting FPS for the LED matrix (see
 * `android/GAME-RENDERING.md`). Pure Kotlin — no Android types — so the unit
 * tests run on the JVM like the other games.
 *
 * The renderer uses a deliberately tiny palette (ceiling, floor, two wall
 * shades, red/yellow/green/cyan markers, black, white) so a frame stays
 * within a handful of colour groups on the live pixel-diff channel. Walls use
 * a coarse two-tone panel texture and distance shading; ceiling, floor, HUD
 * and gun are static while the player turns, so only the wall/enemy/item
 * pixels need to be sent after the first frame.
 *
 * Controls: move forward/back, turn left/right and fire. Demons wake up when
 * they can see the player, walk closer and attack in melee range; clearing
 * all of them unlocks the cyan exit, which leads to the next of the three
 * hand-built maps. Health crosses and ammo crates are collected by walking
 * over them.
 */
class DoomGame(
    val width: Int,
    val height: Int,
    private val random: Random = Random.Default,
    startLevel: Int = 0,
    private val levels: List<List<String>> = DEFAULT_LEVELS,
) {
    data class Enemy(
        var x: Float,
        var y: Float,
        var hp: Int = ENEMY_HP,
        var alive: Boolean = true,
        var cooldown: Int = 0,
        var hitFlash: Int = 0,
    )

    enum class PickupKind { HEALTH, AMMO }

    data class Pickup(
        val x: Float,
        val y: Float,
        val kind: PickupKind,
        var taken: Boolean = false,
    )

    private data class ProjectedSprite(
        val depth: Float,
        val left: Int,
        val top: Int,
        val spriteW: Int,
        val spriteH: Int,
        val color: Int,
    )

    private var mapRows: List<String> = emptyList()

    var levelIndex: Int = startLevel.coerceIn(0, levels.lastIndex)
        private set

    /** 1-based map number shown in the UI. */
    val level: Int get() = levelIndex + 1
    val levelCount: Int get() = levels.size

    var playerX: Float = 0f
        private set
    var playerY: Float = 0f
        private set
    var angle: Float = 0f
        private set
    var health: Int = START_HEALTH
        private set
    var ammo: Int = START_AMMO
        private set

    /** Demons killed across the whole run. */
    var kills: Int = 0
        private set
    var shotsFired: Int = 0
        private set
    var levelsCleared: Int = 0
        private set

    var finished: Boolean = false
        private set
    var won: Boolean = false
        private set

    /** One-frame visual feedback for the gun and damage border. */
    var muzzleFlash: Boolean = false
        private set
    var hurtFlash: Boolean = false
        private set

    val enemies: MutableList<Enemy> = mutableListOf()
    val pickups: MutableList<Pickup> = mutableListOf()
    var exitTileX: Int = -1
        private set
    var exitTileY: Int = -1
        private set

    init {
        require(width >= 12 && height >= 12) {
            "Doom needs at least a 12x12 panel, got ${width}x$height"
        }
        require(levels.isNotEmpty()) { "Doom needs at least one level" }
        loadLevel(levelIndex)
    }

    /** Tick interval for enemy AI and ambience; player actions render immediately. */
    fun tickMs(): Long = TICK_MS

    fun enemiesLeft(): Int = enemies.count { it.alive }

    /** True when the player is standing on the exit tile with every demon cleared. */
    fun isAtExit(): Boolean =
        floor(playerX).toInt() == exitTileX && floor(playerY).toInt() == exitTileY

    /** Row-major ARGB frame at panel size: raycast view, sprites, weapon, HUD and damage flash. */
    fun frame(): IntArray {
        val px = IntArray(width * height) { BLACK }
        val hudH = max(3, height / 6)
        val viewH = height - hudH
        val horizon = viewH / 2

        for (y in 0 until viewH) {
            val color = if (y < horizon) CEILING else FLOOR
            val row = y * width
            for (x in 0 until width) px[row + x] = color
        }

        val dirX = cos(angle)
        val dirY = sin(angle)
        val planeLen = tan(FOV_RADIANS / 2f)
        val planeX = -dirY * planeLen
        val planeY = dirX * planeLen
        val focal = (width / 2f) / planeLen
        val zbuf = FloatArray(width)

        // Wall raycasting, one column at a time.
        for (x in 0 until width) {
            val cameraX = ((x + 0.5f) / width) * 2f - 1f
            val rayX = dirX + planeX * cameraX
            val rayY = dirY + planeY * cameraX
            var mapX = floor(playerX).toInt()
            var mapY = floor(playerY).toInt()
            val deltaX = if (abs(rayX) < 1e-6f) 1e6f else abs(1f / rayX)
            val deltaY = if (abs(rayY) < 1e-6f) 1e6f else abs(1f / rayY)
            var stepX: Int
            var sideDistX: Float
            if (rayX < 0f) {
                stepX = -1
                sideDistX = (playerX - mapX) * deltaX
            } else {
                stepX = 1
                sideDistX = (mapX + 1f - playerX) * deltaX
            }
            var stepY: Int
            var sideDistY: Float
            if (rayY < 0f) {
                stepY = -1
                sideDistY = (playerY - mapY) * deltaY
            } else {
                stepY = 1
                sideDistY = (mapY + 1f - playerY) * deltaY
            }
            var side = 0
            var guard = 0
            while (guard++ < 64) {
                if (sideDistX < sideDistY) {
                    sideDistX += deltaX
                    mapX += stepX
                    side = 0
                } else {
                    sideDistY += deltaY
                    mapY += stepY
                    side = 1
                }
                if (isWall(mapX, mapY)) break
            }
            var perp = if (side == 0) sideDistX - deltaX else sideDistY - deltaY
            if (perp < 0.05f) perp = 0.05f
            zbuf[x] = perp
            val lineHeight = (focal / perp).roundToInt().coerceAtLeast(1)
            val top = horizon - lineHeight / 2
            val bottom = top + lineHeight
            val y0 = max(0, top)
            val y1 = min(viewH - 1, bottom - 1)
            val near = perp < WALL_BRIGHT_DISTANCE
            for (y in y0..y1) {
                val color = if (near && (y % 4 != 3) && (x % 5 != 0)) WALL_BRIGHT else WALL_DARK
                px[y * width + x] = color
            }
        }

        // Sprites: demons, pickups and the exit portal, sorted far to near.
        val sprites = mutableListOf<ProjectedSprite>()
        fun addSprite(worldX: Float, worldY: Float, color: Int, sizeFactor: Float, aspect: Float) {
            val rx = worldX - playerX
            val ry = worldY - playerY
            val depth = rx * dirX + ry * dirY
            if (depth <= SPRITE_NEAR) return
            val lateral = -rx * dirY + ry * dirX
            val screenX = width / 2f * (1f + (lateral / planeLen) / depth)
            val spriteH = max(1, (focal * sizeFactor / depth).roundToInt())
            val spriteW = max(1, (spriteH * aspect).roundToInt())
            val left = (screenX - spriteW / 2f).roundToInt()
            val feetY = horizon + (focal * 0.5f / depth)
            val top = (feetY - spriteH).roundToInt()
            sprites.add(ProjectedSprite(depth, left, top, spriteW, spriteH, color))
        }
        for (e in enemies) {
            if (e.alive) {
                addSprite(e.x, e.y, if (e.hitFlash > 0) YELLOW else RED, 0.65f, 0.75f)
            }
        }
        for (p in pickups) {
            if (p.taken) continue
            when (p.kind) {
                PickupKind.HEALTH -> addSprite(p.x, p.y, GREEN, 0.34f, 1.0f)
                PickupKind.AMMO -> addSprite(p.x, p.y, YELLOW, 0.30f, 0.85f)
            }
        }
        if (exitTileX >= 0) {
            addSprite(exitTileX + 0.5f, exitTileY + 0.5f, CYAN, 0.9f, 0.55f)
        }
        for (s in sprites.sortedByDescending { it.depth }) {
            for (dy in 0 until s.spriteH) {
                val y = s.top + dy
                if (y !in 0 until viewH) continue
                val row = y * width
                for (dx in 0 until s.spriteW) {
                    val x = s.left + dx
                    if (x !in 0 until width) continue
                    if (s.depth < zbuf[x]) px[row + x] = s.color
                }
            }
        }

        // Crosshair is fixed in the centre of the viewport.
        val crossX = width / 2
        val crossY = horizon
        if (crossX in 0 until width && crossY in 0 until viewH) {
            px[crossY * width + crossX] = WHITE
        }

        // First-person gun at the bottom centre with a one-frame muzzle flash.
        val gunH = max(3, viewH / 4)
        val gunW = max(3, width / 8)
        val gunX = width / 2 - gunW / 2
        val gunY = viewH - gunH
        for (y in gunY until viewH) {
            for (x in gunX until gunX + gunW) {
                if (x !in 0 until width || y !in 0 until viewH) continue
                val edge = x == gunX || x == gunX + gunW - 1 || y == gunY
                px[y * width + x] = if (edge) WALL_DARK else WALL_BRIGHT
            }
        }
        if (muzzleFlash) {
            val flashH = max(1, gunH / 3)
            val flashW = max(2, gunW)
            val fx = width / 2 - flashW / 2
            for (dy in 0 until flashH) {
                for (dx in 0 until flashW) {
                    val x = fx + dx
                    val y = gunY - 1 - dy
                    if (x in 0 until width && y in 0 until viewH) px[y * width + x] = YELLOW
                }
            }
        }

        // Damage flash: top and bottom viewport rows turn red for one frame.
        if (hurtFlash) {
            for (x in 0 until width) {
                px[x] = RED
                px[(viewH - 1) * width + x] = RED
            }
        }

        // Status bar: green/red health bar on the left, yellow ammo bar on the right.
        val hudTop = viewH
        val barMaxW = max(2, width / 2 - 2)
        val barH = if (hudH >= 5) 2 else 1
        val barY = hudTop + 1
        val healthColor = if (health <= 30) RED else GREEN
        val healthW = (health.coerceIn(0, MAX_HEALTH) * barMaxW + MAX_HEALTH - 1) / MAX_HEALTH
        for (dy in 0 until barH) {
            val row = (barY + dy) * width
            for (x in 0 until healthW) px[row + 1 + x] = healthColor
            val ammoW = (ammo.coerceIn(0, AMMO_BAR_MAX) * barMaxW) / AMMO_BAR_MAX
            val ammoStart = width - 1 - barMaxW
            for (x in 0 until ammoW) px[row + ammoStart + x] = YELLOW
        }
        return px
    }

    fun turnLeft() = turn(-TURN_STEP)

    fun turnRight() = turn(TURN_STEP)

    private fun turn(delta: Float) {
        if (finished) return
        muzzleFlash = false
        angle = normalizeAngle(angle + delta)
    }

    /** Walk forward one step; blocked axes slide along walls. */
    fun moveForward(): Boolean = movePlayer(MOVE_STEP)

    fun moveBackward(): Boolean = movePlayer(-MOVE_STEP)

    private fun movePlayer(distance: Float): Boolean {
        if (finished) return false
        muzzleFlash = false
        val dx = cos(angle) * distance
        val dy = sin(angle) * distance
        val oldX = playerX
        val oldY = playerY
        if (dx != 0f && canStand(playerX + dx, playerY)) playerX += dx
        if (dy != 0f && canStand(playerX, playerY + dy)) playerY += dy
        val moved = playerX != oldX || playerY != oldY
        if (moved) {
            collectPickups()
            checkExit()
        }
        return moved
    }

    /** Fires one hitscan shot along the view direction. Returns false when out of ammo. */
    fun fire(): Boolean {
        if (finished || ammo <= 0) return false
        ammo--
        shotsFired++
        muzzleFlash = true
        var target: Enemy? = null
        var bestScore = Float.MAX_VALUE
        for (e in enemies) {
            if (!e.alive) continue
            val rx = e.x - playerX
            val ry = e.y - playerY
            val dist = sqrt(rx * rx + ry * ry)
            if (dist > SHOOT_RANGE || dist < 0.01f) continue
            val diff = abs(normalizeAngle(atan2(ry, rx) - angle))
            if (diff > SHOOT_TOLERANCE) continue
            if (!hasLineOfSight(playerX, playerY, e.x, e.y)) continue
            val score = diff * 4f + dist * 0.15f
            if (score < bestScore) {
                bestScore = score
                target = e
            }
        }
        if (target != null) {
            target.hp -= DAMAGE
            target.hitFlash = 2
            if (target.hp <= 0) {
                target.alive = false
                kills++
            }
        }
        checkExit()
        return true
    }

    /** One ambient tick: clears one-frame flashes, cools down and advances demons. */
    fun step() {
        if (finished) return
        hurtFlash = false
        muzzleFlash = false
        for (e in enemies) {
            if (!e.alive) continue
            if (e.hitFlash > 0) e.hitFlash--
            if (e.cooldown > 0) e.cooldown--
        }
        for (e in enemies) {
            if (finished) break
            if (e.alive) updateEnemy(e)
        }
        if (health <= 0) {
            health = 0
            finished = true
            won = false
        }
    }

    private fun updateEnemy(e: Enemy) {
        val dx = playerX - e.x
        val dy = playerY - e.y
        val dist = sqrt(dx * dx + dy * dy)
        if (dist > ENEMY_SIGHT_RANGE) return
        if (!hasLineOfSight(e.x, e.y, playerX, playerY)) return
        if (dist <= ENEMY_ATTACK_RANGE) {
            if (e.cooldown <= 0) {
                val damage = ENEMY_DAMAGE_MIN + random.nextInt(ENEMY_DAMAGE_MAX - ENEMY_DAMAGE_MIN + 1)
                health = max(0, health - damage)
                hurtFlash = true
                e.cooldown = ENEMY_ATTACK_COOLDOWN
                if (health <= 0) {
                    finished = true
                    won = false
                }
            }
            return
        }
        if (dist <= 0.001f) return
        val nx = e.x + dx / dist * ENEMY_SPEED
        val ny = e.y + dy / dist * ENEMY_SPEED
        if (canEnemyStand(nx, e.y, e)) e.x = nx
        if (canEnemyStand(e.x, ny, e)) e.y = ny
    }

    private fun canEnemyStand(x: Float, y: Float, self: Enemy): Boolean {
        if (!canStand(x, y)) return false
        for (other in enemies) {
            if (other === self || !other.alive) continue
            val dx = other.x - x
            val dy = other.y - y
            if (dx * dx + dy * dy < ENEMY_SEPARATION * ENEMY_SEPARATION) return false
        }
        return true
    }

    private fun canStand(x: Float, y: Float): Boolean {
        val r = BODY_RADIUS
        return !isWall(floor(x - r).toInt(), floor(y - r).toInt()) &&
            !isWall(floor(x + r).toInt(), floor(y - r).toInt()) &&
            !isWall(floor(x - r).toInt(), floor(y + r).toInt()) &&
            !isWall(floor(x + r).toInt(), floor(y + r).toInt())
    }

    private fun isWall(tx: Int, ty: Int): Boolean {
        if (ty !in mapRows.indices) return true
        val row = mapRows[ty]
        if (tx !in row.indices) return true
        return row[tx] == '#'
    }

    private fun tileAt(x: Float, y: Float): Char {
        val tx = floor(x).toInt()
        val ty = floor(y).toInt()
        if (ty !in mapRows.indices) return '#'
        val row = mapRows[ty]
        if (tx !in row.indices) return '#'
        return row[tx]
    }

    private fun collectPickups() {
        for (p in pickups) {
            if (p.taken) continue
            val dx = p.x - playerX
            val dy = p.y - playerY
            if (dx * dx + dy * dy > PICKUP_RADIUS * PICKUP_RADIUS) continue
            when (p.kind) {
                PickupKind.HEALTH -> if (health < MAX_HEALTH) {
                    health = min(MAX_HEALTH, health + HEALTH_PICKUP)
                    p.taken = true
                }
                PickupKind.AMMO -> if (ammo < MAX_AMMO) {
                    ammo = min(MAX_AMMO, ammo + AMMO_PICKUP)
                    p.taken = true
                }
            }
        }
    }

    private fun checkExit() {
        if (!isAtExit()) return
        if (enemies.any { it.alive }) return
        levelsCleared++
        if (levelIndex + 1 < levels.size) {
            levelIndex++
            loadLevel(levelIndex)
        } else {
            won = true
            finished = true
        }
    }

    private fun loadLevel(index: Int) {
        mapRows = levels[index]
        enemies.clear()
        pickups.clear()
        exitTileX = -1
        exitTileY = -1
        var spawnX = 0.5f
        var spawnY = 0.5f
        for (y in mapRows.indices) {
            val row = mapRows[y]
            for (x in row.indices) {
                when (row[x]) {
                    'P' -> {
                        spawnX = x + 0.5f
                        spawnY = y + 0.5f
                    }
                    'E' -> enemies.add(
                        Enemy(
                            x = x + 0.5f,
                            y = y + 0.5f,
                            cooldown = random.nextInt(2, 4),
                        )
                    )
                    'H' -> pickups.add(Pickup(x + 0.5f, y + 0.5f, PickupKind.HEALTH))
                    'A' -> pickups.add(Pickup(x + 0.5f, y + 0.5f, PickupKind.AMMO))
                    'X' -> {
                        exitTileX = x
                        exitTileY = y
                    }
                }
            }
        }
        require(exitTileX >= 0) { "level $index has no exit" }
        playerX = spawnX
        playerY = spawnY
        angle = 0f
        muzzleFlash = false
        hurtFlash = false
    }

    private fun hasLineOfSight(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = sqrt(dx * dx + dy * dy)
        if (dist <= 0.001f) return true
        val steps = max(1, ceil(dist / LOS_STEP).toInt())
        for (i in 1 until steps) {
            val t = i.toFloat() / steps
            if (isWall(floor(x1 + dx * t).toInt(), floor(y1 + dy * t).toInt())) return false
        }
        return true
    }

    private fun normalizeAngle(a: Float): Float {
        var value = a
        while (value > PI) value -= (2.0 * PI).toFloat()
        while (value <= -PI) value += (2.0 * PI).toFloat()
        return value
    }

    /** Test/debug helper: reveals the tile character under a world position. */
    internal fun tileUnderPlayer(): Char = tileAt(playerX, playerY)

    companion object {
        const val TICK_MS: Long = 220L
        const val START_HEALTH: Int = 100
        const val MAX_HEALTH: Int = 100
        const val START_AMMO: Int = 24
        const val MAX_AMMO: Int = 99
        const val HEALTH_PICKUP: Int = 25
        const val AMMO_PICKUP: Int = 8
        const val ENEMY_HP: Int = 30
        const val DAMAGE: Int = 15
        const val AMMO_BAR_MAX: Int = 40

        const val MOVE_STEP: Float = 0.42f
        const val TURN_STEP: Float = 0.26f
        const val BODY_RADIUS: Float = 0.24f
        const val SHOOT_RANGE: Float = 9f
        const val SHOOT_TOLERANCE: Float = 0.22f
        const val PICKUP_RADIUS: Float = 0.55f
        const val ENEMY_SIGHT_RANGE: Float = 8f
        const val ENEMY_ATTACK_RANGE: Float = 1.25f
        const val ENEMY_SPEED: Float = 0.12f
        const val ENEMY_SEPARATION: Float = 0.55f
        const val ENEMY_ATTACK_COOLDOWN: Int = 7
        const val ENEMY_DAMAGE_MIN: Int = 5
        const val ENEMY_DAMAGE_MAX: Int = 10
        const val FOV_RADIANS: Float = 1.15f
        const val WALL_BRIGHT_DISTANCE: Float = 5.5f
        private const val SPRITE_NEAR: Float = 0.18f
        private const val LOS_STEP: Float = 0.08f

        val BLACK: Int = 0xFF000000.toInt()
        val CEILING: Int = 0xFF14213D.toInt()
        val FLOOR: Int = 0xFF3A2A1A.toInt()
        val WALL_BRIGHT: Int = 0xFF8FA3B8.toInt()
        val WALL_DARK: Int = 0xFF4A5A6C.toInt()
        val WHITE: Int = 0xFFFFFFFF.toInt()
        val RED: Int = 0xFFE53935.toInt()
        val GREEN: Int = 0xFF00E676.toInt()
        val YELLOW: Int = 0xFFFFC107.toInt()
        val CYAN: Int = 0xFF00E5FF.toInt()

        /** Every colour [frame] can produce; a test keeps the BLE colour budget honest. */
        val PALETTE: Set<Int> = setOf(
            BLACK, CEILING, FLOOR, WALL_BRIGHT, WALL_DARK, WHITE, RED, GREEN, YELLOW, CYAN,
        )

        /**
         * Three compact 16x16 maps. Symbols: # wall, . floor, P player spawn, E demon,
         * H health pickup, A ammo pickup, X exit portal. All floor tiles are connected
         * to the spawn (verified in DoomGameTest).
         */
        val DEFAULT_LEVELS: List<List<String>> = listOf(
            listOf(
                "################",
                "#P.............#",
                "#....##........#",
                "#....##....E...#",
                "#...........A..#",
                "#..E......##...#",
                "#.........##...#",
                "#....H.........#",
                "#..............#",
                "#...E..........#",
                "#......##......#",
                "#......##...E..#",
                "#..............#",
                "#.........H....#",
                "#X........A....#",
                "################",
            ),
            listOf(
                "################",
                "#P.....#.......#",
                "#......#...E...#",
                "#..##..#...##..#",
                "#..##......##..#",
                "#......#.......#",
                "#..E...#...A...#",
                "#......#.......#",
                "###.####.###.###",
                "#.........#....#",
                "#..##..E..#....#",
                "#..##.....#....#",
                "#......###.....#",
                "#..H...#....E..#",
                "#X.....#...A...#",
                "################",
            ),
            listOf(
                "################",
                "#P....#........#",
                "#.....#...E....#",
                "#..E..#..####..#",
                "#.....#..#..#..#",
                "#.....####..##.#",
                "#............#.#",
                "#..##..E.....#.#",
                "#..##........#.#",
                "#.....#...E....#",
                "#.....#........#",
                "#..H..#..####..#",
                "#..A..#..#..#..#",
                "#.....#..#X.#..#",
                "#..E........E..#",
                "################",
            ),
        )
    }
}
