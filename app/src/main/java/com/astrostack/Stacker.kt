package com.astrostack

import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class Star(val x: Float, val y: Float, val p: Float)

class Sim(val a: Double, val b: Double, val tx: Double, val ty: Double) {
    fun mx(px: Double, py: Double): Double = a * px - b * py + tx
    fun my(px: Double, py: Double): Double = b * px + a * py + ty
    fun shifted(dx: Double, dy: Double): Sim = Sim(a, b, tx + dx, ty + dy)
}

class Frame(val w: Int, val h: Int, val r: FloatArray, val g: FloatArray, val b: FloatArray)

class Preview(val pixels: IntArray, val w: Int, val h: Int)

class Stacker(val w: Int, val h: Int) {
    private val n = w * h
    private val accR = FloatArray(n)
    private val accG = FloatArray(n)
    private val accB = FloatArray(n)
    private val cnt = ShortArray(n)
    private var refStars: List<Star> = emptyList()
    private var last = Sim(1.0, 0.0, 0.0, 0.0)
    var used = 0
    var rejected = 0

    fun add(px: IntArray): String {
        val stars = detectStars(gray(px))
        if (refStars.isEmpty()) {
            if (stars.size < 8) {
                rejected++
                return "only ${stars.size} stars found, skipped"
            }
            refStars = stars
            accumulate(px, last)
            used++
            return "reference frame, ${stars.size} stars"
        }
        val m = estimate(stars)
        if (m == null) {
            rejected++
            return "alignment failed (${stars.size} stars), skipped"
        }
        last = m
        accumulate(px, m)
        used++
        return "aligned, ${stars.size} stars"
    }

    private fun gray(px: IntArray): FloatArray {
        val g = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            g[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        }
        return g
    }

    private fun boxBlur(src: FloatArray, r: Int): FloatArray {
        val tmp = FloatArray(n)
        val out = FloatArray(n)
        val k = (2 * r + 1).toFloat()
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in -r..r) sum += src[row + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / k
                sum += src[row + min(x + r + 1, w - 1)] - src[row + max(x - r, 0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / k
                sum += tmp[min(y + r + 1, h - 1) * w + x] - tmp[max(y - r, 0) * w + x]
            }
        }
        return out
    }

    private fun detectStars(g0: FloatArray): List<Star> {
        val g = boxBlur(g0, 1)
        val bg = boxBlur(g0, 20)
        val d = FloatArray(n)
        for (i in 0 until n) d[i] = g[i] - bg[i]
        val cs = n / 97 + 1
        val smp = FloatArray(cs)
        for (k in 0 until cs) smp[k] = d[min(k * 97, n - 1)]
        smp.sort()
        val med = smp[cs / 2]
        val dev = FloatArray(cs)
        for (k in 0 until cs) dev[k] = abs(smp[k] - med)
        dev.sort()
        val sigma = 1.4826f * dev[cs / 2] + 0.05f
        var result: List<Star> = emptyList()
        for (mult in floatArrayOf(6f, 4.5f, 3.5f)) {
            result = peaks(d, mult * sigma)
            if (result.size >= 20) break
        }
        return result
    }

