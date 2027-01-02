package com.gnss.ntrip

import com.gnss.ntrip.data.PositionCsvExporter
import com.gnss.ntrip.geodesy.GeodeticCoordinate
import com.gnss.ntrip.geodesy.Swen17GeoidModel
import com.gnss.ntrip.geodesy.Sweref99TmConverter
import com.gnss.ntrip.geodesy.Sweref99TmPosition
import com.gnss.ntrip.geotorget.CogRangeReader
import com.gnss.ntrip.geotorget.GeotorgetStacClient
import com.gnss.ntrip.geotorget.JonosfarDirektClient
import com.gnss.ntrip.geotorget.JonosfarLevel
import com.gnss.ntrip.geotorget.RangeByteSource
import com.gnss.ntrip.gnss.AveragedPosition
import com.gnss.ntrip.gnss.GnssConstellation
import com.gnss.ntrip.gnss.GnssSatelliteTracker
import com.gnss.ntrip.gnss.NmeaLineAssembler
import com.gnss.ntrip.gnss.NmeaParser
import com.gnss.ntrip.gnss.PositionAverager
import com.gnss.ntrip.gnss.Rtcm3Parser
import com.gnss.ntrip.ntrip.SourcetableParser
import com.gnss.ntrip.ui.OrtofotoMapView
import com.gnss.ntrip.ui.PlottedPoint
import com.gnss.ntrip.ui.PositionPlotView
import com.gnss.ntrip.ui.SkyplotView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.math.hypot

class GnssGeodesyTests {

    @Test
    fun testSweref99TmProjectionControlPoints() {
        // Lantmäteriet / välkända kontrollpunkter (rundtur och referensvärden)
        // 1. Centralmeridian 15°E vid 60°N -> Easting måste vara exakt 500000.000 m
        val (n60, e60) = Sweref99TmConverter.geodeticToSweref99Tm(60.0, 15.0)
        assertEquals(500000.0, e60, 0.0001)
        assertEquals(6651411.1902, n60, 0.001)

        // 2. Rundtur (framåt + invers) för Stockholm, Göteborg och Kiruna (< 0,1 mm fel)
        val points = listOf(
            Pair(59.3293235, 18.0685808), // Stockholm
            Pair(57.7088700, 11.9745600), // Göteborg
            Pair(67.8557995, 20.2252821), // Kiruna
            Pair(55.6050000, 13.0038000)  // Malmö
        )
        for ((lat, lon) in points) {
            val (n, e) = Sweref99TmConverter.geodeticToSweref99Tm(lat, lon)
            val (latBack, lonBack) = Sweref99TmConverter.sweref99TmToGeodetic(n, e)
            assertEquals(lat, latBack, 1e-8)
            assertEquals(lon, lonBack, 1e-8)
        }
    }

    @Test
    fun testWgs84ToSweref99Shift() {
        // ITRF2014/WGS 84 vid epok 2026.5 -> SWEREF 99 ska flytta Stockholm ca 0,9 m sydväst
        val wgs84 = GeodeticCoordinate(59.3293, 18.0686, 50.0)
        val sweref99 = Sweref99TmConverter.wgs84ToSweref99(wgs84, epochYear = 2026.5)

        val (nWgs, eWgs) = Sweref99TmConverter.geodeticToSweref99Tm(wgs84.latitudeDeg, wgs84.longitudeDeg)
        val (nSw, eSw) = Sweref99TmConverter.geodeticToSweref99Tm(sweref99.latitudeDeg, sweref99.longitudeDeg)

        val dN = nSw - nWgs
        val dE = eSw - eWgs
        val horizShift = hypot(dN, dE)
        assertTrue("Förväntade negativ dN, fick $dN", dN < -0.4 && dN > -0.9)
        assertTrue("Förväntade negativ dE, fick $dE", dE < -0.4 && dE > -0.9)
        assertTrue("Förväntade horisontell skillnad ~0.9 m, fick $horizShift", horizShift in 0.75..1.10)
    }

    @Test
    fun testSwen17Rh2000GeoidModel() {
        val assetFile = File("src/main/assets/${Swen17GeoidModel.ASSET_FILE_NAME}")
        assertTrue("Geoidgridfilen saknas: ${assetFile.absolutePath}", assetFile.exists())

        val model = FileInputStream(assetFile).use { Swen17GeoidModel.loadFromStream(it) }

        val stockholmN = model.getGeoidUndulation(59.3293, 18.0686)
        assertNotNull(stockholmN)
        assertEquals(23.0127, stockholmN!!, 0.001)

        val gothenburgN = model.getGeoidUndulation(57.7089, 11.9746)
        assertNotNull(gothenburgN)
        assertEquals(35.7635, gothenburgN!!, 0.001)

        val rh2000 = model.ellipsoidalToRh2000(59.3293, 18.0686, 50.0)
        assertNotNull(rh2000)
        assertEquals(50.0 - 23.0127, rh2000!!, 0.001)

        // Utanför Sverige -> null
        assertNull(model.getGeoidUndulation(40.0, -74.0))
    }

    @Test
    fun testNmeaGgaParserAndAssembler() {
        val sentence = "\$GNGGA,123519.00,5919.7610,N,01804.1160,E,4,12,0.7,25.40,M,23.01,M,1.0,0000*61"
        // Verifiera med korrekt beräknad checksumma
        val body = sentence.substring(1, sentence.indexOf('*'))
        val checksum = body.fold(0) { acc, c -> acc xor c.code }
        val validSentence = "\$$body*%02X".format(checksum)

        val assembler = NmeaLineAssembler()
        val part1 = validSentence.substring(0, 20).toByteArray(Charsets.US_ASCII)
        val part2 = (validSentence.substring(20) + "\r\n").toByteArray(Charsets.US_ASCII)
        assertTrue(assembler.append(part1).isEmpty())
        val lines = assembler.append(part2)
        assertEquals(1, lines.size)

        val gga = NmeaParser.parseGga(lines[0])
        assertNotNull(gga)
        assertEquals(59.0 + 19.7610 / 60.0, gga!!.latitudeDeg, 1e-7)
        assertEquals(18.0 + 4.1160 / 60.0, gga.longitudeDeg, 1e-7)
        assertEquals(4, gga.fixQuality)
        assertTrue(gga.isDifferentiallyCorrected)
        assertEquals(25.40, gga.altitudeMsl, 1e-6)
        assertEquals(23.01, gga.geoidSeparation!!, 1e-6)
        assertEquals(48.41, gga.ellipsoidalHeight, 1e-6)
        assertEquals(1.0, gga.diffAgeSeconds!!, 1e-6)
        assertEquals("0000", gga.diffStationId)
    }

    @Test
    fun testSourcetableParser() {
        val sample = """
            SOURCETABLE 200 OK
            CAS;nrtk-swepos.lm.se;80;SWEPOS;Lantmateriet;0;SWE;60.67;17.14;0.0.0.0;0;
            STR;MSM_GNSS;Stockholm;RTCM 3.2;1005(10),1074(1),1084(1),1094(1),1124(1);2;GPS+GLO+GAL+BDS;SWEPOS;SWE;60.67;17.14;1;1;TRIMBLE;none;B;N;9600;
            STR;RTCM3_GNSS;Sverige;RTCM 3.1;1004(1),1012(1);2;GPS+GLO;SWEPOS;SWE;60.67;17.14;1;1;TRIMBLE;none;B;N;4800;
            ENDSOURCETABLE
        """.trimIndent()

        val list = SourcetableParser.parse(sample)
        assertEquals(2, list.size)
        assertEquals("MSM_GNSS", list[0].mountpoint)
        assertEquals("RTCM 3.2", list[0].format)
        assertEquals("GPS+GLO+GAL+BDS", list[0].navSystem)
        assertTrue(list[0].nmeaRequired)
        assertEquals("RTCM3_GNSS", list[1].mountpoint)
    }

    @Test
    fun testPositionAveragerAndReset() {
        val avg = PositionAverager()
        assertNull(avg.current())

        val p1 = Sweref99TmPosition(6580000.0, 674000.0, 10.0, 33.0, 23.0)
        val p2 = Sweref99TmPosition(6580002.0, 674004.0, 14.0, 37.0, 23.0)
        avg.addSample(p1)
        val r2 = avg.addSample(p2)

        assertEquals(2, r2.sampleCount)
        assertEquals(6580001.0, r2.meanNorthing, 1e-9)
        assertEquals(674002.0, r2.meanEasting, 1e-9)
        assertEquals(12.0, r2.meanHeightRh2000, 1e-9)

        avg.reset()
        assertNull(avg.current())

        val r3 = avg.addSample(Sweref99TmPosition(6580010.0, 674010.0, 20.0, 43.0, 23.0))
        assertEquals(1, r3.sampleCount)
        assertEquals(6580010.0, r3.meanNorthing, 1e-9)
        assertEquals(674010.0, r3.meanEasting, 1e-9)
        assertEquals(20.0, r3.meanHeightRh2000, 1e-9)
    }

    @Test
    fun testRtcm3FrameCrcAndParsing() {
        // Bygg ett minimalt giltigt RTCM 3-paket (meddelandetyp 1074 = 0x432, 4 bytes payload)
        val payload = byteArrayOf(0x43, 0x20, 0x00, 0x00)
        val header = byteArrayOf(0xD3.toByte(), 0x00, payload.size.toByte())
        val withoutCrc = header + payload
        val crc = Rtcm3Parser.crc24q(withoutCrc, 0, withoutCrc.size)
        val frame = withoutCrc + byteArrayOf(
            ((crc ushr 16) and 0xFF).toByte(),
            ((crc ushr 8) and 0xFF).toByte(),
            (crc and 0xFF).toByte()
        )

        val parser = Rtcm3Parser()
        val msgs = parser.feed(frame)
        assertEquals(1, msgs.size)
        assertEquals(1074, msgs[0].messageType)
        assertEquals(4, msgs[0].payloadLength)
    }

    @Test
    fun testPositionPlotRadiusAndFiltering() {
        val meanN = 6580000.0
        val meanE = 674000.0

        val pts = listOf(
            PlottedPoint(meanN + 0.02, meanE + 0.01),  // ~2.2 cm (inom 3 cm)
            PlottedPoint(meanN - 0.08, meanE + 0.00),  // 8 cm (inom 10 cm)
            PlottedPoint(meanN + 0.40, meanE - 0.20),  // ~44.7 cm (inom 50 cm)
            PlottedPoint(meanN + 3.00, meanE + 4.00)   // 5.0 m (på gränsen av 5 m)
        )

        assertEquals(1, PositionPlotView.countPointsInside(pts, meanN, meanE, 0.03))
        assertEquals(2, PositionPlotView.countPointsInside(pts, meanN, meanE, 0.10))
        assertEquals(3, PositionPlotView.countPointsInside(pts, meanN, meanE, 0.50))
        assertEquals(3, PositionPlotView.countPointsInside(pts, meanN, meanE, 1.0))
        assertEquals(4, PositionPlotView.countPointsInside(pts, meanN, meanE, 5.0))

        // Normaliserad offset för punkt mitt på östra halvan (r = 0.50 m, dE = +0.25 m, dN = 0)
        val norm = PositionPlotView.normalizedOffsetInsideCircle(
            PlottedPoint(meanN, meanE + 0.25),
            meanN,
            meanE,
            0.50
        )
        assertNotNull(norm)
        assertEquals(0.5, norm!!.first, 1e-9)
        assertEquals(0.0, norm.second, 1e-9)

        // Punkt utanför cirkeln -> null
        assertNull(
            PositionPlotView.normalizedOffsetInsideCircle(
                PlottedPoint(meanN + 1.5, meanE),
                meanN,
                meanE,
                1.0
            )
        )

        assertEquals("3 cm", PositionPlotView.formatRadius(0.03))
        assertEquals("10 cm", PositionPlotView.formatRadius(0.10))
        assertEquals("50 cm", PositionPlotView.formatRadius(0.50))
        assertEquals("1 m", PositionPlotView.formatRadius(1.0))
        assertEquals("50 m", PositionPlotView.formatRadius(50.0))
    }

