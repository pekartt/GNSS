package com.gnss.ntrip.geotorget

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Källa för bytes via HTTP Range-förfrågningar (eller lokal fil/array i enhetstester).
 */
interface RangeByteSource {
    fun readRange(offset: Long, length: Int): ByteArray
}

/**
 * Avkodad bildruta från en Cloud Optimized GeoTIFF (COG) i SWEREF 99 TM.
 */
data class DecodedRaster(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
)

/**
 * Ren Kotlin-läsare för Cloud Optimized GeoTIFF (COG) via HTTP Range-anrop.
 * Läser endast TIFF/BigTIFF-headern och de få 256×256/512×512-rutor som täcker
 * det önskade utsnittet i SWEREF 99 TM (typiskt 0,2–1 MB i stället för hela 650 MB-filen).
 *
 * Stödjer:
 * - Klassisk TIFF (42) och BigTIFF (43), Little-Endian (II) och Big-Endian (MM)
 * - Flera IFD-översikter (COG pyramid) med automatiskt val av bästa upplösning
 * - Deflate-komprimering (8 och 32946), okomprimerad (1) samt JPEG (7)
 * - Predictor = 1 (ingen) och Predictor = 2 (horisontell differens)
 * - 4-kanals RGBI (Lantmäteriets 0,16/0,4 m ortofoto), 3-kanals RGB och 1-kanals gråskala
 * - PlanarConfiguration = 1 (chunky) och 2 (planar)
 */
object CogRangeReader {

    private const val TAG_IMAGE_WIDTH = 256
    private const val TAG_IMAGE_LENGTH = 257
    private const val TAG_BITS_PER_SAMPLE = 258
    private const val TAG_COMPRESSION = 259
    private const val TAG_SAMPLES_PER_PIXEL = 277
    private const val TAG_PLANAR_CONFIG = 284
    private const val TAG_PREDICTOR = 317
    private const val TAG_TILE_WIDTH = 322
    private const val TAG_TILE_LENGTH = 323
    private const val TAG_TILE_OFFSETS = 324
    private const val TAG_TILE_BYTE_COUNTS = 325
    private const val TAG_JPEG_TABLES = 347

    private const val COMPRESSION_NONE = 1
    private const val COMPRESSION_JPEG = 7
    private const val COMPRESSION_DEFLATE = 8
    private const val COMPRESSION_ADOBE_DEFLATE = 32946

    data class TiffIfd(
        val width: Int,
        val height: Int,
        val tileWidth: Int,
        val tileHeight: Int,
        val samplesPerPixel: Int,
        val bitsPerSample: Int,
        val compression: Int,
        val predictor: Int,
        val planarConfig: Int,
        val tileOffsets: LongArray,
        val tileByteCounts: LongArray,
        val jpegTables: ByteArray?
    )

    /**
     * Enkel blockcachande wrapper kring RangeByteSource så att header- och IFD-läsningar
     * klaras med minimalt antal HTTP Range-anrop.
     */
    private class CachedRangeReader(private val source: RangeByteSource) {
        private var headerBuf: ByteArray = source.readRange(0L, INITIAL_HEADER_BYTES)

        fun readBytes(offset: Long, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            if (offset >= 0 && offset + length <= headerBuf.size) {
                return headerBuf.copyOfRange(offset.toInt(), (offset + length).toInt())
            }
            // Om det ligger i början av filen (IFD/tabeller i en COG), utöka headercachen
            if (offset >= 0 && offset + length <= MAX_HEADER_CACHE_BYTES) {
                val neededEnd = ((offset + length + 65535L) and 65535L.inv()).toInt()
                    .coerceAtMost(MAX_HEADER_CACHE_BYTES)
                if (neededEnd > headerBuf.size) {
                    val extra = source.readRange(headerBuf.size.toLong(), neededEnd - headerBuf.size)
                    val merged = ByteArray(headerBuf.size + extra.size)
                    System.arraycopy(headerBuf, 0, merged, 0, headerBuf.size)
                    System.arraycopy(extra, 0, merged, headerBuf.size, extra.size)
                    headerBuf = merged
                }
                if (offset + length <= headerBuf.size) {
                    return headerBuf.copyOfRange(offset.toInt(), (offset + length).toInt())
                }
            }
            return source.readRange(offset, length)
        }

