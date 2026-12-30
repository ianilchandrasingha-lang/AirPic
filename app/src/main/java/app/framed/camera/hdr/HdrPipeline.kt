package app.framed.camera.hdr

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * AirPic's own burst HDR: several identical, slightly underexposed RAW frames are aligned tile by
 * tile, merged to cut noise (rejecting anything that moved), then developed with local tone mapping
 * that lifts shadows while holding highlights. Follows the published burst-photography approach
 * (Hasinoff et al., 2016) in a much simpler form. Plain Kotlin, so it can be tested off-device.
 */
class RawInfo(
    val width: Int,
    val height: Int,
    /** Colour filter layout: 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR. */
    val cfa: Int,
    /** Black level for each position of the 2×2 pattern, row by row. */
    val black: FloatArray,
    val white: Float,
    /** White balance gains: red, green on red rows, green on blue rows, blue. */
    val wbGains: FloatArray,
    /** Row-major 3×3 from white-balanced sensor colour to linear sRGB. */
    val colorMatrix: FloatArray,
    /** Lens shading gains, four per cell in the same order as [wbGains]. */
    val shading: FloatArray? = null,
    val shadingCols: Int = 0,
    val shadingRows: Int = 0,
    /** Sensor noise variance = noiseScale × signal + noiseOffset, with signal in 0..1. */
    val noiseScale: Float = 4e-4f,
    val noiseOffset: Float = 4e-6f,
)

/** Part of the frame to keep, for digital zoom. Values are even so the colour pattern survives. */
class Crop(val x: Int, val y: Int, val width: Int, val height: Int)

object HdrPipeline {
    private const val TILE = 16 // In half-resolution pixels, so 32 sensor pixels.
    private const val BAND = 128

    fun centerCrop(info: RawInfo, zoom: Float): Crop {
        val z = max(1f, zoom)
        val w = (info.width / z).toInt() and 1.inv()
        val h = (info.height / z).toInt() and 1.inv()
        return Crop(((info.width - w) / 2) and 1.inv(), ((info.height - h) / 2) and 1.inv(), w, h)
    }

