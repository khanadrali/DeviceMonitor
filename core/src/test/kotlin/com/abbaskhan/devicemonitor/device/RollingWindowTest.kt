package com.abbaskhan.devicemonitor.device

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RollingWindowTest {

    @Test
    fun `empty window has no statistics`() {
        assertNull(RollingWindow().stats(0))
    }

    @Test
    fun `single value`() {
        val w = RollingWindow()
        w.add(51.7, 0)
        assertEquals(WindowStats(51.7, 51.7, 51.7, 1), w.stats(0))
    }

    @Test
    fun `min max and average of several values`() {
        val w = RollingWindow()
        w.add(50.0, 0)
        w.add(51.0, 20)
        w.add(49.0, 40)
        assertEquals(WindowStats(49.0, 51.0, 50.0, 3), w.stats(40))
    }

    @Test
    fun `average is exact and does not drift`() {
        val w = RollingWindow()
        repeat(10) { w.add(0.1, it.toLong()) }
        assertEquals(0.1, w.stats(10)!!.avg)
    }

    @Test
    fun `old values expire`() {
        val w = RollingWindow()
        w.add(10.0, 0)
        w.add(20.0, 20_000)
        assertEquals(WindowStats(20.0, 20.0, 20.0, 1), w.stats(31_000))
    }

    @Test
    fun `a value exactly one window old is outside`() {
        val w = RollingWindow()
        w.add(5.0, 0)
        assertNotNull(w.stats(29_999))
        assertNull(w.stats(30_000))
    }

    @Test
    fun `minimum and maximum move on when the extreme value expires`() {
        val w = RollingWindow()
        w.add(40.0, 0)       // minimum, expires first
        w.add(60.0, 10_000)  // maximum
        w.add(45.0, 20_000)
        val s = w.stats(25_000)!!
        assertEquals(40.0, s.min)
        assertEquals(60.0, s.max)
        val later = w.stats(31_000)!!     // 40.0 expired
        assertEquals(45.0, later.min)
        assertEquals(60.0, later.max)
        val last = w.stats(41_000)!!      // 60.0 expired too
        assertEquals(45.0, last.min)
        assertEquals(45.0, last.max)
    }

    @Test
    fun `equal values are handled when the older one expires`() {
        val w = RollingWindow()
        w.add(50.0, 0)
        w.add(50.0, 1_000)
        assertEquals(WindowStats(50.0, 50.0, 50.0, 1), w.stats(30_500))
    }

    @Test
    fun `window becomes empty again when no data arrives`() {
        val w = RollingWindow()
        w.add(50.0, 0)
        assertNull(w.stats(60_000))
    }

    @Test
    fun `memory stays bounded over a long run`() {
        val w = RollingWindow()
        for (i in 0 until 100_000) w.add(50.0 + (i % 7) / 10.0, i * 20L)
        assertEquals(1_500, w.size) // 30 s at 50 values per second
    }

    @Test
    fun `clear empties the window`() {
        val w = RollingWindow()
        w.add(50.0, 0)
        w.clear()
        assertNull(w.stats(0))
        assertEquals(0, w.size)
    }

    @Test
    fun `matches a simple recalculation on random data`() {
        val random = Random(3)
        val w = RollingWindow()
        val all = ArrayList<Pair<Long, Long>>() // (time, tenths)
        var now = 0L
        repeat(5_000) { i ->
            now += random.nextLong(1, 50)
            val tenths = random.nextLong(300, 700)
            w.add(tenths / 10.0, now)
            all += now to tenths
            if (i % 100 == 0) {
                val inside = all.filter { it.first > now - 30_000 }.map { it.second }
                val s = w.stats(now)!!
                assertEquals(inside.min() / 10.0, s.min)
                assertEquals(inside.max() / 10.0, s.max)
                assertEquals(inside.sum().toDouble() / (10.0 * inside.size), s.avg, 1e-9)
                assertEquals(inside.size, s.count)
            }
        }
    }
}