        companion object {
            private const val INITIAL_HEADER_BYTES = 131_072 // 128 KB
            private const val MAX_HEADER_CACHE_BYTES = 1_572_864 // 1,5 MB för stora BigTIFF-tabeller
        }
    }

    /**
     * Läser ut ett exakt SWEREF 99 TM-utsnitt ur en COG som ARGB-pixlar.
     */
    fun readSweref99TmCrop(
        source: RangeByteSource,
        fileMinEasting: Double,
        fileMinNorthing: Double,
        fileMaxEasting: Double,
        fileMaxNorthing: Double,
        reqMinEasting: Double,
        reqMinNorthing: Double,
        reqMaxEasting: Double,
        reqMaxNorthing: Double,
        outWidth: Int = 640,
        outHeight: Int = 640
    ): DecodedRaster {
        val reader = CachedRangeReader(source)
        val ifds = parseAllIfds(reader)
        require(ifds.isNotEmpty()) { "Kunde inte hitta några bildrutor (IFD) i GeoTIFF-filen." }

        val fileSpanE = fileMaxEasting - fileMinEasting
        val fileSpanN = fileMaxNorthing - fileMinNorthing
        require(fileSpanE > 0.0 && fileSpanN > 0.0) { "Ogiltig proj:bbox i ortofotot." }

        val desiredMetersPerPx = (reqMaxEasting - reqMinEasting) / outWidth.toDouble()
        val chosenIfd = selectBestIfd(ifds, fileSpanE, desiredMetersPerPx)

        val pxPerMeterX = chosenIfd.width.toDouble() / fileSpanE
        val pxPerMeterY = chosenIfd.height.toDouble() / fileSpanN

        val srcLeftF = (reqMinEasting - fileMinEasting) * pxPerMeterX
        val srcRightF = (reqMaxEasting - fileMinEasting) * pxPerMeterX
        val srcTopF = (fileMaxNorthing - reqMaxNorthing) * pxPerMeterY
        val srcBottomF = (fileMaxNorthing - reqMinNorthing) * pxPerMeterY

        val tileCols = ceil(chosenIfd.width.toDouble() / chosenIfd.tileWidth).toInt()
        val tileRows = ceil(chosenIfd.height.toDouble() / chosenIfd.tileHeight).toInt()

        val minTileCol = floor(srcLeftF / chosenIfd.tileWidth).toInt().coerceIn(0, tileCols - 1)
        val maxTileCol = floor((srcRightF - 1e-6) / chosenIfd.tileWidth).toInt().coerceIn(0, tileCols - 1)
        val minTileRow = floor(srcTopF / chosenIfd.tileHeight).toInt().coerceIn(0, tileRows - 1)
        val maxTileRow = floor((srcBottomF - 1e-6) / chosenIfd.tileHeight).toInt().coerceIn(0, tileRows - 1)

        val decodedTiles = HashMap<Long, IntArray>()
        for (tr in minTileRow..maxTileRow) {
            for (tc in minTileCol..maxTileCol) {
                val tilePixels = decodeTileToArgb(source, chosenIfd, tc, tr, tileCols, tileRows)
                if (tilePixels != null) {
                    val key = (tr.toLong() shl 32) or (tc.toLong() and 0xFFFFFFFFL)
                    decodedTiles[key] = tilePixels
                }
            }
        }

        // Sampla om till önskad utstorlek (outWidth × outHeight) med exakt SWEREF 99 TM-geometri
        val outPixels = IntArray(outWidth * outHeight)
        val bgArgb = 0xFFE9EFF5.toInt()
        val spanPxX = srcRightF - srcLeftF
        val spanPxY = srcBottomF - srcTopF

        for (oy in 0 until outHeight) {
            val sy = (srcTopF + ((oy + 0.5) / outHeight) * spanPxY).toInt()
            if (sy < 0 || sy >= chosenIfd.height) {
                for (ox in 0 until outWidth) {
                    outPixels[oy * outWidth + ox] = bgArgb
                }
                continue
            }
            val tr = sy / chosenIfd.tileHeight
            val inTileY = sy % chosenIfd.tileHeight

            for (ox in 0 until outWidth) {
                val sx = (srcLeftF + ((ox + 0.5) / outWidth) * spanPxX).toInt()
                if (sx < 0 || sx >= chosenIfd.width) {
                    outPixels[oy * outWidth + ox] = bgArgb
                    continue
                }
                val tc = sx / chosenIfd.tileWidth
                val inTileX = sx % chosenIfd.tileWidth
                val key = (tr.toLong() shl 32) or (tc.toLong() and 0xFFFFFFFFL)
                val tile = decodedTiles[key]
                outPixels[oy * outWidth + ox] = if (tile != null) {
                    tile[inTileY * chosenIfd.tileWidth + inTileX]
                } else {
                    bgArgb
                }
            }
        }

        return DecodedRaster(outWidth, outHeight, outPixels)
    }