    /**
     * Merges [frames] and develops the result. [sink] receives ARGB rows of the cropped picture:
     * first output row, row count, pixels. Calls may arrive from several threads, never overlapping.
     */
    fun process(
        frames: List<ShortArray>,
        info: RawInfo,
        crop: Crop = centerCrop(info, 1f),
        threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8),
        sink: (y: Int, rows: Int, argb: IntArray) -> Unit,
    ) {
        require(frames.isNotEmpty()) { "No frames" }
        require(frames.all { it.size == info.width * info.height }) { "Frame size mismatch" }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            fun parallel(count: Int, job: (Int) -> Unit) {
                val pending = ArrayList<Future<*>>(count)
                for (i in 0 until count) pending.add(pool.submit { job(i) })
                pending.forEach { it.get() }
            }
            val merged = merge(frames, info, ::parallel)
            develop(merged, info, crop, ::parallel, sink)
        } finally {
            pool.shutdown()
        }
    }

    // ── Align and merge ──

    private class Plane(val w: Int, val h: Int, val v: FloatArray) {
        fun at(x: Int, y: Int): Float = v[min(max(y, 0), h - 1) * w + min(max(x, 0), w - 1)]
        fun half(): Plane {
            val nw = w / 2
            val nh = h / 2
            val out = FloatArray(nw * nh)
            for (y in 0 until nh) for (x in 0 until nw) {
                val i = 2 * y * w + 2 * x
                out[y * nw + x] = (v[i] + v[i + 1] + v[i + w] + v[i + w + 1]) * 0.25f
            }
            return Plane(nw, nh, out)
        }
    }

    /** Brightness of each 2×2 colour block, 0..1. */
    private fun gray(frame: ShortArray, info: RawInfo): Plane {
        val w = info.width / 2
        val h = info.height / 2
        val out = FloatArray(w * h)
        val blackSum = info.black.sum()
        val scale = 1f / (4f * (info.white - blackSum / 4f))
        for (y in 0 until h) {
            var i = 2 * y * info.width
            for (x in 0 until w) {
                val sum = (frame[i].toInt() and 0xFFFF) + (frame[i + 1].toInt() and 0xFFFF) +
                    (frame[i + info.width].toInt() and 0xFFFF) + (frame[i + info.width + 1].toInt() and 0xFFFF)
                out[y * w + x] = (sum - blackSum) * scale
                i += 2
            }
        }
        return Plane(w, h, out)
    }

    private fun sharpness(p: Plane): Double {
        var total = 0.0
        for (y in p.h / 4 until p.h * 3 / 4 step 2) for (x in p.w / 4 until p.w * 3 / 4 step 2) {
            total += abs(p.at(x + 2, y) - p.at(x, y)) + abs(p.at(x, y + 2) - p.at(x, y))
        }
        return total
    }

    /** Tile offsets, coarse to fine, that best map each reference tile onto [alt]. */
    private fun align(ref: List<Plane>, alt: List<Plane>): IntArray {
        var offsets = IntArray(0)
        var coarseCols = 0
        var coarseRows = 0
        for (level in ref.indices.reversed()) {
            val r = ref[level]
            val a = alt[level]
            val cols = (r.w + TILE - 1) / TILE
            val rows = (r.h + TILE - 1) / TILE
            val next = IntArray(cols * rows * 2)
            val radius = if (level == ref.lastIndex) 4 else if (level == 0) 1 else 2
            for (ty in 0 until rows) for (tx in 0 until cols) {
                var startX = 0
                var startY = 0
                if (coarseCols > 0) {
                    val c = (min(ty / 2, coarseRows - 1) * coarseCols + min(tx / 2, coarseCols - 1)) * 2
                    startX = offsets[c] * 2
                    startY = offsets[c + 1] * 2
                }
                var best = Float.MAX_VALUE
                var bx = startX
                var by = startY
                for (dy in startY - radius..startY + radius) for (dx in startX - radius..startX + radius) {
                    var cost = 0f
                    var y = ty * TILE
                    while (y < ty * TILE + TILE) {
                        var x = tx * TILE
                        while (x < tx * TILE + TILE) {
                            cost += abs(r.at(x, y) - a.at(x + dx, y + dy))
                            x += 2
                        }
                        y += 2
                    }
                    // A slight preference for small moves stops flat areas wandering.
                    cost *= 1f + 0.004f * (abs(dx) + abs(dy))
                    if (cost < best) {
                        best = cost
                        bx = dx
                        by = dy
                    }
                }
                next[(ty * cols + tx) * 2] = bx
                next[(ty * cols + tx) * 2 + 1] = by
            }
            offsets = next
            coarseCols = cols
            coarseRows = rows
        }
        return offsets
    }

    /** Returns the merged mosaic, black level removed, 1.0 = sensor white. */
    private fun merge(frames: List<ShortArray>, info: RawInfo, parallel: (Int, (Int) -> Unit) -> Unit): FloatArray {
        val grays = arrayOfNulls<Plane>(frames.size)
        parallel(frames.size) { grays[it] = gray(frames[it], info) }
        val ref = (0 until min(3, frames.size)).maxByOrNull { sharpness(grays[it]!!) }!!
        fun pyramid(p: Plane) = listOf(p, p.half(), p.half().half())
        val refPyramid = pyramid(grays[ref]!!)
        val others = frames.indices.filter { it != ref }
        val offsets = arrayOfNulls<IntArray>(others.size)
        parallel(others.size) { offsets[it] = align(refPyramid, pyramid(grays[others[it]]!!)) }

        val w = info.width
        val h = info.height
        val out = FloatArray(w * h)
        val g = grays[ref]!!
        val size = TILE * 2 // Sensor pixels per tile.
        val step = TILE // Half overlap.
        val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * Math.PI * (it + 0.5) / size)).toFloat() }
        val tilesX = w / step + 1
        val tilesY = h / step + 1
        val alignCols = (g.w + TILE - 1) / TILE
        val alignRows = (g.h + TILE - 1) / TILE
        val black = info.black
        val inv = FloatArray(4) { 1f / (info.white - black[it]) }

        fun tileRow(ty: Int) {
            val y0 = ty * step - step
            val weights = FloatArray(others.size)
            val moveX = IntArray(others.size)
            val moveY = IntArray(others.size)
            for (tx in 0 until tilesX) {
                val x0 = tx * step - step
                // Judge each frame on this tile in half resolution.
                val gx = x0 / 2
                val gy = y0 / 2
                var level = 0f
                for (y in 0 until TILE step 2) for (x in 0 until TILE step 2) level += g.at(gx + x, gy + y)
                level /= (TILE * TILE / 4)
                val expected = 2f * (info.noiseScale * max(level, 0f) + info.noiseOffset) / 4f + 1e-7f
                val cell = (min(max((gy + TILE / 2) / TILE, 0), alignRows - 1) * alignCols +
                    min(max((gx + TILE / 2) / TILE, 0), alignCols - 1)) * 2
                for (k in others.indices) {
                    val dx = offsets[k]!![cell]
                    val dy = offsets[k]!![cell + 1]
                    val a = grays[others[k]]!!
                    var sum = 0f
                    for (y in 0 until TILE) for (x in 0 until TILE) {
                        val d = g.at(gx + x, gy + y) - a.at(gx + x + dx, gy + y + dy)
                        sum += d * d
                    }
                    val excess = max(0f, sum / (TILE * TILE) / expected - 1.6f)
                    weights[k] = 1f / (1f + 2f * excess * excess)
                    moveX[k] = dx * 2 // Whole colour blocks only.
                    moveY[k] = dy * 2
                }
                for (j in 0 until size) {
                    val y = y0 + j
                    if (y < 0 || y >= h) continue
                    for (i in 0 until size) {
                        val x = x0 + i
                        if (x < 0 || x >= w) continue
                        val pos = (y and 1) * 2 + (x and 1)
                        val base = ((frames[ref][y * w + x].toInt() and 0xFFFF) - black[pos]) * inv[pos]
                        // Per-pixel guard against small moving things a whole tile would miss.
                        val limit = 16f * (info.noiseScale * max(base, 0f) + info.noiseOffset) * 2f + 1e-6f
                        var sum = base
                        var total = 1f
                        for (k in others.indices) {
                            var sx = x + moveX[k]
                            var sy = y + moveY[k]
                            if (sx < 0 || sx >= w) sx = x
                            if (sy < 0 || sy >= h) sy = y
                            val v = ((frames[others[k]][sy * w + sx].toInt() and 0xFFFF) - black[pos]) * inv[pos]
                            val d = v - base
                            var weight = weights[k]
                            val dd = d * d
                            if (dd > limit) weight *= limit * limit / (dd * dd)
                            sum += v * weight
                            total += weight
                        }
                        out[y * w + x] += sum / total * window[i] * window[j]
                    }
                }
            }
        }
        // Rows two apart never overlap, so each pass can run in parallel.
        for (pass in 0..1) parallel((tilesY + 1 - pass) / 2 + 1) {
            val ty = it * 2 + pass
            if (ty <= tilesY) tileRow(ty)
        }
        return out
    }

    // ── Develop ──

    private fun channels(cfa: Int): IntArray = when (cfa) {
        1 -> intArrayOf(1, 0, 3, 2)
        2 -> intArrayOf(2, 3, 0, 1)
        3 -> intArrayOf(3, 2, 1, 0)
        else -> intArrayOf(0, 1, 2, 3)
    }

    /** Applies white balance and lens shading in place. */
    private fun balance(m: FloatArray, info: RawInfo, parallel: (Int, (Int) -> Unit) -> Unit) {
        val w = info.width
        val h = info.height
        val channel = channels(info.cfa)
        parallel((h + BAND - 1) / BAND) { band ->
            for (y in band * BAND until min(h, band * BAND + BAND)) for (x in 0 until w) {
                val c = channel[(y and 1) * 2 + (x and 1)]
                var gain = info.wbGains[c]
                val s = info.shading
                if (s != null && info.shadingCols > 1 && info.shadingRows > 1) {
                    val fx = x.toFloat() / (w - 1) * (info.shadingCols - 1)
                    val fy = y.toFloat() / (h - 1) * (info.shadingRows - 1)
                    val ix = min(fx.toInt(), info.shadingCols - 2)
                    val iy = min(fy.toInt(), info.shadingRows - 2)
                    val ax = fx - ix
                    val ay = fy - iy
                    val i = (iy * info.shadingCols + ix) * 4 + c
                    val row = info.shadingCols * 4
                    gain *= (s[i] * (1 - ax) + s[i + 4] * ax) * (1 - ay) + (s[i + row] * (1 - ax) + s[i + row + 4] * ax) * ay
                }
                m[y * w + x] = min(1f, max(0f, m[y * w + x] * gain))
            }
        }
    }

    private fun lum(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    /** A small edge-aware map of local brightness: base = a × log(lum) + b (a guided filter). */
    private class Base(val w: Int, val h: Int, val a: FloatArray, val b: FloatArray, val exposure: Float)

    private const val CELL = 8

    private fun box(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (i in -radius..radius) s += src[y * w + min(max(x + i, 0), w - 1)]
            tmp[y * w + x] = s / (2 * radius + 1)
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (i in -radius..radius) s += tmp[min(max(y + i, 0), h - 1) * w + x]
            out[y * w + x] = s / (2 * radius + 1)
        }
        return out
    }

    private fun localBase(m: FloatArray, info: RawInfo, crop: Crop): Base {
        val w = max(1, crop.width / CELL)
        val h = max(1, crop.height / CELL)
        val logs = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (j in 0 until CELL step 2) for (i in 0 until CELL step 2) {
                val p = (crop.y + y * CELL + j) * info.width + crop.x + x * CELL + i
                s += (m[p] + m[p + 1] + m[p + info.width] + m[p + info.width + 1]) * 0.25f
            }
            logs[y * w + x] = ln(s / (CELL * CELL / 4) + 1e-4f)
        }
        val sorted = logs.copyOf().also { it.sort() }
        val median = exp(sorted[sorted.size / 2])
        val top = exp(sorted[(sorted.size * 0.98f).toInt().coerceAtMost(sorted.size - 1)])
        // Brighten dim scenes, but not so far that the bright parts wash out.
        val exposure = min(0.15f / median, 1.7f / top).coerceIn(1f, 10f)

        val radius = 4
        val mean = box(logs, w, h, radius)
        val square = box(FloatArray(w * h) { logs[it] * logs[it] }, w, h, radius)
        val a = FloatArray(w * h)
        val b = FloatArray(w * h)
        for (i in 0 until w * h) {
            val variance = max(0f, square[i] - mean[i] * mean[i])
            a[i] = variance / (variance + 0.12f)
            b[i] = mean[i] * (1f - a[i])
        }
        return Base(w, h, box(a, w, h, radius), box(b, w, h, radius), exposure)
    }

    /** Maps local brightness: shadows come up, highlights roll off softly. */
    internal fun toneCurve(x: Float): Float {
        val pivot = 0.18f
        val compressed = pivot * (x / pivot).pow(if (x < pivot) 0.72f else 0.85f)
        val knee = 0.6f
        return if (compressed <= knee) compressed else knee + (1f - knee) * (1f - exp(-(compressed - knee) / (1f - knee)))
    }

    private val display: IntArray by lazy {
        IntArray(4097) {
            val x = it / 4096.0
            val srgb = if (x <= 0.0031308) x * 12.92 else 1.055 * x.pow(1 / 2.4) - 0.055
            val contrast = srgb + 0.18 * (srgb * srgb * (3 - 2 * srgb) - srgb)
            (contrast * 255 + 0.5).toInt().coerceIn(0, 255)
        }
    }

    private fun develop(
        m: FloatArray,
        info: RawInfo,
        crop: Crop,
        parallel: (Int, (Int) -> Unit) -> Unit,
        sink: (Int, Int, IntArray) -> Unit,
    ) {
        balance(m, info, parallel)
        val base = localBase(m, info, crop)
        val w = info.width
        val h = info.height
        val channel = channels(info.cfa)
        val cm = info.colorMatrix
        val lock = Any()

        fun px(x: Int, y: Int): Float {
            var xx = x
            var yy = y
            // Mirror by whole colour blocks at the edges.
            if (xx < 0) xx += 2 else if (xx >= w) xx -= 2
            if (yy < 0) yy += 2 else if (yy >= h) yy -= 2
            return m[yy * w + xx]
        }

        parallel((crop.height + BAND - 1) / BAND) { band ->
            val first = band * BAND
            val rows = min(BAND, crop.height - first)
            val from = max(0, first - 1)
            val to = min(crop.height, first + rows + 1)
            val cw = crop.width
            val lumas = FloatArray(cw * (to - from))
            val cbs = FloatArray(cw * (to - from))
            val crs = FloatArray(cw * (to - from))
            for (oy in from until to) {
                val y = crop.y + oy
                for (ox in 0 until cw) {
                    val x = crop.x + ox
                    // Malvar-He-Cutler demosaic.
                    val c = px(x, y)
                    val cross = px(x - 1, y) + px(x + 1, y) + px(x, y - 1) + px(x, y + 1)
                    val diagonal = px(x - 1, y - 1) + px(x + 1, y - 1) + px(x - 1, y + 1) + px(x + 1, y + 1)
                    val farH = px(x - 2, y) + px(x + 2, y)
                    val farV = px(x, y - 2) + px(x, y + 2)
                    val here = channel[(y and 1) * 2 + (x and 1)]
                    var r: Float
                    var g: Float
                    var b: Float
                    if (here == 0 || here == 3) {
                        g = (4f * c + 2f * cross - farH - farV) / 8f
                        val other = (6f * c + 2f * diagonal - 1.5f * (farH + farV)) / 8f
                        if (here == 0) {
                            r = c
                            b = other
                        } else {
                            b = c
                            r = other
                        }
                    } else {
                        g = c
                        val sides = px(x - 1, y) + px(x + 1, y)
                        val ends = px(x, y - 1) + px(x, y + 1)
                        val alongRow = (5f * c + 4f * sides - diagonal - farH + 0.5f * farV) / 8f
                        val alongColumn = (5f * c + 4f * ends - diagonal - farV + 0.5f * farH) / 8f
                        if (here == 1) {
                            r = alongRow
                            b = alongColumn
                        } else {
                            b = alongRow
                            r = alongColumn
                        }
                    }
                    var lr = max(0f, cm[0] * r + cm[1] * g + cm[2] * b)
                    var lg = max(0f, cm[3] * r + cm[4] * g + cm[5] * b)
                    var lb = max(0f, cm[6] * r + cm[7] * g + cm[8] * b)

                    // Local tone mapping: gain comes from the neighbourhood, so fine detail survives.
                    val fx = min(max((ox + 0.5f) / CELL - 0.5f, 0f), base.w - 1f)
                    val fy = min(max((oy + 0.5f) / CELL - 0.5f, 0f), base.h - 1f)
                    val ix = min(fx.toInt(), max(0, base.w - 2))
                    val iy = min(fy.toInt(), max(0, base.h - 2))
                    val ax = fx - ix
                    val ay = fy - iy
                    val i00 = iy * base.w + ix
                    val i10 = if (base.w > 1) i00 + 1 else i00
                    val i01 = if (base.h > 1) i00 + base.w else i00
                    val i11 = if (base.h > 1) i10 + base.w else i10
                    val ga = (base.a[i00] * (1 - ax) + base.a[i10] * ax) * (1 - ay) + (base.a[i01] * (1 - ax) + base.a[i11] * ax) * ay
                    val gb = (base.b[i00] * (1 - ax) + base.b[i10] * ax) * (1 - ay) + (base.b[i01] * (1 - ax) + base.b[i11] * ax) * ay
                    val y0 = lum(lr, lg, lb)
                    val local = exp(ga * ln(y0 + 1e-4f) + gb) * base.exposure
                    val gain = toneCurve(local) / max(local, 1e-5f) * base.exposure
                    lr *= gain
                    lg *= gain
                    lb *= gain
                    val peak = max(lr, max(lg, lb))
                    if (peak > 1f) {
                        // Fade towards grey instead of clipping one channel and shifting hue.
                        val grey = min(1f, lum(lr, lg, lb))
                        val keep = (1f - grey) / max(peak - grey, 1e-5f)
                        lr = grey + (lr - grey) * keep
                        lg = grey + (lg - grey) * keep
                        lb = grey + (lb - grey) * keep
                    }
                    val dr = display[(min(1f, max(0f, lr)) * 4096).toInt()].toFloat()
                    val dg = display[(min(1f, max(0f, lg)) * 4096).toInt()].toFloat()
                    val db = display[(min(1f, max(0f, lb)) * 4096).toInt()].toFloat()
                    val i = (oy - from) * cw + ox
                    val l = 0.299f * dr + 0.587f * dg + 0.114f * db
                    lumas[i] = l
                    cbs[i] = db - l
                    crs[i] = dr - l
                }
            }
            val argb = IntArray(cw * rows)
            val lh = to - from
            for (oy in first until first + rows) {
                val ly = oy - from
                for (x in 0 until cw) {
                    var soft = 0f
                    var cb = 0f
                    var cr = 0f
                    for (j in -1..1) for (i in -1..1) {
                        val k = min(max(ly + j, 0), lh - 1) * cw + min(max(x + i, 0), cw - 1)
                        soft += lumas[k]
                        cb += cbs[k]
                        cr += crs[k]
                    }
                    // Sharpen brightness (ignoring tiny differences, which are noise); smooth colour.
                    val l = lumas[ly * cw + x]
                    var detail = l - soft / 9f
                    detail = if (abs(detail) < 1.5f) detail * 0.3f else detail
                    val sharp = l + detail * 0.6f
                    val sat = 1.08f
                    val red = sharp + cr / 9f * sat
                    val blue = sharp + cb / 9f * sat
                    val green = (sharp - 0.299f * red - 0.114f * blue) / 0.587f
                    argb[(oy - first) * cw + x] = -0x1000000 or
                        (red.toInt().coerceIn(0, 255) shl 16) or
                        (green.toInt().coerceIn(0, 255) shl 8) or
                        blue.toInt().coerceIn(0, 255)
                }
            }
            synchronized(lock) { sink(first, rows, argb) }
        }
    }
}
