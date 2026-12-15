package com.codm.assist.inject

interface Injector {
    fun down(id: Int, x: Float, y: Float)
    fun move(id: Int, x: Float, y: Float)
    fun up(id: Int)
    fun pulseDrag(id: Int, startX: Float, startY: Float, dx: Float, dy: Float, durationMs: Long = 12L) {
        down(id, startX, startY)
        move(id, startX + dx, startY + dy)
        up(id)
    }
    fun isReady(): Boolean
    fun backendName(): String
    fun release()

    companion object {
        const val SLOT_AIM = 0
        const val SLOT_FIRE = 1
    }
}