    fun readSweref99TmBitmap(
        source: RangeByteSource,
        fileMinEasting: Double,
        fileMinNorthing: Double,
        fileMaxEasting: Double,
        fileMaxNorthing: Double,
        reqMinEasting: Double,
        reqMinNorthing: Double,
        reqMaxEasting: Double,
        reqMaxNorthing: Double,
        outWidth: Int = 640,
        outHeight: Int = 640
    ): Bitmap {
        val raster = readSweref99TmCrop(
            source = source,
            fileMinEasting = fileMinEasting,
            fileMinNorthing = fileMinNorthing,
            fileMaxEasting = fileMaxEasting,
            fileMaxNorthing = fileMaxNorthing,
            reqMinEasting = reqMinEasting,
            reqMinNorthing = reqMinNorthing,
            reqMaxEasting = reqMaxEasting,
            reqMaxNorthing = reqMaxNorthing,
            outWidth = outWidth,
            outHeight = outHeight
        )
        return Bitmap.createBitmap(raster.argbPixels, raster.width, raster.height, Bitmap.Config.ARGB_8888)
    }

    private fun selectBestIfd(ifds: List<TiffIfd>, fileSpanE: Double, desiredMetersPerPx: Double): TiffIfd {
        // Filtrera bort ev. mask-IFD (t.ex. 1-bitars alfatransparens) och behåll bild-IFD:er
        val imageIfds = ifds.filter { it.bitsPerSample >= 8 && it.tileWidth > 0 && it.tileHeight > 0 }
        val candidates = if (imageIfds.isNotEmpty()) imageIfds else ifds
        val sortedByRes = candidates.sortedByDescending { it.width } // Högst upplösning först

        var chosen = sortedByRes.first()
        for (ifd in sortedByRes) {
            val mpp = fileSpanE / ifd.width.toDouble()
            if (mpp <= desiredMetersPerPx * 1.15) {
                chosen = ifd
            }
        }
        return chosen
    }

