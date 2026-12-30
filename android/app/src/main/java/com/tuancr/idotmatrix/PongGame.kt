package com.tuancr.idotmatrix

import kotlin.math.abs
import kotlin.random.Random

/**
 * Pong logic and frame production for live rendering on the panel (see
 * `android/GAME-RENDERING.md`). Pure Kotlin — no Android types — so the unit
 * tests cover it without a device, like [SnakeGame].
 *
 * Layout proven on a real 32x32 panel: 2x2 white ball, 1x7 paddles (player
 * cyan on the left at x=1, AI magenta on the right), dashed centre line.
 * One logic step moves the ball a single pixel, so a frame touches at most
 * four colour groups (erase + ball + the two paddles) — about 90-120 ms of
 * acked BLE writes, inside the measured budget.
 *
 * The player paddle is on the left; input only moves it ([movePlayer]), all
 * motion happens in [step]. The AI tracks the ball at one pixel per tick
 * while the ball travels towards it and drifts back to centre otherwise,
 * which keeps angled shots beatable. First to [targetScore] takes the match.
 */
class PongGame(
    val width: Int,
    val height: Int,
    private val random: Random = Random.Default,
    val targetScore: Int = DEFAULT_TARGET_SCORE,
    ballStart: Point? = null,
    ballVelocity: Point? = null,
) {
    data class Point(val x: Int, val y: Int)

    /** Top edge of the player's paddle (left, x = [PLAYER_X]). */
    var playerY: Int = (height - PADDLE_HEIGHT) / 2
        private set

    /** Top edge of the AI paddle (right). */
    var aiY: Int = (height - PADDLE_HEIGHT) / 2
        private set

    /** Ball top-left corner; the ball is [BALL_SIZE] x [BALL_SIZE] pixels. */
    var ballX: Int = ballStart?.x ?: (width - BALL_SIZE) / 2
        private set

    var ballY: Int = ballStart?.y ?: (height - BALL_SIZE) / 2
        private set

    /** Horizontal ball velocity: -1 (towards the player) or +1 (towards the AI). */
    var ballVx: Int = ballVelocity?.x ?: if (random.nextBoolean()) 1 else -1
        private set

    /** Vertical ball velocity: -1, 0 or +1, set by where the ball hits a paddle. */
    var ballVy: Int = ballVelocity?.y ?: random.nextInt(3) - 1
        private set

    var playerScore: Int = 0
        private set

    var aiScore: Int = 0
        private set

    var finished: Boolean = false
        private set

    /** Meaningful only once [finished] is true. */
    var playerWon: Boolean = false
        private set

    init {
        require(width >= 10 && height >= PADDLE_HEIGHT + 2) {
            "Pong needs at least a 10x${PADDLE_HEIGHT + 2} panel, got ${width}x$height"
        }
        require(targetScore >= 1) { "Pong target score must be at least 1, got $targetScore" }
    }

    /** X of the player's paddle column. */
    val playerX: Int = PLAYER_X

    /** X of the AI paddle column. */
    val aiX: Int = width - 2

    /** Tick interval: a frame costs roughly 3-4 acked commands (~90-120 ms). */
    fun tickMs(): Long = TICK_MS

    /** Moves the player paddle, clamped to the panel. Safe to call any time. */
    fun movePlayer(dy: Int) {
        if (finished) return
        playerY = (playerY + dy).coerceIn(0, height - PADDLE_HEIGHT)
    }

    fun step() {
        if (finished) return
        moveAi()
        ballX += ballVx
        ballY += ballVy
        // Top/bottom walls: the ball is BALL_SIZE tall.
        if (ballY < 0) {
            ballY = 0
            ballVy = 1
        } else if (ballY + BALL_SIZE > height) {
            ballY = height - BALL_SIZE
            ballVy = -1
        }
        if (ballVx < 0 && ballX <= PLAYER_X + 1 && ballX >= PLAYER_X && overlaps(playerY)) {
            ballVx = 1
            ballX = PLAYER_X + 1
            ballVy = vyForHit(playerY)
        } else if (ballVx > 0 && ballX + BALL_SIZE - 1 >= aiX - 1 && ballX + BALL_SIZE - 1 <= aiX && overlaps(aiY)) {
            ballVx = -1
            ballX = aiX - BALL_SIZE
            ballVy = vyForHit(aiY)
        }
        // Scoring: the ball has fully passed a paddle line. The serve goes
        // towards the player who just conceded, so they get the first hit.
        if (ballX + BALL_SIZE - 1 < PLAYER_X) {
            aiScore++
            if (aiScore >= targetScore) finish(playerWon = false) else serve(vx = -1)
        } else if (ballX > aiX) {
            playerScore++
            if (playerScore >= targetScore) finish(playerWon = true) else serve(vx = 1)
        }
    }

    private fun finish(playerWon: Boolean) {
        finished = true
        this.playerWon = playerWon
    }

    private fun serve(vx: Int) {
        ballX = (width - BALL_SIZE) / 2
        ballY = (height - BALL_SIZE) / 2
        ballVx = vx
        ballVy = random.nextInt(3) - 1
    }

    /** Does the ball's row span overlap a paddle whose top edge is [paddleY]? */
    private fun overlaps(paddleY: Int): Boolean =
        ballY + BALL_SIZE - 1 >= paddleY && ballY <= paddleY + PADDLE_HEIGHT - 1

    /** Hitting the outer thirds of a paddle sends the ball diagonally that way. */
    private fun vyForHit(paddleY: Int): Int = when {
        ballY < paddleY + PADDLE_HEIGHT / 3 -> -1
        ballY + BALL_SIZE - 1 > paddleY + PADDLE_HEIGHT - 1 - PADDLE_HEIGHT / 3 -> 1
        else -> 0
    }

    private fun moveAi() {
        val targetCentre = if (ballVx > 0) ballY + BALL_SIZE / 2 else height / 2
        val aiCentre = aiY + PADDLE_HEIGHT / 2
        val diff = targetCentre - aiCentre
        if (abs(diff) > 1) {
            aiY = (aiY + if (diff > 0) 1 else -1).coerceIn(0, height - PADDLE_HEIGHT)
        }
    }

    /** Row-major ARGB frame: black field, grey dashed centre, cyan/magenta paddles, white ball. */
    fun frame(): IntArray {
        val px = IntArray(width * height) { BLACK }
        val centreX = width / 2
        var y = 0
        while (y < height) {
            px[y * width + centreX] = CENTRE
            y += 2
        }
        for (row in playerY until playerY + PADDLE_HEIGHT) {
            px[row * width + playerX] = PLAYER
            px[row * width + aiX] = AI
        }
        // Clipped: on the finishing tick the ball can sit half off-panel.
        for (by in ballY until ballY + BALL_SIZE) {
            if (by !in 0 until height) continue
            for (bx in ballX until ballX + BALL_SIZE) {
                if (bx in 0 until width) px[by * width + bx] = BALL
            }
        }
        return px
    }

    companion object {
        const val PADDLE_HEIGHT: Int = 7
        const val BALL_SIZE: Int = 2
        const val PLAYER_X: Int = 1
        const val DEFAULT_TARGET_SCORE: Int = 7
        const val TICK_MS: Long = 90L

        val BLACK: Int = 0xFF000000.toInt()
        val CENTRE: Int = 0xFF8A8A8A.toInt()
        val PLAYER: Int = 0xFF00B0FF.toInt()
        val AI: Int = 0xFFFF4081.toInt()
        val BALL: Int = 0xFFFFFFFF.toInt()
    }
}
