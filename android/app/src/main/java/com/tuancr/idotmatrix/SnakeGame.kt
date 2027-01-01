package com.tuancr.idotmatrix

import kotlin.random.Random

/**
 * Snake logic and frame production for live rendering on the panel (see
 * `android/GAME-RENDERING.md`). Pure Kotlin — no Android types — so the unit
 * tests cover it without a device. The frame is a row-major ARGB pixel array
 * at panel size; the border ring is lethal scenery drawn by [frame].
 */
class SnakeGame(
    val width: Int,
    val height: Int,
    private val random: Random = Random.Default,
    initialFood: Point? = null,
) {
    enum class Direction(val dx: Int, val dy: Int) {
        UP(0, -1), DOWN(0, 1), LEFT(-1, 0), RIGHT(1, 0);

        fun opposite(): Direction = when (this) {
            UP -> DOWN
            DOWN -> UP
            LEFT -> RIGHT
            RIGHT -> LEFT
        }
    }

    data class Point(val x: Int, val y: Int)

    /** Head first. */
    val body: ArrayDeque<Point> = ArrayDeque<Point>().apply {
        val cx = width / 2
        val cy = height / 2
        add(Point(cx, cy))
        add(Point(cx - 1, cy))
        add(Point(cx - 2, cy))
        add(Point(cx - 3, cy))
    }

    var direction: Direction = Direction.RIGHT
        private set

    var food: Point = initialFood ?: placeFood()
        private set

    var score: Int = 0
        private set

    var alive: Boolean = true
        private set

    var won: Boolean = false
        private set

    private val pending = mutableListOf<Direction>()

    init {
        require(width >= 8 && height >= 8) { "Snake needs at least an 8x8 panel, got ${width}x$height" }
    }

    /** Input only queues a turn; [step] applies at most one per tick, so two quick taps can never reverse into the neck. */
    fun queueDirection(next: Direction) {
        val last = pending.lastOrNull() ?: direction
        if (next == last || next == last.opposite()) return
        if (pending.size >= 3) pending.removeAt(0)
        pending.add(next)
    }

    /** Logic tick interval: starts at 150 ms and tightens as the snake grows, floor 70 ms. */
    fun tickMs(): Long = (150L - score * 4L).coerceAtLeast(70L)

    fun step() {
        if (!alive || won) return
        if (pending.isNotEmpty()) direction = pending.removeAt(0)
        val head = Point(body.first().x + direction.dx, body.first().y + direction.dy)
        // The grey border ring is lethal: the playable field is inset by one pixel.
        if (head.x < 1 || head.x >= width - 1 || head.y < 1 || head.y >= height - 1) {
            alive = false
            return
        }
        val eats = head == food
        // The tail cell vacates this tick unless eating, so moving into it is legal.
        val collides = if (eats) head in body else body.dropLast(1).contains(head)
        if (collides) {
            alive = false
            return
        }
        body.addFirst(head)
        if (eats) {
            score++
            if (body.size >= (width - 2) * (height - 2)) {
                won = true
            } else {
                food = placeFood()
            }
        } else {
            body.removeLast()
        }
    }

    private fun placeFood(): Point {
        val occupied = body.toSet()
        val cells = mutableListOf<Point>()
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val p = Point(x, y)
                if (p !in occupied) cells.add(p)
            }
        }
        if (cells.isEmpty()) {
            won = true
            return body.first()
        }
        return cells[random.nextInt(cells.size)]
    }

    /** Row-major ARGB frame: black field, grey lethal border, green body, yellow head, red food. */
    fun frame(): IntArray {
        val px = IntArray(width * height) { BLACK }
        for (x in 0 until width) {
            px[x] = BORDER
            px[(height - 1) * width + x] = BORDER
        }
        for (y in 0 until height) {
            px[y * width] = BORDER
            px[y * width + width - 1] = BORDER
        }
        px[food.y * width + food.x] = FOOD
        body.forEachIndexed { index, p ->
            px[p.y * width + p.x] = if (index == 0) {
                if (alive) HEAD else DEAD
            } else {
                BODY
            }
        }
        return px
    }

    companion object {
        val BLACK: Int = 0xFF000000.toInt()
        val BORDER: Int = 0xFF8A8A8A.toInt()
        val BODY: Int = 0xFF00E676.toInt()
        val HEAD: Int = 0xFFFFFF00.toInt()
        val FOOD: Int = 0xFFFF1744.toInt()
        val DEAD: Int = 0xFFB71C1C.toInt()
    }
}

/**
 * Frame diffing for live panel rendering: changed pixels grouped by colour
 * (disappeared pixels become black, i.e. erase). One graffiti command carries
 * one colour, so the group count is the per-frame command budget. A null
 * [previous] means "nothing known on the panel" and diffs the whole frame.
 */
object GameDiff {
    fun diff(
        previous: IntArray?,
        next: IntArray,
        width: Int,
        height: Int,
    ): Map<Int, List<Pair<Int, Int>>> {
        require(next.size == width * height) { "frame has ${next.size} pixels, expected ${width * height}" }
        if (previous != null) {
            require(previous.size == next.size) { "previous frame has ${previous.size} pixels, expected ${next.size}" }
        }
        val groups = linkedMapOf<Int, MutableList<Pair<Int, Int>>>()
        for (i in next.indices) {
            val color = next[i]
            if (previous == null || previous[i] != color) {
                groups.getOrPut(color) { mutableListOf() }.add(i % width to i / width)
            }
        }
        return groups
    }
}

/**
 * Tracks what the panel is known to show during a live game.
 *
 * - Fresh game / after leaving: [begin] asks for a fullscreen clear and diffs against black.
 * - A fully acknowledged frame becomes [previous]; the next frame is only its diff.
 * - A failed or dropped frame discards [previous] without a clear, so the next
 *   [GameDiff.diff] gets a null baseline and resends the whole frame (resync).
 */
class LiveFrameState {
    data class Plan(val clear: Boolean, val baseline: IntArray?)

    var previous: IntArray? = null
        private set
    var clearPending: Boolean = true
        private set
    var everSent: Boolean = false
        private set

    fun reset() {
        previous = null
        clearPending = true
        everSent = false
    }

    fun begin(frameSize: Int, black: Int): Plan {
        val clear = clearPending && previous == null
        val baseline = previous ?: if (clear) IntArray(frameSize) { black } else null
        return Plan(clear, baseline)
    }

    fun onSent(frame: IntArray) {
        previous = frame
        clearPending = false
        everSent = true
    }

    fun onFailed() {
        previous = null
        clearPending = false
    }
}