    private fun parseAllIfds(reader: CachedRangeReader): List<TiffIfd> {
        val hdr = reader.readBytes(0L, 16)
        require(hdr.size >= 8) { "GeoTIFF-headern är för kort." }

        val order = when {
            hdr[0] == 'I'.code.toByte() && hdr[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            hdr[0] == 'M'.code.toByte() && hdr[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Ogiltig TIFF-byteordning.")
        }

        val bb = ByteBuffer.wrap(hdr).order(order)
        val magic = bb.getShort(2).toInt() and 0xFFFF
        val isBigTiff = when (magic) {
            42 -> false
            43 -> true
            else -> throw IllegalArgumentException("Okänt TIFF-versionsnummer: $magic")
        }

        var nextIfdOffset = if (isBigTiff) {
            bb.getLong(8)
        } else {
            bb.getInt(4).toLong() and 0xFFFFFFFFL
        }

        val result = mutableListOf<TiffIfd>()
        var guard = 0
        while (nextIfdOffset != 0L && guard < 16) {
            guard++
            val (ifd, followingOffset) = parseSingleIfd(reader, nextIfdOffset, order, isBigTiff)
            if (ifd != null) {
                result.add(ifd)
            }
            nextIfdOffset = followingOffset
        }
        return result
    }

    private fun parseSingleIfd(
        reader: CachedRangeReader,
        ifdOffset: Long,
        order: ByteOrder,
        isBigTiff: Boolean
    ): Pair<TiffIfd?, Long> {
        val countSize = if (isBigTiff) 8 else 2
        val entrySize = if (isBigTiff) 20 else 12
        val nextOffsetSize = if (isBigTiff) 8 else 4

        val countBytes = reader.readBytes(ifdOffset, countSize)
        val entryCount = if (isBigTiff) {
            ByteBuffer.wrap(countBytes).order(order).long.toInt()
        } else {
            ByteBuffer.wrap(countBytes).order(order).short.toInt() and 0xFFFF
        }
        if (entryCount <= 0 || entryCount > 1000) return Pair(null, 0L)

        val entriesBlock = reader.readBytes(ifdOffset + countSize, entryCount * entrySize + nextOffsetSize)
        val bb = ByteBuffer.wrap(entriesBlock).order(order)

        var width = 0
        var height = 0
        var tileWidth = 0
        var tileHeight = 0
        var samplesPerPixel = 3
        var bitsPerSample = 8
        var compression = COMPRESSION_NONE
        var predictor = 1
        var planarConfig = 1
        var tileOffsets: LongArray? = null
        var tileByteCounts: LongArray? = null
        var jpegTables: ByteArray? = null

        for (i in 0 until entryCount) {
            val base = i * entrySize
            val tag = bb.getShort(base).toInt() and 0xFFFF
            val fieldType = bb.getShort(base + 2).toInt() and 0xFFFF
            val count = if (isBigTiff) {
                bb.getLong(base + 4)
            } else {
                bb.getInt(base + 4).toLong() and 0xFFFFFFFFL
            }
            val valueOffsetFieldPos = if (isBigTiff) base + 12 else base + 8

            when (tag) {
                TAG_IMAGE_WIDTH -> width = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 0
                TAG_IMAGE_LENGTH -> height = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 0
                TAG_TILE_WIDTH -> tileWidth = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 0
                TAG_TILE_LENGTH -> tileHeight = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 0
                TAG_SAMPLES_PER_PIXEL -> samplesPerPixel = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 3
                TAG_BITS_PER_SAMPLE -> bitsPerSample = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 8
                TAG_COMPRESSION -> compression = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: COMPRESSION_NONE
                TAG_PREDICTOR -> predictor = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 1
                TAG_PLANAR_CONFIG -> planarConfig = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff).firstOrNull()?.toInt() ?: 1
                TAG_TILE_OFFSETS -> tileOffsets = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff)
                TAG_TILE_BYTE_COUNTS -> tileByteCounts = readLongArray(reader, bb, valueOffsetFieldPos, fieldType, count, order, isBigTiff)
                TAG_JPEG_TABLES -> jpegTables = readRawBytesField(reader, bb, valueOffsetFieldPos, fieldType, count, isBigTiff)
            }
        }

        val nextPos = entryCount * entrySize
        val nextOffset = if (isBigTiff) {
            bb.getLong(nextPos)
        } else {
            bb.getInt(nextPos).toLong() and 0xFFFFFFFFL
        }

        val parsed = if (width > 0 && height > 0 && tileWidth > 0 && tileHeight > 0 &&
            tileOffsets != null && tileByteCounts != null
        ) {
            TiffIfd(
                width = width,
                height = height,
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                samplesPerPixel = samplesPerPixel,
                bitsPerSample = bitsPerSample,
                compression = compression,
                predictor = predictor,
                planarConfig = planarConfig,
                tileOffsets = tileOffsets,
                tileByteCounts = tileByteCounts,
                jpegTables = jpegTables
            )
        } else {
            null
        }

        return Pair(parsed, nextOffset)
    }