    private fun peaks(d: FloatArray, thr: Float): List<Star> {
        val found = ArrayList<Star>()
        for (y in 3 until h - 3) {
            val row = y * w
            for (x in 3 until w - 3) {
                val v = d[row + x]
                if (v < thr) continue
                var isMax = true
                loop@ for (dy in -2..2) {
                    val rr = (y + dy) * w + x
                    for (dx in -2..2) {
                        if (d[rr + dx] > v) {
                            isMax = false
                            break@loop
                        }
                    }
                }
                if (!isMax) continue
                var sw = 0f
                var sx = 0f
                var sy = 0f
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val wv = max(0f, d[(y + dy) * w + x + dx])
                        sw += wv
                        sx += wv * (x + dx)
                        sy += wv * (y + dy)
                    }
                }
                if (sw > 0f) found.add(Star(sx / sw, sy / sw, v))
            }
        }
        found.sortByDescending { it.p }
        val kept = ArrayList<Star>()
        for (s in found) {
            var dup = false
            for (k in kept) {
                if (abs(k.x - s.x) < 4f && abs(k.y - s.y) < 4f) {
                    dup = true
                    break
                }
            }
            if (!dup) kept.add(s)
            if (kept.size >= 150) break
        }
        return kept
    }

    private fun estimate(pts: List<Star>): Sim? {
        if (pts.size < 8 || refStars.size < 8) return null
        val init = last
        val bin = 3.0
        val maxShift = 80.0
        val votes = HashMap<Long, Int>()
        for (p in pts) {
            val mx = init.mx(p.x.toDouble(), p.y.toDouble())
            val my = init.my(p.x.toDouble(), p.y.toDouble())
            for (r in refStars) {
                val dx = r.x - mx
                val dy = r.y - my
                if (abs(dx) > maxShift || abs(dy) > maxShift) continue
                val key = (floor(dx / bin).toLong() + 100L) * 1000L + (floor(dy / bin).toLong() + 100L)
                votes[key] = (votes[key] ?: 0) + 1
            }
        }
        var bestKey = -1L
        var bestScore = 0
        for (k in votes.keys) {
            var s = 0
            for (ox in -1..1) {
                for (oy in -1..1) {
                    s += votes[k + ox * 1000L + oy] ?: 0
                }
            }
            if (s > bestScore) {
                bestScore = s
                bestKey = k
            }
        }
        if (bestScore < 6) return null
        val kx = bestKey / 1000L
        val ky = bestKey % 1000L
        var cur = init.shifted((kx - 100 + 0.5) * bin, (ky - 100 + 0.5) * bin)
        var inl = 0
        for (tol in doubleArrayOf(7.0, 4.0, 2.5)) {
            val pairs = ArrayList<DoubleArray>()
            for (p in pts) {
                val mx = cur.mx(p.x.toDouble(), p.y.toDouble())
                val my = cur.my(p.x.toDouble(), p.y.toDouble())
                var best: Star? = null
                var bd = tol * tol
                for (r in refStars) {
                    val dx = r.x - mx
                    val dy = r.y - my
                    val d2 = dx * dx + dy * dy
                    if (d2 < bd) {
                        bd = d2
                        best = r
                    }
                }
                if (best != null) {
                    pairs.add(doubleArrayOf(p.x.toDouble(), p.y.toDouble(), best.x.toDouble(), best.y.toDouble()))
                }
            }
            if (pairs.size < 8) return null
            cur = fitSim(pairs) ?: return null
            inl = pairs.size
        }
        return if (inl >= 8) cur else null
    }

    private fun fitSim(pr: List<DoubleArray>): Sim? {
        val m = pr.size.toDouble()
        var pxm = 0.0
        var pym = 0.0
        var qxm = 0.0
        var qym = 0.0
        for (p in pr) {
            pxm += p[0]
            pym += p[1]
            qxm += p[2]
            qym += p[3]
        }
        pxm /= m
        pym /= m
        qxm /= m
        qym /= m
        var sxx = 0.0
        var sa = 0.0
        var sb = 0.0
        for (p in pr) {
            val ax = p[0] - pxm
            val ay = p[1] - pym
            val bx = p[2] - qxm
            val by = p[3] - qym
            sxx += ax * ax + ay * ay
            sa += ax * bx + ay * by
            sb += ax * by - ay * bx
        }
        if (sxx < 1e-9) return null
        val a = sa / sxx
        val b = sb / sxx
        return Sim(a, b, qxm - (a * pxm - b * pym), qym - (b * pxm + a * pym))
    }

    private fun accumulate(px: IntArray, m: Sim) {
        val s = m.a * m.a + m.b * m.b
        val ia = m.a / s
        val ib = m.b / s
        for (y in 0 until h) {
            val qy = y - m.ty
            for (x in 0 until w) {
                val qx = x - m.tx
                val sx = ia * qx + ib * qy
                val sy = -ib * qx + ia * qy
                if (sx < 0.0 || sy < 0.0 || sx >= w - 1.0 || sy >= h - 1.0) continue
                val x0 = sx.toInt()
                val y0 = sy.toInt()
                val fx = (sx - x0).toFloat()
                val fy = (sy - y0).toFloat()
                val i00 = y0 * w + x0
                val c00 = px[i00]
                val c10 = px[i00 + 1]
                val c01 = px[i00 + w]
                val c11 = px[i00 + w + 1]
                val w00 = (1f - fx) * (1f - fy)
                val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy
                val w11 = fx * fy
                val i = y * w + x
                accR[i] += w00 * ((c00 shr 16) and 255) + w10 * ((c10 shr 16) and 255) +
                    w01 * ((c01 shr 16) and 255) + w11 * ((c11 shr 16) and 255)
                accG[i] += w00 * ((c00 shr 8) and 255) + w10 * ((c10 shr 8) and 255) +
                    w01 * ((c01 shr 8) and 255) + w11 * ((c11 shr 8) and 255)
                accB[i] += w00 * (c00 and 255) + w10 * (c10 and 255) +
                    w01 * (c01 and 255) + w11 * (c11 and 255)
                cnt[i] = (cnt[i] + 1).toShort()
            }
        }
    }

    fun result(): Frame? {
        if (used == 0) return null
        var maxC = 0
        for (i in 0 until n) if (cnt[i].toInt() > maxC) maxC = cnt[i].toInt()
        val thr = max(1, (maxC * 0.9f).toInt())
        val rowCount = IntArray(h)
        val colCount = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (cnt[y * w + x].toInt() >= thr) {
                    rowCount[y]++
                    colCount[x]++
                }
            }
        }
        var y0 = 0
        while (y0 < h && rowCount[y0] < 0.9 * w) y0++
        var y1 = h - 1
        while (y1 >= 0 && rowCount[y1] < 0.9 * w) y1--
        var x0 = 0
        while (x0 < w && colCount[x0] < 0.9 * h) x0++
        var x1 = w - 1
        while (x1 >= 0 && colCount[x1] < 0.9 * h) x1--
        if (x1 <= x0 || y1 <= y0) {
            x0 = 0
            x1 = w - 1
            y0 = 0
            y1 = h - 1
        }
        val cw = x1 - x0 + 1
        val ch = y1 - y0 + 1
        val r = FloatArray(cw * ch)
        val g = FloatArray(cw * ch)
        val b = FloatArray(cw * ch)
        var o = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                val i = y * w + x
                val c = max(1, cnt[i].toInt()).toFloat()
                r[o] = accR[i] / c
                g[o] = accG[i] / c
                b[o] = accB[i] / c
                o++
            }
        }
        return Frame(cw, ch, r, g, b)
    }

    fun preview(targetW: Int): Preview {
        val step = max(1, w / targetW)
        val pw = w / step
        val ph = h / step
        val r = FloatArray(pw * ph)
        val g = FloatArray(pw * ph)
        val b = FloatArray(pw * ph)
        var o = 0
        for (py in 0 until ph) {
            for (px in 0 until pw) {
                val i = py * step * w + px * step
                val c = max(1, cnt[i].toInt()).toFloat()
                r[o] = accR[i] / c
                g[o] = accG[i] / c
                b[o] = accB[i] / c
                o++
            }
        }
        return Preview(Retouch.apply(Frame(pw, ph, r, g, b)), pw, ph)
    }
}