    @Test
    fun testGeotorgetStacSelectionAndPixelMapping() {
        val searchUrl = GeotorgetStacClient.buildSearchUrl(
            "https://api.lantmateriet.se/stac-bild/v1/",
            59.315,
            18.05
        )
        assertTrue(searchUrl.startsWith("https://api.lantmateriet.se/stac-bild/v1/search?bbox="))

        // Realistiskt Lantmäteriet STAC-svar med både betald orto-dsm-cog och avgiftsfri orto-o2-2025/2023
        val sampleJson = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "id": "2025_o2-657_67_7525",
                  "collection": "orto-dsm-cog",
                  "properties": {
                    "flygar": 2026,
                    "upplosning": 0.25,
                    "spektraltyp": "rgbi",
                    "proj:code": "EPSG:3006"
                  },
                  "assets": {
                    "data": {
                      "href": "https://dl1.lantmateriet.se/bild/data/orto/orto-yhm/2025_o2/o2025_o2-657_67_7525.tif",
                      "proj:code": "EPSG:3006",
                      "proj:bbox": [672500.0, 6577500.0, 675000.0, 6580000.0]
                    }
                  }
                },
                {
                  "id": "o65775_6725_25_mr23",
                  "collection": "orto-o2-2023",
                  "properties": {
                    "flygar": 2023,
                    "upplosning": 0.16,
                    "spektraltyp": "rgbi",
                    "proj:code": "EPSG:3006"
                  },
                  "assets": {
                    "data": {
                      "href": "https://dl1.lantmateriet.se/bild/data/orto/se0_16m_sweref/2023_O2/o65775_6725_25_mr23.tif",
                      "proj:code": "EPSG:3006",
                      "proj:bbox": [672500.0, 6577500.0, 675000.0, 6580000.0]
                    }
                  }
                },
                {
                  "id": "o65775_6725_25_mr25",
                  "collection": "orto-o2-2025",
                  "properties": {
                    "flygar": 2025,
                    "upplosning": 0.16,
                    "spektraltyp": "rgbi",
                    "proj:code": "EPSG:3006"
                  },
                  "assets": {
                    "data": {
                      "href": "https://dl1.lantmateriet.se/bild/data/orto/se0_16m_sweref/2025_O2/o65775_6725_25_mr25.tif",
                      "proj:code": "EPSG:3006",
                      "proj:bbox": [672500.0, 6577500.0, 675000.0, 6580000.0]
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val selected = GeotorgetStacClient.selectBestOrtofotoItem(
            searchJson = sampleJson,
            targetNorthing = 6578800.0,
            targetEasting = 673600.0
        )
        assertNotNull(selected)
        // Ska ha filtrerat bort betalda orto-dsm-cog och valt nyaste avgiftsfria 2025-ortofotot
        assertEquals("o65775_6725_25_mr25", selected!!.id)
        assertEquals(2025, selected.flygar)
        assertEquals(0.16, selected.resolutionM, 1e-6)

        // Kontrollera linjär SWEREF 99 TM -> pixelmappning i OrtofotoMapView
        val centerPx = OrtofotoMapView.sweref99TmToPixel(
            northing = 6580060.0,
            easting = 674060.0,
            minEasting = 674000.0,
            minNorthing = 6580000.0,
            maxEasting = 674120.0,
            maxNorthing = 6580120.0,
            rectLeft = 10f,
            rectTop = 20f,
            rectSize = 200f
        )
        assertNotNull(centerPx)
        assertEquals(110f, centerPx!!.first, 0.01f)
        assertEquals(120f, centerPx.second, 0.01f)

        // Flyttat medelvärde (+30 m öst, +30 m nord -> 75% åt höger, 25% uppifrån)
        val movedPx = OrtofotoMapView.sweref99TmToPixel(
            northing = 6580090.0,
            easting = 674090.0,
            minEasting = 674000.0,
            minNorthing = 6580000.0,
            maxEasting = 674120.0,
            maxNorthing = 6580120.0,
            rectLeft = 10f,
            rectTop = 20f,
            rectSize = 200f
        )
        assertNotNull(movedPx)
        assertEquals(160f, movedPx!!.first, 0.01f)
        assertEquals(70f, movedPx.second, 0.01f)

        // Utanför bildens BBOX -> kläms till kanten med marginal
        val clampedPx = OrtofotoMapView.sweref99TmToClampedPixel(
            northing = 6580500.0,
            easting = 674500.0,
            minEasting = 674000.0,
            minNorthing = 6580000.0,
            maxEasting = 674120.0,
            maxNorthing = 6580120.0,
            rectLeft = 10f,
            rectTop = 20f,
            rectSize = 200f,
            insetPx = 10f
        )
        assertNotNull(clampedPx)
        assertEquals(200f, clampedPx!!.first, 0.01f)
        assertEquals(30f, clampedPx.second, 0.01f)
    }

    @Test
    fun testCogRangeReaderDeflateRgbiPredictor2() {
        // Bygg en minimal Deflate-komprimerad 4-kanals RGBI tiled GeoTIFF (32×32 px, 2×2 tiles om 16×16)
        // med Predictor = 2 (horisontell differens), precis som Lantmäteriets Ortofoto Nedladdning COG.
        val tiffBytes = buildSyntheticRgbiCogTiff()
        val source = object : RangeByteSource {
            override fun readRange(offset: Long, length: Int): ByteArray {
                val start = offset.toInt().coerceIn(0, tiffBytes.size)
                val end = (offset + length).toInt().coerceIn(start, tiffBytes.size)
                return tiffBytes.copyOfRange(start, end)
            }
        }

        // Läs ut hela rutan i SWEREF 99 TM (672500..672532, 6577500..6577532)
        val raster = CogRangeReader.readSweref99TmCrop(
            source = source,
            fileMinEasting = 672500.0,
            fileMinNorthing = 6577500.0,
            fileMaxEasting = 672532.0,
            fileMaxNorthing = 6577532.0,
            reqMinEasting = 672500.0,
            reqMinNorthing = 6577500.0,
            reqMaxEasting = 672532.0,
            reqMaxNorthing = 6577532.0,
            outWidth = 32,
            outHeight = 32
        )

        assertEquals(32, raster.width)
        assertEquals(32, raster.height)
        // Övre vänstra rutan (tile 0,0) = röd (200, 30, 40)
        assertEquals(0xFFC81E28.toInt(), raster.argbPixels[2 * 32 + 2])
        // Övre högra rutan (tile 1,0) = grön (20, 180, 60)
        assertEquals(0xFF14B43C.toInt(), raster.argbPixels[2 * 32 + 20])
        // Nedre vänstra rutan (tile 0,1) = blå (30, 50, 210)
        assertEquals(0xFF1E32D2.toInt(), raster.argbPixels[20 * 32 + 2])
        // Nedre högra rutan (tile 1,1) = gul (220, 200, 10)
        assertEquals(0xFFDCC80A.toInt(), raster.argbPixels[20 * 32 + 20])
    }

    private fun buildSyntheticRgbiCogTiff(): ByteArray {
        val tw = 16
        val th = 16
        val spp = 4
        val tileColors = arrayOf(
            intArrayOf(200, 30, 40, 128),  // tile (0,0)
            intArrayOf(20, 180, 60, 128),  // tile (1,0)
            intArrayOf(30, 50, 210, 128),  // tile (0,1)
            intArrayOf(220, 200, 10, 128)  // tile (1,1)
        )

        val compressedTiles = tileColors.map { rgba ->
            val raw = ByteArray(tw * th * spp)
            for (y in 0 until th) {
                for (x in 0 until tw) {
                    val idx = (y * tw + x) * spp
                    for (c in 0 until spp) {
                        raw[idx + c] = rgba[c].toByte()
                    }
                }
            }
            // Applicera TIFF Predictor = 2 (horisontell differens) baklänges per rad
            val rowStride = tw * spp
            for (y in 0 until th) {
                val rs = y * rowStride
                for (x in (rowStride - 1) downTo spp) {
                    raw[rs + x] = ((raw[rs + x].toInt() - raw[rs + x - spp].toInt()) and 0xFF).toByte()
                }
            }
            val deflater = java.util.zip.Deflater()
            deflater.setInput(raw)
            deflater.finish()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            deflater.end()
            out.toByteArray()
        }

        // Classic Little-Endian TIFF med 11 IFD-poster
        val entryCount = 11
        val ifdOffset = 8
        val afterIfd = ifdOffset + 2 + entryCount * 12 + 4
        val bpsOffset = afterIfd                  // 4 shorts = 8 bytes
        val offsetsArrayPos = bpsOffset + 8       // 4 longs = 16 bytes
        val countsArrayPos = offsetsArrayPos + 16 // 4 longs = 16 bytes
        val tileDataStart = countsArrayPos + 16

        val tileOffsets = IntArray(4)
        var cursor = tileDataStart
        for (i in 0 until 4) {
            tileOffsets[i] = cursor
            cursor += compressedTiles[i].size
        }

        val bb = java.nio.ByteBuffer.allocate(cursor).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put('I'.code.toByte()).put('I'.code.toByte())
        bb.putShort(42)
        bb.putInt(ifdOffset)

        bb.putShort(entryCount.toShort())
        fun putEntry(tag: Int, type: Int, count: Int, valueOrOffset: Int) {
            bb.putShort(tag.toShort())
            bb.putShort(type.toShort())
            bb.putInt(count)
            bb.putInt(valueOrOffset)
        }
        putEntry(256, 4, 1, 32)             // ImageWidth
        putEntry(257, 4, 1, 32)             // ImageLength
        putEntry(258, 3, 4, bpsOffset)      // BitsPerSample = [8,8,8,8]
        putEntry(259, 3, 1, 8)              // Compression = Deflate
        putEntry(277, 3, 1, 4)              // SamplesPerPixel = 4 (RGBI)
        putEntry(284, 3, 1, 1)              // PlanarConfiguration = Chunky
        putEntry(317, 3, 1, 2)              // Predictor = Horizontal differencing
        putEntry(322, 4, 1, tw)             // TileWidth
        putEntry(323, 4, 1, th)             // TileLength
        putEntry(324, 4, 4, offsetsArrayPos)// TileOffsets
        putEntry(325, 4, 4, countsArrayPos) // TileByteCounts
        bb.putInt(0) // Next IFD = 0

        // BitsPerSample
        repeat(4) { bb.putShort(8) }
        // TileOffsets
        tileOffsets.forEach { bb.putInt(it) }
        // TileByteCounts
        compressedTiles.forEach { bb.putInt(it.size) }
        // Tile payloads
        compressedTiles.forEach { bb.put(it) }

        return bb.array()
    }

    private fun withNmeaChecksum(body: String): String {
        val checksum = body.fold(0) { acc, c -> acc xor c.code }
        return "\$$body*%02X".format(checksum)
    }

    @Test
    fun testNmeaGsaGsvAndSatelliteTracker() {
        // NMEA 4.11 GSA med systemId = 1 (GPS) och PDOP/HDOP/VDOP
        val gsaGps = withNmeaChecksum("GNGSA,A,3,05,12,24,,,,,,,,,,1.45,0.78,1.22,1")
        val gsaGal = withNmeaChecksum("GNGSA,A,3,11,19,,,,,,,,,,,1.45,0.78,1.22,3")

        val parsedGpsGsa = NmeaParser.parseGsa(gsaGps)
        assertNotNull(parsedGpsGsa)
        assertEquals(3, parsedGpsGsa!!.fixMode)
        assertEquals(1.45, parsedGpsGsa.pdop!!, 1e-6)
        assertEquals(0.78, parsedGpsGsa.hdop!!, 1e-6)
        assertEquals(1.22, parsedGpsGsa.vdop!!, 1e-6)
        assertEquals(1, parsedGpsGsa.systemId)
        assertEquals(setOf(5, 12, 24), parsedGpsGsa.usedPrns)

        val parsedGalGsa = NmeaParser.parseGsa(gsaGal)
        assertNotNull(parsedGalGsa)
        assertEquals(3, parsedGalGsa!!.systemId)

        // Multi-sentence GPS GSV (med NMEA 4.11 signalId = 1) + Galileo GSV
        val gsvGp1 = withNmeaChecksum("GPGSV,2,1,05,05,72,045,42,12,45,180,39,24,15,270,35,31,10,315,22,1")
        val gsvGp2 = withNmeaChecksum("GPGSV,2,2,05,08,85,010,44,1")
        val gsvGa1 = withNmeaChecksum("GAGSV,1,1,02,11,60,090,41,19,20,210,33,7")

        val tracker = GnssSatelliteTracker()
        val t0 = 1_000_000L
        tracker.onGsa(parsedGpsGsa, t0)
        tracker.onGsa(parsedGalGsa, t0)

        assertFalse(tracker.onGsv(NmeaParser.parseGsv(gsvGp1)!!, t0))
        assertTrue(tracker.onGsv(NmeaParser.parseGsv(gsvGp2)!!, t0))
        assertTrue(tracker.onGsv(NmeaParser.parseGsv(gsvGa1)!!, t0))

        val dop = tracker.currentDop()
        assertEquals(0.78, dop.hdop!!, 1e-6)
        assertEquals(1.22, dop.vdop!!, 1e-6)
        assertEquals(1.45, dop.pdop!!, 1e-6)
        assertEquals("3D", dop.fixModeLabel())

        val sats = tracker.currentSatellites(t0 + 100L)
        assertEquals(7, sats.size)

        val satG12 = sats.first { it.constellation == GnssConstellation.GPS && it.prn == 12 }
        assertTrue(satG12.usedInFix)
        assertEquals(45, satG12.elevationDeg)
        assertEquals(180, satG12.azimuthDeg)

        val satG31 = sats.first { it.constellation == GnssConstellation.GPS && it.prn == 31 }
        assertFalse(satG31.usedInFix)

        val satE11 = sats.first { it.constellation == GnssConstellation.GALILEO && it.prn == 11 }
        assertTrue(satE11.usedInFix)
        assertEquals("E11", satE11.shortLabel())
    }

    @Test
    fun testSkyplotPolarProjection() {
        // Zenith (90° elevation) -> exakt i mitten (0, 0)
        val zenith = SkyplotView.polarToNormalized(90.0, 123.0)
        assertEquals(0.0, zenith.first, 1e-9)
        assertEquals(0.0, zenith.second, 1e-9)

        // Horisont (0° elevation) i norr (0°) -> (0, 1)
        val north = SkyplotView.polarToNormalized(0.0, 0.0)
        assertEquals(0.0, north.first, 1e-9)
        assertEquals(1.0, north.second, 1e-9)

        // Horisont i öster (90°) -> (1, 0)
        val east = SkyplotView.polarToNormalized(0.0, 90.0)
        assertEquals(1.0, east.first, 1e-9)
        assertEquals(0.0, east.second, 1e-9)

        // Horisont i söder (180°) -> (0, -1)
        val south = SkyplotView.polarToNormalized(0.0, 180.0)
        assertEquals(0.0, south.first, 1e-9)
        assertEquals(-1.0, south.second, 1e-9)

        // Horisont i väster (270°) -> (-1, 0)
        val west = SkyplotView.polarToNormalized(0.0, 270.0)
        assertEquals(-1.0, west.first, 1e-9)
        assertEquals(0.0, west.second, 1e-9)

        // 45° elevation i öster -> halvvägs ut (0.5, 0)
        val midEast = SkyplotView.polarToNormalized(45.0, 90.0)
        assertEquals(0.5, midEast.first, 1e-9)
        assertEquals(0.0, midEast.second, 1e-9)
    }

    @Test
    fun testCsvExporterAppendWithoutOverwrite() {
        val tempFile = File.createTempFile("gnss_test_", ".csv")
        tempFile.delete() // Börja utan fil

        try {
            val t1 = Instant.parse("2026-12-28T07:45:12Z")
            val avg1 = AveragedPosition(
                meanNorthing = 6580123.456,
                meanEasting = 674321.789,
                meanHeightRh2000 = 25.321,
                sampleCount = 15,
                stdDevNorthing = 0.006,
                stdDevEasting = 0.008,
                stdDevHeight = 0.018
            )
            val row1 = PositionCsvExporter.formatCsvRow(
                timestampUtc = t1,
                mean = avg1,
                fixLabel = "RTK Fix",
                hdop = 0.72,
                vdop = 1.15,
                pdop = 1.36,
                gstHrmsM = 0.015,
                gstVrmsM = 0.021
            )

            // Första sparningen skapar filen med header + rad 1
            val existedFirst = PositionCsvExporter.appendToFile(tempFile, row1)
            assertFalse(existedFirst)

            // Andra sparningen får INTE skriva över, utan bara lägga till rad 2 (utan GST/spridning)
            val t2 = Instant.parse("2026-12-28T07:46:30Z")
            val avg2 = AveragedPosition(6580124.000, 674322.000, 25.400, 1)
            val row2 = PositionCsvExporter.formatCsvRow(t2, avg2, "RTK Float", 1.10, 1.80, 2.11)

            val existedSecond = PositionCsvExporter.appendToFile(tempFile, row2)
            assertTrue(existedSecond)

            val lines = tempFile.readLines(Charsets.UTF_8)
            assertEquals(3, lines.size)
            assertEquals(PositionCsvExporter.CSV_HEADER, lines[0])
            assertEquals(
                "2026-12-28,07:45:12,6580123.456,674321.789,25.321,15,RTK Fix,0.72,1.15,1.36,0.0150,0.0210,0.0100,0.0180",
                lines[1]
            )
            assertEquals(
                "2026-12-28,07:46:30,6580124.000,674322.000,25.400,1,RTK Float,1.10,1.80,2.11,,,,",
                lines[2]
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testScreenOrientationModeMapping() {
        assertEquals(
            com.gnss.ntrip.data.ScreenOrientationMode.AUTO,
            com.gnss.ntrip.data.ScreenOrientationMode.fromKey(null)
        )
        assertEquals(
            com.gnss.ntrip.data.ScreenOrientationMode.AUTO,
            com.gnss.ntrip.data.ScreenOrientationMode.fromKey("okand")
        )
        assertEquals(
            com.gnss.ntrip.data.ScreenOrientationMode.PORTRAIT,
            com.gnss.ntrip.data.ScreenOrientationMode.fromKey("portrait")
        )
        assertEquals(
            com.gnss.ntrip.data.ScreenOrientationMode.LANDSCAPE,
            com.gnss.ntrip.data.ScreenOrientationMode.fromKey("landscape")
        )
    }

    @Test
    fun testTargetDistanceCalculator2d() {
        // Stöd för punkt, svenskt kommatecken, mellanslag och avslutande "m"
        assertEquals(
            6580123.45,
            com.gnss.ntrip.geodesy.TargetDistanceCalculator.parseCoordinate("6580123,45")!!,
            1e-9
        )
        assertEquals(
            674321.5,
            com.gnss.ntrip.geodesy.TargetDistanceCalculator.parseCoordinate(" 674 321.5 m ")!!,
            1e-9
        )
        assertNull(com.gnss.ntrip.geodesy.TargetDistanceCalculator.parseCoordinate(""))
        assertNull(com.gnss.ntrip.geodesy.TargetDistanceCalculator.parseCoordinate("abc"))

        // 3-4-5-triangel i SWEREF 99 TM (3 m norrut, 4 m österut -> exakt 5,000 m, NO)
        val offset = com.gnss.ntrip.geodesy.TargetDistanceCalculator.compute2d(
            meanNorthing = 6580000.0,
            meanEasting = 674000.0,
            targetNorthing = 6580003.0,
            targetEasting = 674004.0
        )
        assertEquals(5.0, offset.distanceMeters, 1e-9)
        assertEquals(3.0, offset.deltaNorthing, 1e-9)
        assertEquals(4.0, offset.deltaEasting, 1e-9)
        assertEquals("NÖ", offset.compassDirection())
        assertTrue(offset.formatDistanceSummary().contains("Avstånd: 5.000 m"))

        // Kort avstånd (< 1 m) visar även centimeter
        val close = com.gnss.ntrip.geodesy.TargetDistanceCalculator.compute2d(
            meanNorthing = 6580000.0,
            meanEasting = 674000.0,
            targetNorthing = 6580000.0,
            targetEasting = 673999.75
        )
        assertEquals(0.25, close.distanceMeters, 1e-9)
        assertEquals(270.0, close.bearingDeg, 1e-9)
        assertEquals("V", close.compassDirection())
        assertTrue(close.formatDistanceSummary().contains("25.0 cm"))

        // Höjdskillnad (målhöjd − medelvärde) inklusive negativa höjder
        assertEquals(
            -1.25,
            com.gnss.ntrip.geodesy.TargetDistanceCalculator.parseCoordinate("-1,25")!!,
            1e-9
        )
        val dhHigher = com.gnss.ntrip.geodesy.TargetDistanceCalculator.computeHeightDiff(25.100, 25.450)
        assertEquals(0.350, dhHigher, 1e-9)
        assertTrue(com.gnss.ntrip.geodesy.TargetDistanceCalculator.formatHeightDiff(dhHigher).contains("+0.350 m"))
        assertTrue(com.gnss.ntrip.geodesy.TargetDistanceCalculator.formatHeightDiff(dhHigher).contains("mål högre"))

        val dhLower = com.gnss.ntrip.geodesy.TargetDistanceCalculator.computeHeightDiff(25.100, 22.600)
        assertEquals(-2.500, dhLower, 1e-9)
        assertTrue(com.gnss.ntrip.geodesy.TargetDistanceCalculator.formatHeightDiff(dhLower).contains("-2.500 m"))
        assertTrue(com.gnss.ntrip.geodesy.TargetDistanceCalculator.formatHeightDiff(dhLower).contains("mål lägre"))

        val dhSame = com.gnss.ntrip.geodesy.TargetDistanceCalculator.computeHeightDiff(10.0, 10.0)
        assertTrue(com.gnss.ntrip.geodesy.TargetDistanceCalculator.formatHeightDiff(dhSame).contains("samma höjd"))
    }

    @Test
    fun testNmeaGstParserAndAccuracyFormatting() {
        val gstSentence = withNmeaChecksum("GNGST,123519.00,0.025,0.012,0.009,45.0,0.009,0.012,0.021")
        val gst = NmeaParser.parseGst(gstSentence)
        assertNotNull(gst)
        assertEquals("GN", gst!!.talker)
        assertEquals(0.009, gst.latStdM!!, 1e-9)
        assertEquals(0.012, gst.lonStdM!!, 1e-9)
        assertEquals(0.021, gst.altStdM!!, 1e-9)
        // sqrt(0.009^2 + 0.012^2) = 0.015 m (1.5 cm)
        assertEquals(0.015, gst.hrmsMeters!!, 1e-9)
        assertEquals(0.021, gst.vrmsMeters!!, 1e-9)

        assertEquals("0.8 cm", NmeaParser.formatAccuracyMeters(0.008))
        assertEquals("1.5 cm", NmeaParser.formatAccuracyMeters(0.015))
        assertEquals("1.45 m", NmeaParser.formatAccuracyMeters(1.45))

        val gpGst = withNmeaChecksum("GPGST,123520.00,0.50,1.20,0.80,10.0,0.60,0.80,1.50")
        val parsedGp = NmeaParser.parseGst(gpGst)
        assertNotNull(parsedGp)
        assertEquals(1.0, parsedGp!!.hrmsMeters!!, 1e-9)
        assertEquals("1.00 m", NmeaParser.formatAccuracyMeters(parsedGp.hrmsMeters!!))
    }

    @Test
    fun testPositionAveragerEmpiricalSpread() {
        val avg = PositionAverager()
        // Första provet -> ingen standardavvikelse än (kräver minst 2)
        val r1 = avg.addSample(Sweref99TmPosition(6580000.000, 674000.000, 25.000, 48.0, 23.0))
        assertNull(r1.stdDevNorthing)
        assertNull(r1.hrmsMeters)
        assertNull(r1.vrmsMeters)

        // Symmetriska prover med stora SWEREF 99 TM-koordinater (Welford ska vara numeriskt exakt)
        // N: 0, +0.02, -0.02 -> stickprovs-std = 0.02 m (2.0 cm)
        // E: 0, +0.00, +0.00 -> std = 0.0 m; lägg +0.02 och -0.02 för N & E:
        avg.reset()
        avg.addSample(Sweref99TmPosition(6580123.000, 674321.000, 25.000, 48.0, 23.0))
        avg.addSample(Sweref99TmPosition(6580123.020, 674321.040, 25.060, 48.06, 23.0))
        val r3 = avg.addSample(Sweref99TmPosition(6580122.980, 674320.960, 24.940, 47.94, 23.0))

        assertEquals(3, r3.sampleCount)
        assertEquals(6580123.000, r3.meanNorthing, 1e-9)
        assertEquals(674321.000, r3.meanEasting, 1e-9)
        assertEquals(25.000, r3.meanHeightRh2000, 1e-9)
        // Stickprovs-std för [-a, 0, +a] är sqrt((2a^2)/2) = a
        assertEquals(0.020, r3.stdDevNorthing!!, 1e-9)
        assertEquals(0.040, r3.stdDevEasting!!, 1e-9)
        assertEquals(0.060, r3.stdDevHeight!!, 1e-9)
        assertEquals(hypot(0.020, 0.040), r3.hrmsMeters!!, 1e-9)
        assertEquals(0.060, r3.vrmsMeters!!, 1e-9)

        avg.reset()
        assertNull(avg.current())
    }

    @Test
    fun testJonosfarDirektClientParsingAndThresholds() {
        val url = JonosfarDirektClient.buildLatestUrl(59.329300, 18.068600)
        assertEquals(
            "https://api.lantmateriet.se/iono/1.0/variabilities/latest?latitude=59.329300&longitude=18.068600",
            url
        )

        val sampleJson = """
            {"gpsTime": "2025-11-07T23:59:30", "variability": 7.98280972865733}
        """.trimIndent()
        val reading = JonosfarDirektClient.parseLatestResponse(sampleJson)
        assertEquals("2025-11-07T23:59:30", reading.gpsTime)
        assertEquals("23:59:30", reading.formattedTimeShort())
        assertEquals(7.98280972865733, reading.variabilityMm, 1e-9)
        assertEquals(JonosfarLevel.LOW, reading.assessment.level)
        assertEquals(JonosfarDirektClient.EXPLANATION_LOW, reading.assessment.explanation)

        // Gränsvärden enligt Swepos jonosfärsmonitor: < 10, 10..20, > 20
        val lowEdge = JonosfarDirektClient.assessVariability(9.99)
        assertEquals(JonosfarLevel.LOW, lowEdge.level)
        assertEquals(JonosfarDirektClient.EXPLANATION_LOW, lowEdge.explanation)

        val modLower = JonosfarDirektClient.assessVariability(10.0)
        assertEquals(JonosfarLevel.MODERATE, modLower.level)
        assertEquals(JonosfarDirektClient.EXPLANATION_MODERATE, modLower.explanation)

        val modUpper = JonosfarDirektClient.assessVariability(20.0)
        assertEquals(JonosfarLevel.MODERATE, modUpper.level)
        assertEquals(JonosfarDirektClient.EXPLANATION_MODERATE, modUpper.explanation)

        val highEdge = JonosfarDirektClient.assessVariability(20.01)
        assertEquals(JonosfarLevel.HIGH, highEdge.level)
        assertEquals(JonosfarDirektClient.EXPLANATION_HIGH, highEdge.explanation)
    }

    @Test
    fun testJonosfarAutoFetchScheduleAndNetworkRecovery() {
        val min = 60_000L
        assertEquals(15L * min, JonosfarDirektClient.SUCCESS_REFRESH_INTERVAL_MS)
        assertEquals(1L * min, JonosfarDirektClient.FAILURE_RETRY_INTERVAL_MS)

        // 1. Aldrig hämtat tidigare -> hämta direkt
        assertTrue(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 1_000L,
                lastSuccessMs = 0L,
                lastAttemptMs = 0L,
                lastAttemptFailed = false,
                isFetchInProgress = false
            )
        )

        // 2. Pågående hämtning -> starta aldrig dubblett
        assertFalse(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 1_000L,
                lastSuccessMs = 0L,
                lastAttemptMs = 0L,
                lastAttemptFailed = false,
                isFetchInProgress = true,
                networkJustBecameAvailable = true
            )
        )

        // 3. Första försöket misslyckades (t.ex. offline): vänta 1 min vid vanlig GGA,
        //    men hämta DIREKT om internet blir tillgängligt efter t.ex. 10 sekunder
        assertFalse(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 1_000L + 10_000L,
                lastSuccessMs = 0L,
                lastAttemptMs = 1_000L,
                lastAttemptFailed = true,
                isFetchInProgress = false,
                networkJustBecameAvailable = false
            )
        )
        assertTrue(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 1_000L + 10_000L,
                lastSuccessMs = 0L,
                lastAttemptMs = 1_000L,
                lastAttemptFailed = true,
                isFetchInProgress = false,
                networkJustBecameAvailable = true
            )
        )
        // Fallback-omförsök efter 1 minut
        assertTrue(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 1_000L + min,
                lastSuccessMs = 0L,
                lastAttemptMs = 1_000L,
                lastAttemptFailed = true,
                isFetchInProgress = false,
                networkJustBecameAvailable = false
            )
        )

        // 4. Efter lyckad hämtning: vänta 15 minuter (även vid nätverksbyte t.ex. WiFi->4G)
        assertFalse(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 10_000L + 14L * min,
                lastSuccessMs = 10_000L,
                lastAttemptMs = 10_000L,
                lastAttemptFailed = false,
                isFetchInProgress = false,
                networkJustBecameAvailable = true
            )
        )
        assertTrue(
            JonosfarDirektClient.shouldAutoFetch(
                nowMs = 10_000L + 15L * min,
                lastSuccessMs = 10_000L,
                lastAttemptMs = 10_000L,
                lastAttemptFailed = false,
                isFetchInProgress = false,
                networkJustBecameAvailable = false
            )
        )
    }

    @Test
    fun testUbxStreamDemuxerAndRawLogger() {
        // UTC-filnamn format: yyyyMMdd_HHmmss.ubx
        val ts = Instant.parse("2026-12-29T18:55:30Z")
        assertEquals("20261229_185530.ubx", com.gnss.ntrip.data.UbxRawLogger.formatFileNameUtc(ts))
        assertEquals("512 B", com.gnss.ntrip.data.UbxRawLogger.formatByteCount(512))
        assertEquals("2.0 kB", com.gnss.ntrip.data.UbxRawLogger.formatByteCount(2048))

        // Bygg en UBX-RXM-RAWX-ram med bl.a. '$' (0x24) och '\n' (0x0A) inuti payload
        // samt en UBX-RXM-SFRBX-ram och en skadad UBX-ram + en giltig NMEA-mening emellan
        val rawxPayload = byteArrayOf(0x01, 0x24, 0x0A, 0x0D, 0x55, 0xAA.toByte(), 0x10, 0x20)
        val rawxFrame = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(
            com.gnss.ntrip.gnss.UbxFrame.CLASS_RXM,
            com.gnss.ntrip.gnss.UbxFrame.ID_RXM_RAWX,
            rawxPayload
        )
        val sfrbxPayload = byteArrayOf(0x00, 0x05, 0x01, 0x02, 0x03, 0x04)
        val sfrbxFrame = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(
            com.gnss.ntrip.gnss.UbxFrame.CLASS_RXM,
            com.gnss.ntrip.gnss.UbxFrame.ID_RXM_SFRBX,
            sfrbxPayload
        )
        // Skadad ram (fel checksumma -> ska INTE sparas) utan '$'/radbrytning
        val badPayload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val badFrame = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(
            com.gnss.ntrip.gnss.UbxFrame.CLASS_RXM,
            com.gnss.ntrip.gnss.UbxFrame.ID_RXM_RAWX,
            badPayload
        ).also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }

        val nmeaSentence = withNmeaChecksum("GNGGA,123519.00,5919.7610,N,01804.1160,E,4,12,0.7,25.40,M,23.01,M,1.0,0000")
        val combined = rawxFrame + (nmeaSentence + "\r\n").toByteArray(Charsets.US_ASCII) + badFrame + sfrbxFrame

        // Mata in i små BLE-liknande bitar (7 bytes åt gången) för att testa splittrade ramar
        val demuxer = com.gnss.ntrip.gnss.UbxStreamDemuxer()
        val nmeaAssembler = NmeaLineAssembler()
        val extractedUbx = mutableListOf<com.gnss.ntrip.gnss.UbxFrame>()
        val extractedNmea = mutableListOf<String>()

        var offset = 0
        while (offset < combined.size) {
            val end = minOf(offset + 7, combined.size)
            val chunk = combined.copyOfRange(offset, end)
            val res = demuxer.feed(chunk)
            extractedUbx.addAll(res.ubxFrames)
            if (res.nonUbxBytes.isNotEmpty()) {
                extractedNmea.addAll(nmeaAssembler.append(res.nonUbxBytes))
            }
            offset = end
        }

        // Endast de 2 giltiga UBX-ramarna (RAWX + SFRBX) ska ha extraherats; den skadade filtrerades bort
        assertEquals(2, extractedUbx.size)
        assertTrue(extractedUbx[0].isRxmRawx)
        assertFalse(extractedUbx[0].isRxmSfrbx)
        assertTrue(extractedUbx[0].rawBytes.contentEquals(rawxFrame))

        assertTrue(extractedUbx[1].isRxmSfrbx)
        assertFalse(extractedUbx[1].isRxmRawx)
        assertTrue(extractedUbx[1].rawBytes.contentEquals(sfrbxFrame))

        // NMEA-meningen ska ha passerat opåverkad av 0x24 ('$') och 0x0A ('\n') inuti giltig RAWX-payload
        assertEquals(1, extractedNmea.size)
        val gga = NmeaParser.parseGga(extractedNmea[0])
        assertNotNull(gga)
        assertEquals(4, gga!!.fixQuality)

        // Testa UbxRawLogger mot en temporär .ubx-fil
        val tmpFile = File.createTempFile("gnss_test_", ".ubx")
        try {
            val logger = com.gnss.ntrip.data.UbxRawLogger()
            logger.startToFile(tmpFile)
            assertTrue(logger.isLogging)
            for (f in extractedUbx) {
                logger.writeFrame(f)
            }
            val finalStats = logger.stop()
            assertNotNull(finalStats)
            assertFalse(logger.isLogging)
            assertEquals(2L, finalStats!!.totalFrames)
            assertEquals(1L, finalStats.rawxFrames)
            assertEquals(1L, finalStats.sfrbxFrames)
            assertEquals((rawxFrame.size + sfrbxFrame.size).toLong(), finalStats.totalBytes)

            val savedBytes = tmpFile.readBytes()
            assertTrue(savedBytes.contentEquals(rawxFrame + sfrbxFrame))
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun testNmeaChecksumRequiredAndMissingGeoidNoDoubleSubtraction() {
        // 1. Avklippt GGA-mening utan *checksum ska förkastas helt
        val truncatedGga = "\$GNGGA,123519.00,5919.7610,N,01804.1160,E,4,12,0.7,157.50,M,"
        assertNull(NmeaParser.parseGga(truncatedGga))
        assertNull(NmeaParser.parseGgaFixQuality(truncatedGga))

        // 2. Giltig (checksummeverifierad) GGA som saknar geoidseparation (fält 11 tomt)
        //    får INTE orsaka dubbel subtraktion av SWEN17_RH2000 (~23–36 m fel!)
        val noGeoidGgaSentence = withNmeaChecksum(
            "GNGGA,123519.00,5742.5340,N,01158.4760,E,4,12,0.7,157.50,M,,M,1.0,0000"
        )
        val gga = NmeaParser.parseGga(noGeoidGgaSentence)
        assertNotNull(gga)
        assertNull(gga!!.geoidSeparation)
        assertFalse(gga.hasEllipsoidalHeight)

        val assetFile = File("src/main/assets/${Swen17GeoidModel.ASSET_FILE_NAME}")
        val model = FileInputStream(assetFile).use { Swen17GeoidModel.loadFromStream(it) }

        val pos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = GeodeticCoordinate(gga.latitudeDeg, gga.longitudeDeg, gga.ellipsoidalHeight),
            isAlreadySweref99 = true,
            geoidModel = model,
            fallbackMslHeight = gga.altitudeMsl,
            hasEllipsoidalHeight = gga.hasEllipsoidalHeight
        )
        assertNull(pos.geoidUndulation)
        // Ska behålla NMEA MSL-höjden (157.50 m) istället för att dra bort ~35.8 m en gång till!
        assertEquals(157.50, pos.rh2000Height, 1e-6)
    }

    @Test
    fun testPositionAveragerNeverMixesRh2000AndMsl() {
        // 1. Medan SWEN17 laddas -> vänta (lägg inte in MSL i medelvärdet)
        assertFalse(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = false,
                geoidLoadFailed = false,
                isInsideSwen17 = false,
                hasSwen17Height = false,
                averagerHasSwen17Samples = null
            )
        )

        // 2. Inom Sverige (SWEN17-området) utan SWEN17-höjd (t.ex. GGA saknar fält 11) -> hoppa över!
        assertFalse(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = true,
                geoidLoadFailed = false,
                isInsideSwen17 = true,
                hasSwen17Height = false,
                averagerHasSwen17Samples = null
            )
        )
        assertFalse(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = true,
                geoidLoadFailed = false,
                isInsideSwen17 = true,
                hasSwen17Height = false,
                averagerHasSwen17Samples = true
            )
        )

        // 3. Inom Sverige med giltig SWEN17-höjd -> inkludera!
        assertTrue(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = true,
                geoidLoadFailed = false,
                isInsideSwen17 = true,
                hasSwen17Height = true,
                averagerHasSwen17Samples = null
            )
        )

        // 4. Utanför Sverige: MSL tillåts om medelvärdet är tomt eller redan använder MSL,
        //    men blandas aldrig in i ett pågående RH 2000-medelvärde.
        assertTrue(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = true,
                geoidLoadFailed = false,
                isInsideSwen17 = false,
                hasSwen17Height = false,
                averagerHasSwen17Samples = null
            )
        )
        assertFalse(
            PositionAverager.shouldIncludeInAverage(
                geoidModelLoaded = true,
                geoidLoadFailed = false,
                isInsideSwen17 = false,
                hasSwen17Height = false,
                averagerHasSwen17Samples = true
            )
        )

        // Verifiera att PositionAverager spårar och nollställer currentHeightUsesSwen17()
        val avg = PositionAverager()
        assertNull(avg.currentHeightUsesSwen17())
        avg.addSample(Sweref99TmPosition(6580000.0, 674000.0, 25.0, 48.0, 23.0))
        assertEquals(true, avg.currentHeightUsesSwen17())
        avg.reset()
        assertNull(avg.currentHeightUsesSwen17())
    }

    @Test
    fun testRtcmAntennaDescriptorAndBasePcoCatalog() {
        // 1. Ladda officiella EPN20/IGS20-tabellen ur assets
        val pcoFile = File("src/main/assets/${com.gnss.ntrip.geodesy.AntennaPcoCatalog.ASSET_FILE_NAME}")
        assertTrue("ANTEX PCO-tabellen saknas: ${pcoFile.absolutePath}", pcoFile.exists())
        val catalog = FileInputStream(pcoFile).use {
            com.gnss.ntrip.geodesy.AntennaPcoCatalog.loadFromStream(it)
        }
        assertTrue("Förväntade >400 kalibrerade antenner", catalog.size > 400)

        // Exakt träff (LEIAR25.R3 LEIT: L1=160.96, L2=157.79 -> medel ~159.38 mm)
        val leiar = catalog.lookup("LEIAR25.R3      LEIT")
        assertNotNull(leiar)
        assertFalse(leiar!!.usedNoneRadomeFallback)
        assertEquals(0.159375, leiar.entry.upMeters, 0.0005)

        // SWEPOS/EUREF chokering med OSOD-radom -> faller tillbaka till NONE per IGS/EPN-regel
        val javOsod = catalog.lookup("JAVRINGANT_DM   OSOD")
        assertNotNull(javOsod)
        assertTrue(javOsod!!.usedNoneRadomeFallback)
        assertEquals("JAVRINGANT_DM NONE", javOsod.matchedKey)
        assertEquals(0.10396, javOsod.entry.upMeters, 0.0005)

        val aoadOsod = catalog.lookup("AOAD/M_T        OSOD")
        assertNotNull(aoadOsod)
        assertTrue(aoadOsod!!.usedNoneRadomeFallback)
        assertEquals("AOAD/M_T NONE", aoadOsod.matchedKey)
        assertEquals(0.10610, aoadOsod.entry.upMeters, 0.0005)

        // Swepos nätverks-RTK nollantenn -> 0 mm
        val nullAnt = catalog.lookup("ADVNULLANTENNA  NONE")
        assertNotNull(nullAnt)
        assertTrue(nullAnt!!.entry.isZeroAntenna)
        assertEquals(0.0, nullAnt.entry.upMeters, 1e-6)

        // 2. Testa avkodning av RTCM 3 meddelande 1033 (antenn + serienummer + mottagare)
        val antDesc = "JAVRINGANT_DM   OSOD".toByteArray(Charsets.US_ASCII)
        val antSer = "00123".toByteArray(Charsets.US_ASCII)
        val rcvType = "SEPT POLARX5".toByteArray(Charsets.US_ASCII)
        val msgType = 1033
        val stationId = 42
        val payload = byteArrayOf(
            ((msgType ushr 4) and 0xFF).toByte(),
            (((msgType and 0x0F) shl 4) or ((stationId ushr 8) and 0x0F)).toByte(),
            (stationId and 0xFF).toByte(),
            antDesc.size.toByte()
        ) + antDesc + byteArrayOf(
            0x00, // setupId
            antSer.size.toByte()
        ) + antSer + byteArrayOf(
            rcvType.size.toByte()
        ) + rcvType + byteArrayOf(0x00, 0x00) // fwLen=0, rcvSerLen=0

        val header = byteArrayOf(
            0xD3.toByte(),
            ((payload.size ushr 8) and 0x03).toByte(),
            (payload.size and 0xFF).toByte()
        )
        val withoutCrc = header + payload
        val crc = Rtcm3Parser.crc24q(withoutCrc, 0, withoutCrc.size)
        val frame = withoutCrc + byteArrayOf(
            ((crc ushr 16) and 0xFF).toByte(),
            ((crc ushr 8) and 0xFF).toByte(),
            (crc and 0xFF).toByte()
        )

        val parser = Rtcm3Parser()
        val msgs = parser.feed(frame)
        assertEquals(1, msgs.size)
        assertEquals(1033, msgs[0].messageType)
        val info = msgs[0].antennaInfo
        assertNotNull(info)
        assertEquals(42, info!!.stationId)
        assertEquals("JAVRINGANT_DM   OSOD", info.antennaDescriptor)
        assertEquals("00123", info.antennaSerialNumber)
        assertEquals("SEPT POLARX5", info.receiverTypeDescriptor)

        // 3. Verifiera att positiv basantenn-PCO höjer RH 2000-höjden med exakt +PCO_Up
        val geoidFile = File("src/main/assets/${Swen17GeoidModel.ASSET_FILE_NAME}")
        val geoid = FileInputStream(geoidFile).use { Swen17GeoidModel.loadFromStream(it) }
        val baseCoord = GeodeticCoordinate(57.7089, 11.9746, 187.3765)
        val rawPos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = baseCoord,
            isAlreadySweref99 = true,
            geoidModel = geoid
        )
        val pcoPos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = baseCoord,
            isAlreadySweref99 = true,
            geoidModel = geoid,
            basePcoNorthM = javOsod.entry.northMeters,
            basePcoEastM = javOsod.entry.eastMeters,
            basePcoUpM = javOsod.entry.upMeters
        )
        assertEquals(javOsod.entry.upMeters, pcoPos.rh2000Height - rawPos.rh2000Height, 1e-6)
        assertEquals(javOsod.entry.northMeters, pcoPos.northing - rawPos.northing, 1e-6)
        assertEquals(javOsod.entry.eastMeters, pcoPos.easting - rawPos.easting, 1e-6)
    }

    @Test
    fun testRoverAntennaPhaseHeightParsingAndCorrection() {
        // 1. Tolkning av inmatad fashöjd i meter (punkt, kommatecken, tom, ogiltig, negativ)
        assertEquals(0.0, com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("")!!, 1e-9)
        assertEquals(0.0, com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("   ")!!, 1e-9)
        assertEquals(0.084, com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("0,084")!!, 1e-9)
        assertEquals(2.064, com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("2.064")!!, 1e-9)
        assertEquals(1.5, com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("1,5 m")!!, 1e-9)
        assertNull(com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("-0.1"))
        assertNull(com.gnss.ntrip.data.SettingsRepository.parseAntennaHeightMeters("abc"))

        // 2. Höjdkorrigering: basantennens PCO (+0.106 m) och egen fashöjd (-0.084 m)
        val geoidFile = File("src/main/assets/${Swen17GeoidModel.ASSET_FILE_NAME}")
        val geoid = FileInputStream(geoidFile).use { Swen17GeoidModel.loadFromStream(it) }
        val coord = GeodeticCoordinate(57.7089, 11.9746, 187.3765)

        val rawPos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = coord,
            isAlreadySweref99 = true,
            geoidModel = geoid
        )
        val correctedPos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = coord,
            isAlreadySweref99 = true,
            geoidModel = geoid,
            basePcoUpM = 0.106,
            roverAntennaHeightM = 0.084
        )
        assertEquals(0.022, correctedPos.rh2000Height - rawPos.rh2000Height, 1e-6)
        assertEquals(0.022, correctedPos.ellipsoidalHeight - rawPos.ellipsoidalHeight, 1e-6)
        assertEquals(rawPos.northing, correctedPos.northing, 1e-9)
        assertEquals(rawPos.easting, correctedPos.easting, 1e-9)

        // 3. Även utan SWEN17 (MSL-fallback) dras egen fashöjd bort
        val mslPos = Sweref99TmConverter.toSweref99TmAndRh2000(
            input = coord,
            isAlreadySweref99 = true,
            geoidModel = null,
            fallbackMslHeight = 151.719,
            roverAntennaHeightM = 0.084
        )
        assertEquals(151.635, mslPos.rh2000Height, 1e-6)
    }

    @Test
    fun testSecretBoxAesGcmRoundTripAndLegacyDetection() {
        val keyGen = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }
        val key1 = keyGen.generateKey()
        val key2 = keyGen.generateKey()

        // 1. Kryptering & dekryptering med svenska tecken och specialtecken
        val secret = "HemligtLösenord_ÅÄÖ!#2026"
        val enc1 = com.gnss.ntrip.data.SecretBox.encryptWithKey(key1, secret)
        val enc2 = com.gnss.ntrip.data.SecretBox.encryptWithKey(key1, secret)
        assertTrue(com.gnss.ntrip.data.SecretBox.isEncrypted(enc1))
        assertFalse("Klartext får aldrig synas i lagrat värde", enc1.contains(secret))
        assertFalse("Varje kryptering ska använda en unik slumpmässig IV", enc1 == enc2)

        val dec1 = com.gnss.ntrip.data.SecretBox.decryptWithKey(key1, enc1)
        assertFalse(dec1.failed)
        assertFalse(dec1.wasPlaintext)
        assertEquals(secret, dec1.plaintext)

        val dec2 = com.gnss.ntrip.data.SecretBox.decryptWithKey(key1, enc2)
        assertEquals(secret, dec2.plaintext)

        // 2. Äldre okrypterat lösenord detekteras för automatisk migrering
        val legacy = com.gnss.ntrip.data.SecretBox.decryptWithKey(key1, "gammalt_klartext_losen")
        assertFalse(legacy.failed)
        assertTrue(legacy.wasPlaintext)
        assertEquals("gammalt_klartext_losen", legacy.plaintext)

        // 3. Tom sträng -> tom sträng
        assertEquals("", com.gnss.ntrip.data.SecretBox.encryptWithKey(key1, ""))
        val emptyDec = com.gnss.ntrip.data.SecretBox.decryptWithKey(key1, "")
        assertFalse(emptyDec.failed)
        assertFalse(emptyDec.wasPlaintext)
        assertEquals("", emptyDec.plaintext)

        // 4. Fel nyckel eller manipulerad chiffertext nekas säkert utan krasch
        val wrongKey = com.gnss.ntrip.data.SecretBox.decryptWithKey(key2, enc1)
        assertTrue(wrongKey.failed)
        assertEquals("", wrongKey.plaintext)

        val tampered = enc1.dropLast(2) + "AA"
        val tamperedDec = com.gnss.ntrip.data.SecretBox.decryptWithKey(key1, tampered)
        assertTrue(tamperedDec.failed)
        assertEquals("", tamperedDec.plaintext)
    }

    @Test
    fun testRinexHeaderParserSweposCrinexAndGzip() {
        val sweposHeader = listOf(
            "     3.04           OBSERVATION DATA    M: Mixed            RINEX VERSION / TYPE",
            "ONS000SWE                                                   MARKER NAME         ",
            "  3370658.4870   711877.2240  5349786.9920                  APPROX POSITION XYZ ",
            "12345               AOAD/M_T        OSOD                    ANT # / TYPE        ",
            "        0.0030        0.0010       -0.0020                  ANTENNA: DELTA H/E/N",
            "THE COORDINATES ARE GIVEN IN SWEREF 99 (ETRS 89)            COMMENT             ",
            "                                                            END OF HEADER       "
        ).joinToString("\n")

        val info = com.gnss.ntrip.ppk.RinexHeaderParser.parseStream(
            sweposHeader.byteInputStream(Charsets.ISO_8859_1)
        )
        assertEquals("3.04", info.rinexVersion)
        assertEquals('O', info.fileTypeChar)
        assertTrue(info.isObservationFile)
        assertFalse(info.isCompactRinex)
        assertEquals("ONS000SWE", info.markerName)
        assertNotNull(info.approxPositionXyz)
        assertEquals(3370658.4870, info.approxPositionXyz!!.x, 1e-4)
        assertEquals(711877.2240, info.approxPositionXyz!!.y, 1e-4)
        assertEquals(5349786.9920, info.approxPositionXyz!!.z, 1e-4)
        assertEquals("AOAD/M_T OSOD", info.antennaType)
        assertEquals(0.0030, info.antennaDeltaH, 1e-6)
        assertEquals(0.0010, info.antennaDeltaE, 1e-6)
        assertEquals(-0.0020, info.antennaDeltaN, 1e-6)
        assertEquals(com.gnss.ntrip.ppk.RinexCoordFrameHint.SWEREF99_ETRS89, info.coordFrameHint)

        // Compact RINEX (.crx) + ITRF-kommentar komprimerad med GZIP
        val crxHeader = listOf(
            "3.0                 COMPACT RINEX FORMAT                    CRINEX VERS   / TYPE",
            "     3.04           OBSERVATION DATA    M: Mixed            RINEX VERSION / TYPE",
            "IGS000XXX                                                   MARKER NAME         ",
            "  3100000.0000  1000000.0000  5400000.0000                  APPROX POSITION XYZ ",
            "COORDINATES IN ITRF2020 EPOCH 2026.5                        COMMENT             ",
            "                                                            END OF HEADER       "
        ).joinToString("\n")

        val gzFile = File.createTempFile("rinex_test_", ".crx.gz")
        try {
            java.util.zip.GZIPOutputStream(java.io.FileOutputStream(gzFile)).use { gz ->
                gz.write(crxHeader.toByteArray(Charsets.ISO_8859_1))
            }
            val gzInfo = com.gnss.ntrip.ppk.RinexHeaderParser.parseFile(gzFile)
            assertTrue(gzInfo.isCompactRinex)
            assertTrue(gzInfo.isObservationFile)
            assertEquals("IGS000XXX", gzInfo.markerName)
            assertEquals(com.gnss.ntrip.ppk.RinexCoordFrameHint.ITRF_IGS, gzInfo.coordFrameHint)
        } finally {
            gzFile.delete()
        }
    }

    @Test
    fun testPpkPosParserAndConfigBuilder() {
        val posLines = listOf(
            "% program   : RTKLIB ver.demo5 b34k",
            "%  GPST                  latitude(deg) longitude(deg)  height(m)   Q  ns   sdn(m)   sde(m)   sdu(m)  sdne(m)  sdeu(m)  sdun(m) age(s)  ratio",
            "2026/12/30 10:00:00.000   57.708900100   11.974600200   187.3900   2  20   0.0450   0.0320   0.0810   0.0010  -0.0020   0.0030   1.00    1.4",
            "2026/12/30 10:00:01.000   57.708901000   11.974601000   187.3760   1  24   0.0012   0.0010   0.0021   0.0000   0.0000   0.0000   1.00   45.2",
            "2026/12/30 10:00:02.000   57.708901234   11.974601567   187.3765   1  28   0.0002   0.0001   0.0004   0.0000  -0.0001  -0.0001   2.00  139.3",
            "2026/12/30 10:00:03.000   57.708909999   11.974609999   187.4100   2  18   0.0500   0.0400   0.0900   0.0010   0.0010   0.0010   3.00    1.8"
        )

        val summary = com.gnss.ntrip.ppk.PpkPosParser.parseLines(posLines)
        assertNotNull(summary)
        assertEquals(4, summary!!.totalEpochs)
        assertEquals(2, summary.fixEpochs)
        assertEquals(2, summary.floatEpochs)
        assertEquals(0, summary.singleEpochs)
        assertEquals(50.0, summary.fixPercent, 1e-6)
        // Ska välja sista Q=1 (Fix)-epoken och inte låta en senare Q=2 (Float) skriva över
        assertEquals(1, summary.bestEpoch.quality)
        assertEquals(28, summary.bestEpoch.numSatellites)
        assertEquals(57.708901234, summary.bestEpoch.latitudeDeg, 1e-9)
        assertEquals(11.974601567, summary.bestEpoch.longitudeDeg, 1e-9)
        assertEquals(187.3765, summary.bestEpoch.ellipsoidalHeightM, 1e-6)
        assertEquals(139.3, summary.bestEpoch.ratio, 1e-6)

        // Kontrollera att RTKLIB-konfigurationen får rätt antennhöjder, PCO, filter och konstellationsmask
        val cfg = com.gnss.ntrip.ppk.PpkConfig(
            roverFile = File("dummy.ubx"),
            roverDisplayName = "dummy.ubx",
            baseFile = File("base.crx"),
            baseDisplayName = "base.crx",
            roverAntennaHeightM = 0.084,
            applyBaseAntennaPco = true,
            baseCoordinatesAreSweref99 = true,
            filterType = com.gnss.ntrip.ppk.PpkFilterType.COMBINED,
            elevationMaskDeg = 15,
            snrMaskDbHz = 30,
            useGps = true,
            useGlonass = false,
            useGalileo = true,
            useBeidou = true
        )
        // GPS(1) + GAL(8) + BDS(32) = 41
        assertEquals(41, cfg.navSysBitmask())

        val rtkConf = com.gnss.ntrip.ppk.PpkEngine.buildRtklibConfig(
            config = cfg,
            baseX = 3370658.4870,
            baseY = 711877.2240,
            baseZ = 5349786.9920,
            baseDelE = 0.0005,
            baseDelN = -0.0002,
            baseDelU = 0.0030 + 0.1061 // DELTA H + AOAD/M_T PCO
        )
        assertTrue(rtkConf.contains("pos1-posmode       =static"))
        assertTrue(rtkConf.contains("pos1-soltype       =combined"))
        assertTrue(rtkConf.contains("pos1-elmask        =15"))
        assertTrue(rtkConf.contains("pos1-snrmask_r     =on"))
        assertTrue(rtkConf.contains("pos1-snrmask_L1    =30,30,30,30,30,30,30,30,30"))
        assertTrue(rtkConf.contains("pos1-navsys        =41"))
        assertTrue(rtkConf.contains("ant1-antdelu       =0.0840"))
        assertTrue(rtkConf.contains("ant2-antdelu       =0.1091"))
        assertTrue(rtkConf.contains("ant2-anttype       =\n"))
    }

    @Test
    fun testHostNativePpkBinariesCrx2RnxAndHelp() {
        val hostBinDir = File("build/generated/ppkHostBin")
        val crx2rnx = File(hostBinDir, "libcrx2rnx.so")
        val convbin = File(hostBinDir, "libconvbin.so")
        val rnx2rtkp = File(hostBinDir, "librnx2rtkp.so")

        assertTrue("Host-binär saknas: ${crx2rnx.absolutePath}", crx2rnx.exists() && crx2rnx.canExecute())
        assertTrue("Host-binär saknas: ${convbin.absolutePath}", convbin.exists() && convbin.canExecute())
        assertTrue("Host-binär saknas: ${rnx2rtkp.absolutePath}", rnx2rtkp.exists() && rnx2rtkp.canExecute())

        // 1. Verifiera att crx2rnx packar upp en riktig Compact RINEX 3.0-fil till standard RINEX
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "ppk_crx_test_${System.nanoTime()}")
        tmpDir.mkdirs()
        try {
            val crxFile = File(tmpDir, "test_obs.crx")
            val crxContent = listOf(
                "3.0                 COMPACT RINEX FORMAT                    CRINEX VERS   / TYPE",
                "RNX2CRX ver.4.0.7                       30-Dec-26 10:00     CRINEX PROG / DATE  ",
                "     3.04           OBSERVATION DATA    G                   RINEX VERSION / TYPE",
                "TEST00SWE                                                   MARKER NAME         ",
                "  3370658.4870   711877.2240  5349786.9920                  APPROX POSITION XYZ ",
                "G    1 C1C                                                  SYS / # / OBS TYPES ",
                "                                                            END OF HEADER       ",
                "> 2026 12 30 10 00  0.0000000  0  1      G01",
                "&",
                "0&21234567890"
            ).joinToString("\n") + "\n"
            crxFile.writeText(crxContent, Charsets.US_ASCII)

            val proc = ProcessBuilder(crx2rnx.absolutePath, "-f", "-", crxFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val outText = proc.inputStream.bufferedReader(Charsets.US_ASCII).readText()
            val code = proc.waitFor()
            assertEquals("crx2rnx misslyckades: $outText", 0, code)
            assertTrue(outText.contains("RINEX VERSION / TYPE"))
            assertTrue(outText.contains("3370658.4870"))
            assertTrue(outText.contains("> 2026 12 30 10 00  0.0000000  0  1"))
            assertTrue(outText.contains("G01  21234567.890"))

            // 2. Verifiera att convbin och rnx2rtkp startar och svarar på -h
            val convHelp = ProcessBuilder(convbin.absolutePath, "-h").redirectErrorStream(true).start()
            val convOut = convHelp.inputStream.bufferedReader().readText()
            convHelp.waitFor()
            assertTrue("convbin -h oväntat svar: $convOut", convOut.contains("convbin"))

            val rtkHelp = ProcessBuilder(rnx2rtkp.absolutePath, "-?").redirectErrorStream(true).start()
            val rtkOut = rtkHelp.inputStream.bufferedReader().readText()
            rtkHelp.waitFor()
            assertTrue("rnx2rtkp -? oväntat svar: $rtkOut", rtkOut.contains("rnx2rtkp"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testUbxContainsNavigationDataDetection() {
        val rawxOnly = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(
            com.gnss.ntrip.gnss.UbxFrame.CLASS_RXM,
            com.gnss.ntrip.gnss.UbxFrame.ID_RXM_RAWX,
            byteArrayOf(0x01, 0x02, 0x03, 0x04)
        )
        val sfrbx = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(
            com.gnss.ntrip.gnss.UbxFrame.CLASS_RXM,
            com.gnss.ntrip.gnss.UbxFrame.ID_RXM_SFRBX,
            byteArrayOf(0x00, 0x05, 0x01, 0x02, 0x03, 0x04)
        )

        // Endast RAWX -> saknar navigationsdata
        assertFalse(
            com.gnss.ntrip.ppk.PpkEngine.ubxContainsNavigationData(rawxOnly.inputStream())
        )

        // RAWX + SFRBX -> har navigationsdata
        val combined = rawxOnly + sfrbx
        assertTrue(
            com.gnss.ntrip.ppk.PpkEngine.ubxContainsNavigationData(combined.inputStream())
        )

        // Även GZIP-komprimerad .ubx.gz med SFRBX detekteras
        val gzOut = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gzOut).use { it.write(combined) }
        assertTrue(
            com.gnss.ntrip.ppk.PpkEngine.ubxContainsNavigationData(gzOut.toByteArray().inputStream())
        )
    }

    @Test
    fun testRinexBaseDownloaderParsingAndRanking() {
        // 1. Datum -> år & dag på året (DOY) ur .ubx- och RINEX-filnamn
        val d1 = com.gnss.ntrip.ppk.RinexBaseDownloader.parseDateFromRoverName("20261230_101500.ubx")
        assertNotNull(d1)
        assertEquals(2026, d1!!.year)
        assertEquals(364, d1.dayOfYear)

        val d2 = com.gnss.ntrip.ppk.RinexBaseDownloader.parseDateFromRoverName("2024-03-01_test.ubx")
        assertNotNull(d2)
        assertEquals(2024, d2!!.year)
        assertEquals(61, d2.dayOfYear) // 2024 är skottår

        val d3 = com.gnss.ntrip.ppk.RinexBaseDownloader.parseDateFromRoverName("ONSA00SWE_R_20260020000_01D_30S_MO.rnx")
        assertNotNull(d3)
        assertEquals(2026, d3!!.year)
        assertEquals(2, d3.dayOfYear)

        assertNull(com.gnss.ntrip.ppk.RinexBaseDownloader.parseDateFromRoverName("min_matning.ubx"))

        // 2. Stationskod ur NTRIP-mountpoint (9 tecken + siffra, 9 tecken, nätverks-RTK filtreras bort)
        assertEquals(
            "ONSA00SWE",
            com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("ONSA00SWE0")
        )
        assertEquals(
            "MAR600SWE",
            com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("mar600swe0")
        )
        assertEquals(
            "SPT000SWE",
            com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("SPT000SWE")
        )
        assertNull(com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("MSM_GNSS"))
        assertNull(com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("RTCM3_GNSS"))
        assertNull(com.gnss.ntrip.ppk.RinexBaseDownloader.extractStationCodeFromMountpoint("VRS_RTCM3"))

        // Manuell överstyrning tar alltid företräde (och strippar ev. avslutande mountpoint-siffra)
        assertEquals(
            "ONS000SWE",
            com.gnss.ntrip.ppk.RinexBaseDownloader.resolveEffectiveStation("ONS000SWE0", "MSM_GNSS")
        )
        assertEquals(
            "ONSA00SWE",
            com.gnss.ntrip.ppk.RinexBaseDownloader.resolveEffectiveStation("", "ONSA00SWE0")
        )

        // 3. URL & katalogsökvägar för EUREF/BKG och Swepos SFTP
        assertEquals(
            "https://igs.bkg.bund.de/root_ftp/EUREF/obs/2026/364/",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildBkgDirectoryUrl(2026, 364)
        )
        assertEquals(
            "https://igs.bkg.bund.de/root_ftp/EUREF/obs/2026/002/",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildBkgDirectoryUrl(2026, 2)
        )
        assertEquals(
            "rinex3/2026/364",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildSweposDirectoryPath(2026, 364)
        )

        // 4. HTML-katalogtolkning & rangordning av kandidater (inkl. systerpelare 01SWE)
        val sampleHtml = """
            <html><body>
            <a href="../">Parent Directory</a>
            <a href="ONSA00SWE_R_20263640000_01D_MN.rnx.gz">MN</a>
            <a href="ONSA01SWE_R_20263640000_01D_30S_MO.crx.gz">MO 01</a>
            <a href="ONSA00SWE_S_20263640000_01D_30S_MO.crx.gz">MO 00 S</a>
            <a href="ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz">MO 00 R</a>
            <a href="MAR600SWE_R_20263640000_01D_30S_MO.crx.gz">MAR6</a>
            </body></html>
        """.trimIndent()
        val links = com.gnss.ntrip.ppk.RinexBaseDownloader.parseHtmlDirectoryLinks(sampleHtml)
        val candidates = com.gnss.ntrip.ppk.RinexBaseDownloader.filterAndRankCandidates(
            fileNames = links,
            stationQuery = "ONSA00SWE",
            year = 2026,
            doy = 364,
            source = com.gnss.ntrip.data.RinexDownloadSource.EUREF_BKG,
            remotePrefix = "https://igs.bkg.bund.de/root_ftp/EUREF/obs/2026/364/"
        )
        // Ska bara ta med ONSA* _MO-filer (ej MN, ej MAR6), med exakt ONSA00SWE _R_ först
        assertEquals(3, candidates.size)
        assertEquals("ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz", candidates[0].fileName)
        assertTrue(candidates[0].isExactStationMatch)
        assertEquals("ONSA00SWE_S_20263640000_01D_30S_MO.crx.gz", candidates[1].fileName)
        assertTrue(candidates[1].isExactStationMatch)
        assertEquals("ONSA01SWE_R_20263640000_01D_30S_MO.crx.gz", candidates[2].fileName)
        assertFalse(candidates[2].isExactStationMatch)

        // 5. Swepos-inloggning: egna uppgifter först, fallback till NTRIP bara för Swepos-host
        val ntripSwepos = com.gnss.ntrip.data.NtripSettings(
            casterHost = "nrtk-swepos.lm.se",
            username = "ntrip_user",
            password = "ntrip_pass"
        )
        val ntripEuref = com.gnss.ntrip.data.NtripSettings(
            casterHost = "euref-ip.net",
            username = "euref_user",
            password = "euref_pass"
        )
        val emptySwepos = com.gnss.ntrip.data.RinexDownloadSettings(
            source = com.gnss.ntrip.data.RinexDownloadSource.SWEPOS_SFTP
        )
        val ownSwepos = emptySwepos.copy(sweposUsername = "portal_user", sweposPassword = "portal_pass")

        assertEquals(
            Pair("portal_user", "portal_pass"),
            com.gnss.ntrip.ppk.RinexBaseDownloader.resolveSweposCredentials(ownSwepos, ntripSwepos)
        )
        assertEquals(
            Pair("ntrip_user", "ntrip_pass"),
            com.gnss.ntrip.ppk.RinexBaseDownloader.resolveSweposCredentials(emptySwepos, ntripSwepos)
        )
        assertNull(
            com.gnss.ntrip.ppk.RinexBaseDownloader.resolveSweposCredentials(emptySwepos, ntripEuref)
        )

        // 6. Direktprober för 9-teckens station (slipper ladda ner jättestor katalog-HTML)
        val probes = com.gnss.ntrip.ppk.RinexBaseDownloader.buildDirectProbeNames("ONSA00SWE", 2026, 364)
        assertEquals("ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz", probes[0])
        assertEquals("ONSA00SWE_S_20263640000_01D_30S_MO.crx.gz", probes[1])
        assertEquals("ONSA00SWE_R_20263640000_01D_30S_MO.rnx.gz", probes[2])

        // 7. EPN-HDC (Belgien) & BEV (Österrike) speglar
        assertEquals(
            "https://gnss.bev.gv.at/at.gv.bev.dc/data/obs/2026/364/",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildBevDirectoryUrl(2026, 364)
        )
        assertEquals(
            "https://epncb.oma.be/pub/RINEX/2026/364/",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildEpncbDirectoryUrl(2026, 364)
        )
        assertEquals(
            "https://gnss.be/pub/RINEX/2026/002/",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildGnssBeDirectoryUrl(2026, 2)
        )
        assertEquals(
            "https://gnss.be/api/v1/epn/station-data/ONSA00SWE?rinexVersion=latest&startDate=2026-12-30&endDate=2026-12-30",
            com.gnss.ntrip.ppk.RinexBaseDownloader.buildGnssBeStationApiUrl(
                "onsa00swe",
                java.time.LocalDate.of(2026, 12, 30)
            )
        )

        val apiJson = """
            [
              {
                "DOY": 364,
                "date": "2026-12-30",
                "filename": "onsa3640.26d.Z",
                "rinexVersion": "2",
                "stationId": "ONSA00SWE",
                "url": "https://epncb.oma.be/pub/RINEX/2026/364/onsa3640.26d.Z",
                "year": 2026
              },
              {
                "DOY": 364,
                "date": "2026-12-30",
                "filename": "ONSA00SWE_R_20263640000_01D_MN.rnx.gz",
                "rinexVersion": "3",
                "stationId": "ONSA00SWE",
                "url": "https://epncb.oma.be/pub/RINEX/2026/364/ONSA00SWE_R_20263640000_01D_MN.rnx.gz",
                "year": 2026
              },
              {
                "DOY": 364,
                "date": "2026-12-30",
                "filename": "ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz",
                "rinexVersion": "3",
                "stationId": "ONSA00SWE",
                "url": "https://epncb.oma.be/pub/RINEX/2026/364/ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz",
                "year": 2026
              }
            ]
        """.trimIndent()
        val apiCandidates = com.gnss.ntrip.ppk.RinexBaseDownloader.parseGnssBeApiJson(
            jsonBody = apiJson,
            stationQuery = "ONSA00SWE",
            year = 2026,
            doy = 364
        )
        assertEquals(1, apiCandidates.size)
        assertEquals("ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz", apiCandidates[0].fileName)
        assertEquals(
            "https://epncb.oma.be/pub/RINEX/2026/364/ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz",
            apiCandidates[0].remotePathOrUrl
        )
        assertEquals("EUREF/EPN-HDC", apiCandidates[0].displayOrigin())
        assertTrue(apiCandidates[0].isExactStationMatch)

        // 8. Snabb host-down-detektering (ska ge snabb failover vid ConnectException / timeout)
        assertTrue(
            com.gnss.ntrip.ppk.RinexBaseDownloader.isFastFailHostError(
                java.net.ConnectException("failed to connect to igs.bkg.bund.de/141.74.68.53:443")
            )
        )
        assertTrue(
            com.gnss.ntrip.ppk.RinexBaseDownloader.isFastFailHostError(
                java.net.SocketTimeoutException("connect timed out")
            )
        )
        assertFalse(
            com.gnss.ntrip.ppk.RinexBaseDownloader.isFastFailHostError(
                java.io.EOFException("unexpected end of stream")
            )
        )

        // 9. Swepos-matchning: 3-bokstavsprefix (t.ex. MAR6 -> MART) & fallback-lista vid annat stationsnamn
        val sweposFiles = listOf(
            "MART00SWE_R_20263640000_01D_30S_MO.crx.gz",
            "BORA00SWE_R_20263640000_01D_30S_MO.crx.gz",
            "ONSA00SWE_R_20263640000_01D_30S_MO.crx.gz"
        )
        val mar6Fallback = com.gnss.ntrip.ppk.RinexBaseDownloader.filterSweposCandidatesWithFallback(
            fileNames = sweposFiles,
            stationQuery = "MAR600SWE",
            year = 2026,
            doy = 364,
            remotePrefix = "/rinex3/2026/364"
        )
        assertFalse(mar6Fallback.isStationFallbackList)
        assertEquals(1, mar6Fallback.candidates.size)
        assertEquals("MART00SWE_R_20263640000_01D_30S_MO.crx.gz", mar6Fallback.candidates[0].fileName)

        val spt0Fallback = com.gnss.ntrip.ppk.RinexBaseDownloader.filterSweposCandidatesWithFallback(
            fileNames = sweposFiles,
            stationQuery = "SPT000SWE",
            year = 2026,
            doy = 364,
            remotePrefix = "/rinex3/2026/364"
        )
        assertTrue(spt0Fallback.isStationFallbackList)
        assertEquals(3, spt0Fallback.candidates.size)
        assertEquals("/rinex3/2026/364/BORA00SWE_R_20263640000_01D_30S_MO.crx.gz", spt0Fallback.candidates[0].remotePathOrUrl)
    }

    @Test
    fun testSweposStationCatalogAndUbxPositionScan() {
        // 1. Läs in den inbyggda officiella Lantmäteriet-listan (541 Swepos-stationer)
        val csvFile = File("src/main/assets/swepos_stations.csv")
        assertTrue("Inbyggd Swepos CSV saknas: ${csvFile.absolutePath}", csvFile.exists())
        val catalog = csvFile.inputStream().use {
            com.gnss.ntrip.ppk.SweposStationCatalog.parseCsv(it, isCustomImported = false, dateHint = "2027-01-02")
        }
        assertTrue("Förväntade >500 Swepos-stationer, fick ${catalog.stations.size}", catalog.stations.size > 500)

        // Kontrollera Onsala (SWEREF 99 XYZ -> ~57.3953° N, 11.9255° E)
        val onsa = catalog.findByFileId("0ONS00SWE")
        assertNotNull(onsa)
        assertEquals("Onsala", onsa!!.name)
        assertEquals("ONSA.0", onsa.marker)
        assertEquals(57.3953, onsa.latitudeDeg, 0.002)
        assertEquals(11.9255, onsa.longitudeDeg, 0.002)

        // 2. EUREF -> Swepos FilID-översättning
        assertTrue(catalog.resolveSweposFileIds("MAR600SWE").contains("6MAR"))
        assertTrue(catalog.resolveSweposFileIds("ONSA00SWE").contains("0ONS"))
        assertTrue(catalog.resolveSweposFileIds("LOV600SWE").contains("6LOV"))
        assertTrue(catalog.resolveSweposFileIds("NOR700SWE").contains("7NOR"))
        assertTrue(catalog.resolveSweposFileIds("SPT000SWE").contains("0BOR"))

        // 3. Avståndssortering från en punkt nära Onsala -> Onsala ska ligga överst (< 1 km)
        val nearest = catalog.nearestStations(57.3953, 11.9255, limit = 3)
        assertEquals("Onsala", nearest[0].first.name)
        assertTrue("Förväntade < 0.5 km till Onsala, fick ${nearest[0].second}", nearest[0].second < 0.5)

        // 4. Swepos-matchning via katalog: MAR600SWE ska hitta 6MAR00SWE direkt
        val sweposWithCatalog = com.gnss.ntrip.ppk.RinexBaseDownloader.filterSweposCandidatesWithFallback(
            fileNames = listOf(
                "6MAR00SWE_R_20263640000_01D_30S_MO.crx.gz",
                "0ONS00SWE_R_20263640000_01D_30S_MO.crx.gz"
            ),
            stationQuery = "MAR600SWE",
            year = 2026,
            doy = 364,
            remotePrefix = "/rinex3/2026/364",
            sweposCatalog = catalog,
            preferSweposStationList = false
        )
        assertFalse(sweposWithCatalog.isStationFallbackList)
        assertEquals(1, sweposWithCatalog.candidates.size)
        assertEquals("6MAR00SWE_R_20263640000_01D_30S_MO.crx.gz", sweposWithCatalog.candidates[0].fileName)

        // 5. UBX-NAV-PVT positionsextraktion ur .ubx-ström
        val pvtPayload = ByteArray(92)
        pvtPayload[20] = 3 // 3D-fix
        val lonRaw = (11.9255 * 1e7).toInt()
        val latRaw = (57.3953 * 1e7).toInt()
        val hRaw = (45.0 * 1e3).toInt()
        fun putLe32(arr: ByteArray, off: Int, v: Int) {
            arr[off] = (v and 0xFF).toByte()
            arr[off + 1] = ((v ushr 8) and 0xFF).toByte()
            arr[off + 2] = ((v ushr 16) and 0xFF).toByte()
            arr[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        putLe32(pvtPayload, 24, lonRaw)
        putLe32(pvtPayload, 28, latRaw)
        putLe32(pvtPayload, 32, hRaw)
        val navPvtFrame = com.gnss.ntrip.gnss.UbxStreamDemuxer.buildFrame(0x01, 0x07, pvtPayload)
        val scan = com.gnss.ntrip.ppk.PpkEngine.scanUbxRoverStream(navPvtFrame.inputStream())
        assertFalse(scan.hasNavigationData)
        assertNotNull(scan.approxPosition)
        assertEquals(57.3953, scan.approxPosition!!.latitudeDeg, 1e-4)
        assertEquals(11.9255, scan.approxPosition!!.longitudeDeg, 1e-4)
    }
}