    private fun tiffTypeSize(fieldType: Int): Int = when (fieldType) {
        1, 2, 6, 7 -> 1 // BYTE, ASCII, SBYTE, UNDEFINED
        3, 8 -> 2       // SHORT, SSHORT
        4, 9, 11 -> 4   // LONG, SLONG, FLOAT
        5, 10, 12, 16, 17, 18 -> 8 // RATIONAL, DOUBLE, LONG8, SLONG8, IFD8
        else -> 1
    }

    private fun readRawBytesField(
        reader: CachedRangeReader,
        entryBb: ByteBuffer,
        valueOffsetPos: Int,
        fieldType: Int,
        count: Long,
        isBigTiff: Boolean
    ): ByteArray {
        val totalBytes = (tiffTypeSize(fieldType) * count).toInt()
        val inlineLimit = if (isBigTiff) 8 else 4
        return if (totalBytes <= inlineLimit) {
            val out = ByteArray(totalBytes)
            for (i in 0 until totalBytes) {
                out[i] = entryBb.get(valueOffsetPos + i)
            }
            out
        } else {
            val dataOffset = if (isBigTiff) {
                entryBb.getLong(valueOffsetPos)
            } else {
                entryBb.getInt(valueOffsetPos).toLong() and 0xFFFFFFFFL
            }
            reader.readBytes(dataOffset, totalBytes)
        }
    }

    private fun readLongArray(
        reader: CachedRangeReader,
        entryBb: ByteBuffer,
        valueOffsetPos: Int,
        fieldType: Int,
        count: Long,
        order: ByteOrder,
        isBigTiff: Boolean
    ): LongArray {
        val n = count.toInt()
        if (n <= 0) return LongArray(0)
        val raw = readRawBytesField(reader, entryBb, valueOffsetPos, fieldType, count, isBigTiff)
        val bb = ByteBuffer.wrap(raw).order(order)
        val out = LongArray(n)
        for (i in 0 until n) {
            out[i] = when (fieldType) {
                1, 7 -> (bb.get(i).toInt() and 0xFF).toLong()
                3 -> (bb.getShort(i * 2).toInt() and 0xFFFF).toLong()
                4 -> bb.getInt(i * 4).toLong() and 0xFFFFFFFFL
                16, 18 -> bb.getLong(i * 8)
                else -> if (raw.size >= (i + 1) * 4) bb.getInt(i * 4).toLong() and 0xFFFFFFFFL else 0L
            }
        }
        return out
    }