object Retouch {
    fun apply(f: Frame): IntArray {
        val n = f.w * f.h
        removeGradient(arrayOf(f.r, f.g, f.b), f.w, f.h)
        val bins = 2048
        val minV = -100f
        val maxV = 355f
        val hist = IntArray(bins)
        for (i in 0 until n) {
            val l = 0.299f * f.r[i] + 0.587f * f.g[i] + 0.114f * f.b[i]
            hist[((l - minV) / (maxV - minV) * (bins - 1)).toInt().coerceIn(0, bins - 1)]++
        }
        val lo = percentile(hist, n, 0.05, minV, maxV)
        val hi = percentile(hist, n, 0.997, minV, maxV)
        val range = max(hi - lo, 1f)
        val k = 12.0
        val lut = FloatArray(4096)
        for (i in 0 until 4096) lut[i] = (asinh(k * i / 4095.0) / asinh(k)).toFloat()
        val sat = 1.5f
        val out = IntArray(n)
        for (i in 0 until n) {
            var r = lut[(((f.r[i] - lo) / range).coerceIn(0f, 1f) * 4095f).toInt()]
            var g = lut[(((f.g[i] - lo) / range).coerceIn(0f, 1f) * 4095f).toInt()]
            var b = lut[(((f.b[i] - lo) / range).coerceIn(0f, 1f) * 4095f).toInt()]
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            r = (l + (r - l) * sat).coerceIn(0f, 1f)
            g = (l + (g - l) * sat).coerceIn(0f, 1f)
            b = (l + (b - l) * sat).coerceIn(0f, 1f)
            out[i] = (255 shl 24) or ((r * 255f).toInt() shl 16) or ((g * 255f).toInt() shl 8) or (b * 255f).toInt()
        }
        return out
    }

