package com.tuancr.idotmatrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PongGameTest {

    private fun game(
        seed: Int = 1,
        targetScore: Int = PongGame.DEFAULT_TARGET_SCORE,
        ballStart: PongGame.Point? = null,
        ballVelocity: PongGame.Point? = null,
    ) = PongGame(32, 32, Random(seed), targetScore, ballStart, ballVelocity)

    @Test
    fun initialState() {
        val g = game()
        assertEquals(12, g.playerY)
        assertEquals(12, g.aiY)
        assertEquals(15, g.ballX)
        assertEquals(15, g.ballY)
        assertTrue(g.ballVx == -1 || g.ballVx == 1)
        assertTrue(g.ballVy in -1..1)
        assertEquals(0, g.playerScore)
        assertEquals(0, g.aiScore)
        assertFalse(g.finished)
    }

    @Test
    fun ballMovesAndBouncesOffTopWall() {
        val g = game(ballStart = PongGame.Point(10, 1), ballVelocity = PongGame.Point(-1, -1))
        g.step()
        assertEquals(9, g.ballX)
        assertEquals(0, g.ballY)
        g.step()
        assertEquals(8, g.ballX)
        assertEquals(0, g.ballY)
        assertEquals(1, g.ballVy)
    }

    @Test
    fun playerPaddleBounceInMiddleSendsBallStraight() {
        val g = game(ballStart = PongGame.Point(4, 15), ballVelocity = PongGame.Point(-1, 0))
        g.step()
        g.step()
        assertEquals(1, g.ballVx)
        assertEquals(0, g.ballVy)
        assertEquals(2, g.ballX)
        g.step()
        assertEquals(3, g.ballX)
    }

    @Test
    fun playerPaddleBounceAtTopSendsBallUp() {
        val g = game(ballStart = PongGame.Point(4, 12), ballVelocity = PongGame.Point(-1, 0))
        g.step()
        g.step()
        assertEquals(1, g.ballVx)
        assertEquals(-1, g.ballVy)
    }

    @Test
    fun aiPaddleBounceAtBottomSendsBallDown() {
        val g = game(ballStart = PongGame.Point(26, 19), ballVelocity = PongGame.Point(1, 0))
        g.step()
        g.step()
        assertEquals(-1, g.ballVx)
        assertEquals(28, g.ballX)
        assertEquals(1, g.ballVy)
    }

    @Test
    fun missingPlayerSideScoresForAiAndServesTowardsPlayer() {
        val g = game(ballStart = PongGame.Point(3, 0), ballVelocity = PongGame.Point(-1, 0))
        repeat(4) { g.step() }
        assertEquals(1, g.aiScore)
        assertEquals(0, g.playerScore)
        assertEquals(15, g.ballX)
        assertEquals(15, g.ballY)
        assertEquals(-1, g.ballVx)
    }

    @Test
    fun missingAiSideScoresForPlayerAndServesTowardsAi() {
        val g = game(ballStart = PongGame.Point(28, 0), ballVelocity = PongGame.Point(1, 0))
        repeat(3) { g.step() }
        assertEquals(1, g.playerScore)
        assertEquals(0, g.aiScore)
        assertEquals(15, g.ballX)
        assertEquals(1, g.ballVx)
    }

    @Test
    fun matchEndsAtTargetScore() {
        val g = game(
            targetScore = 1,
            ballStart = PongGame.Point(3, 0),
            ballVelocity = PongGame.Point(-1, 0),
        )
        repeat(4) { g.step() }
        assertTrue(g.finished)
        assertFalse(g.playerWon)
        val ballX = g.ballX
        val playerY = g.playerY
        g.step()
        g.movePlayer(3)
        assertEquals(ballX, g.ballX)
        assertEquals(playerY, g.playerY)
    }

    @Test
    fun playerPaddleIsClampedToPanel() {
        val g = game()
        g.movePlayer(-100)
        assertEquals(0, g.playerY)
        g.movePlayer(100)
        assertEquals(32 - PongGame.PADDLE_HEIGHT, g.playerY)
    }

    @Test
    fun aiTracksBallComingTowardsItAndHoldsCentreOtherwise() {
        val towards = game(ballStart = PongGame.Point(15, 5), ballVelocity = PongGame.Point(1, -1))
        towards.step()
        assertEquals(11, towards.aiY)

        val away = game(ballStart = PongGame.Point(15, 15), ballVelocity = PongGame.Point(-1, 0))
        away.step()
        assertEquals(12, away.aiY)
    }

    @Test
    fun frameHasPaddlesBallAndDashedCentre() {
        val g = game(ballStart = PongGame.Point(10, 10), ballVelocity = PongGame.Point(1, 1))
        val frame = g.frame()
        assertEquals(32 * 32, frame.size)
        assertEquals(PongGame.PLAYER, frame[12 * 32 + 1])
        assertEquals(PongGame.AI, frame[12 * 32 + 30])
        assertEquals(PongGame.BALL, frame[10 * 32 + 10])
        assertEquals(PongGame.BALL, frame[11 * 32 + 11])
        assertEquals(PongGame.CENTRE, frame[0 * 32 + 16])
        assertEquals(PongGame.BLACK, frame[1 * 32 + 16])
        assertEquals(PongGame.BLACK, frame[5 * 32 + 5])
    }
}