    private fun decodeTileToArgb(
        source: RangeByteSource,
        ifd: TiffIfd,
        tileCol: Int,
        tileRow: Int,
        tileCols: Int,
        tileRows: Int
    ): IntArray? {
        val tw = ifd.tileWidth
        val th = ifd.tileHeight
        val pixelCount = tw * th

        if (ifd.planarConfig == 2) {
            // Separata band per ruta (R, G, B [, NIR])
            val tilesPerPlane = tileCols * tileRows
            val planesToRead = min(ifd.samplesPerPixel, 3)
            val bands = Array(planesToRead) { ByteArray(pixelCount) }
            for (b in 0 until planesToRead) {
                val idx = b * tilesPerPlane + tileRow * tileCols + tileCol
                if (idx >= ifd.tileOffsets.size || idx >= ifd.tileByteCounts.size) return null
                val off = ifd.tileOffsets[idx]
                val len = ifd.tileByteCounts[idx].toInt()
                if (len <= 0) return null
                val compressed = source.readRange(off, len)
                val raw = decompressTileBytes(compressed, ifd.compression, pixelCount)
                if (ifd.predictor == 2) {
                    undoHorizontalPredictor(raw, tw, th, 1)
                }
                System.arraycopy(raw, 0, bands[b], 0, min(raw.size, pixelCount))
            }
            val argb = IntArray(pixelCount)
            for (i in 0 until pixelCount) {
                val r = bands[0][i].toInt() and 0xFF
                val g = if (planesToRead > 1) bands[1][i].toInt() and 0xFF else r
                val bl = if (planesToRead > 2) bands[2][i].toInt() and 0xFF else r
                argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            return argb
        }

        // Chunky (PlanarConfiguration = 1)
        val idx = tileRow * tileCols + tileCol
        if (idx >= ifd.tileOffsets.size || idx >= ifd.tileByteCounts.size) return null
        val off = ifd.tileOffsets[idx]
        val len = ifd.tileByteCounts[idx].toInt()
        if (len <= 0) return null

        val compressed = source.readRange(off, len)

        if (ifd.compression == COMPRESSION_JPEG) {
            return decodeJpegTile(compressed, ifd.jpegTables, tw, th)
        }

        val spp = ifd.samplesPerPixel.coerceAtLeast(1)
        val expectedBytes = pixelCount * spp
        val raw = decompressTileBytes(compressed, ifd.compression, expectedBytes)
        if (raw.size < expectedBytes) return null

        if (ifd.predictor == 2) {
            undoHorizontalPredictor(raw, tw, th, spp)
        }

        val argb = IntArray(pixelCount)
        when {
            spp >= 3 -> {
                var p = 0
                for (i in 0 until pixelCount) {
                    val r = raw[p].toInt() and 0xFF
                    val g = raw[p + 1].toInt() and 0xFF
                    val b = raw[p + 2].toInt() and 0xFF
                    argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    p += spp
                }
            }
            else -> {
                for (i in 0 until pixelCount) {
                    val y = raw[i].toInt() and 0xFF
                    argb[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
                }
            }
        }
        return argb
    }

    private fun decompressTileBytes(data: ByteArray, compression: Int, expectedSize: Int): ByteArray {
        return when (compression) {
            COMPRESSION_NONE -> data
            COMPRESSION_DEFLATE, COMPRESSION_ADOBE_DEFLATE -> inflate(data, expectedSize)
            else -> throw UnsupportedOperationException("TIFF-komprimering $compression stöds inte.")
        }
    }

    private fun inflate(compressed: ByteArray, expectedSize: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val baos = ByteArrayOutputStream(max(expectedSize, 4096))
            val tmp = ByteArray(16384)
            while (!inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n > 0) {
                    baos.write(tmp, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            baos.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /**
     * Återställer TIFF Predictor = 2 (horisontell differens per färgkanal och rad).
     */
    private fun undoHorizontalPredictor(raw: ByteArray, width: Int, height: Int, spp: Int) {
        val rowStride = width * spp
        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in spp until rowStride) {
                val idx = rowStart + x
                if (idx < raw.size) {
                    raw[idx] = ((raw[idx].toInt() + raw[idx - spp].toInt()) and 0xFF).toByte()
                }
            }
        }
    }

    private fun decodeJpegTile(tileData: ByteArray, jpegTables: ByteArray?, tw: Int, th: Int): IntArray? {
        val fullJpeg = if (jpegTables != null && jpegTables.size > 4 && tileData.size > 2) {
            // Slå ihop JPEGTables (utan avslutande EOI 0xFFD9) med tileData (utan inledande SOI 0xFFD8)
            val tablesLen = if (jpegTables[jpegTables.size - 2] == 0xFF.toByte() &&
                jpegTables[jpegTables.size - 1] == 0xD9.toByte()
            ) jpegTables.size - 2 else jpegTables.size
            val tileStart = if (tileData[0] == 0xFF.toByte() && tileData[1] == 0xD8.toByte()) 2 else 0
            val merged = ByteArray(tablesLen + (tileData.size - tileStart))
            System.arraycopy(jpegTables, 0, merged, 0, tablesLen)
            System.arraycopy(tileData, tileStart, merged, tablesLen, tileData.size - tileStart)
            merged
        } else {
            tileData
        }

        val bmp = BitmapFactory.decodeByteArray(fullJpeg, 0, fullJpeg.size) ?: return null
        val argb = IntArray(tw * th)
        bmp.getPixels(argb, 0, tw, 0, 0, min(tw, bmp.width), min(th, bmp.height))
        bmp.recycle()
        return argb
    }
}