    private fun percentile(hist: IntArray, n: Int, q: Double, minV: Float, maxV: Float): Float {
        val target = q * n
        var sum = 0L
        for (i in hist.indices) {
            sum += hist[i]
            if (sum >= target) return minV + i.toFloat() / (hist.size - 1) * (maxV - minV)
        }
        return maxV
    }

    private fun removeGradient(ch: Array<FloatArray>, w: Int, h: Int) {
        val gw = 24
        val gh = max(6, 24 * h / w)
        val bw = w / gw
        val bh = h / gh
        if (bw < 2 || bh < 2) return
        val nb = gw * gh
        val means = Array(3) { FloatArray(nb) }
        val lum = FloatArray(nb)
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val idx = gy * gw + gx
                for (c in 0 until 3) {
                    var s = 0.0
                    for (yy in gy * bh until (gy + 1) * bh) {
                        val row = yy * w
                        for (xx in gx * bw until (gx + 1) * bw) s += ch[c][row + xx]
                    }
                    means[c][idx] = (s / (bw * bh)).toFloat()
                }
                lum[idx] = 0.299f * means[0][idx] + 0.587f * means[1][idx] + 0.114f * means[2][idx]
            }
        }
        val sorted = lum.copyOf()
        sorted.sort()
        val thr = sorted[(nb * 0.45).toInt()]
        val coef = Array(3) { DoubleArray(6) }
        var l0 = 0.0
        for (c in 0 until 3) {
            val ata = Array(6) { DoubleArray(6) }
            val atb = DoubleArray(6)
            for (idx in 0 until nb) {
                if (lum[idx] > thr) continue
                val u = ((idx % gw) + 0.5) / gw
                val v = ((idx / gw) + 0.5) / gh
                val bs = doubleArrayOf(1.0, u, v, u * u, v * v, u * v)
                for (i in 0 until 6) {
                    atb[i] += bs[i] * means[c][idx]
                    for (j in 0 until 6) ata[i][j] += bs[i] * bs[j]
                }
            }
            for (i in 0 until 6) ata[i][i] += 1e-6
            coef[c] = solve(ata, atb)
            val k = coef[c]
            l0 += (k[0] + k[1] * 0.5 + k[2] * 0.5 + k[3] * 0.25 + k[4] * 0.25 + k[5] * 0.25) / 3.0
        }
        for (c in 0 until 3) {
            val k = coef[c]
            val a = ch[c]
            for (y in 0 until h) {
                val v = (y + 0.5) / h
                val base = k[0] + k[2] * v + k[4] * v * v
                val lin = k[1] + k[5] * v
                val row = y * w
                for (x in 0 until w) {
                    val u = (x + 0.5) / w
                    a[row + x] = (a[row + x] - (base + lin * u + k[3] * u * u) + l0).toFloat()
                }
            }
        }
    }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        for (i in 0 until n) {
            var p = i
            for (r in i + 1 until n) if (abs(a[r][i]) > abs(a[p][i])) p = r
            val t = a[i]
            a[i] = a[p]
            a[p] = t
            val tb = b[i]
            b[i] = b[p]
            b[p] = tb
            val d = a[i][i]
            if (abs(d) < 1e-12) continue
            for (r in i + 1 until n) {
                val f = a[r][i] / d
                for (c in i until n) a[r][c] -= f * a[i][c]
                b[r] -= f * b[i]
            }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var s = b[i]
            for (c in i + 1 until n) s -= a[i][c] * x[c]
            x[i] = if (abs(a[i][i]) < 1e-12) 0.0 else s / a[i][i]
        }
        return x
    }
}
