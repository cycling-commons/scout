package org.cyclingcommons.scout.fit

import java.io.File

/** One parsed FIT `record` message relevant to Scout draft extraction. */
data class ParsedFitRecord(
    val unixMs: Long,
    val lat: Double?,
    val lon: Double?,
    val poiType: Int,
    val poiDetail: Int,
)

/**
 * Minimal binary FIT reader matching [ScoutFitWriter] and standard Garmin/Karoo FITs
 * carrying the `poi_type` / `poi_detail` developer fields (`DATA-FORMAT.md`).
 */
object ScoutFitReader {
    private const val MSG_RECORD = 20
    private const val MSG_FIELD_DESCRIPTION = 206
    private const val SEMI_TO_DEG = 180.0 / (1L shl 31)

    fun readFile(file: File): List<ParsedFitRecord> = readBytes(file.readBytes())

    fun readBytes(bytes: ByteArray): List<ParsedFitRecord> {
        if (bytes.size < 14) error("FIT file too short")
        val headerSize = bytes[0].toInt() and 0xFF
        if (headerSize < 12 || headerSize + 2 > bytes.size) error("Invalid FIT header size")
        if (
            bytes[8] != '.'.code.toByte() ||
            bytes[9] != 'F'.code.toByte() ||
            bytes[10] != 'I'.code.toByte() ||
            bytes[11] != 'T'.code.toByte()
        ) {
            error("Not a FIT file")
        }
        val dataSize = readU32Le(bytes, 4).toInt()
        val dataEnd = headerSize + dataSize
        if (dataSize < 0 || dataEnd + 2 > bytes.size) error("Truncated FIT file")

        val expectedCrc = readU16Le(bytes, dataEnd)
        val computedCrc = FitCrc.crc16(bytes, 0, dataEnd)
        if (expectedCrc != computedCrc) error("FIT CRC mismatch")

        val definitions = HashMap<Int, MsgDef>()
        val devFieldNames = HashMap<Pair<Int, Int>, String>()
        val records = ArrayList<ParsedFitRecord>()
        var lastTimestampFit = 0L

        var pos = headerSize
        while (pos < dataEnd) {
            val header = bytes[pos++].toInt() and 0xFF
            val isCompressedTs = (header and 0x80) != 0
            if (!isCompressedTs && (header and 0x40) != 0) {
                val hasDev = (header and 0x20) != 0
                val localType = header and 0x0F
                if (pos + 5 > dataEnd) break
                pos++ // reserved
                val arch = bytes[pos++].toInt() and 0xFF
                val bigEndian = arch == 1
                val globalNum = readU16(bytes, pos, bigEndian)
                pos += 2
                val numFields = bytes[pos++].toInt() and 0xFF
                val fields = ArrayList<FieldDef>(numFields)
                for (i in 0 until numFields) {
                    if (pos + 3 > dataEnd) break
                    fields += FieldDef(
                        num = bytes[pos].toInt() and 0xFF,
                        size = bytes[pos + 1].toInt() and 0xFF,
                        baseType = bytes[pos + 2].toInt() and 0xFF,
                    )
                    pos += 3
                }
                val devFields = ArrayList<DevFieldDef>()
                if (hasDev && pos < dataEnd) {
                    val numDev = bytes[pos++].toInt() and 0xFF
                    for (i in 0 until numDev) {
                        if (pos + 3 > dataEnd) break
                        devFields += DevFieldDef(
                            fieldNum = bytes[pos].toInt() and 0xFF,
                            size = bytes[pos + 1].toInt() and 0xFF,
                            devDataIdx = bytes[pos + 2].toInt() and 0xFF,
                        )
                        pos += 3
                    }
                }
                definitions[localType] = MsgDef(globalNum, bigEndian, fields, devFields)
            } else {
                val localType = if (isCompressedTs) (header ushr 5) and 0x03 else header and 0x0F
                val def = definitions[localType] ?: break
                val msgSize = def.fields.sumOf { it.size } + def.devFields.sumOf { it.size }
                if (pos + msgSize > dataEnd) break

                when (def.globalNum) {
                    MSG_FIELD_DESCRIPTION -> {
                        var devIdx = -1
                        var fieldNum = -1
                        var name = ""
                        var cursor = pos
                        for (f in def.fields) {
                            when (f.num) {
                                0 -> if (f.size >= 1) devIdx = bytes[cursor].toInt() and 0xFF
                                1 -> if (f.size >= 1) fieldNum = bytes[cursor].toInt() and 0xFF
                                3 -> name = readNullTerminatedString(bytes, cursor, f.size)
                            }
                            cursor += f.size
                        }
                        if (devIdx >= 0 && fieldNum >= 0 && name.isNotBlank()) {
                            devFieldNames[devIdx to fieldNum] = name
                        }
                    }

                    MSG_RECORD -> {
                        var tsFit: Long? = null
                        var latSemi: Int? = null
                        var lonSemi: Int? = null
                        var poiType = 0
                        var poiDetail = 0
                        var cursor = pos
                        for (f in def.fields) {
                            when (f.num) {
                                253 -> if (f.size == 4) {
                                    val v = readU32(bytes, cursor, def.bigEndian)
                                    if (v != 0xFFFFFFFFL) tsFit = v
                                }
                                0 -> if (f.size == 4) {
                                    val v = readI32(bytes, cursor, def.bigEndian)
                                    if (v != ScoutSample.POSITION_INVALID) latSemi = v
                                }
                                1 -> if (f.size == 4) {
                                    val v = readI32(bytes, cursor, def.bigEndian)
                                    if (v != ScoutSample.POSITION_INVALID) lonSemi = v
                                }
                            }
                            cursor += f.size
                        }
                        for (df in def.devFields) {
                            val name = devFieldNames[df.devDataIdx to df.fieldNum]
                            if (df.size >= 1) {
                                val v = bytes[cursor].toInt() and 0xFF
                                if (v != 0xFF) {
                                    when (name) {
                                        "poi_type" -> poiType = v
                                        "poi_detail" -> poiDetail = v
                                    }
                                }
                            }
                            cursor += df.size
                        }
                        val resolvedTs = when {
                            tsFit != null -> {
                                lastTimestampFit = tsFit
                                tsFit
                            }
                            isCompressedTs -> {
                                val offset = (header and 0x1F).toLong()
                                val base = lastTimestampFit and 0x1FL.inv()
                                val candidate = if (offset >= (lastTimestampFit and 0x1FL)) {
                                    base + offset
                                } else {
                                    base + 32L + offset
                                }
                                lastTimestampFit = candidate
                                candidate
                            }
                            else -> lastTimestampFit
                        }
                        records += ParsedFitRecord(
                            unixMs = (resolvedTs + ScoutSample.FIT_EPOCH_OFFSET_S) * 1000L,
                            lat = latSemi?.let { it * SEMI_TO_DEG },
                            lon = lonSemi?.let { it * SEMI_TO_DEG },
                            poiType = poiType,
                            poiDetail = poiDetail,
                        )
                    }
                }
                pos += msgSize
            }
        }
        return records
    }

    private data class FieldDef(val num: Int, val size: Int, val baseType: Int)
    private data class DevFieldDef(val fieldNum: Int, val size: Int, val devDataIdx: Int)
    private data class MsgDef(
        val globalNum: Int,
        val bigEndian: Boolean,
        val fields: List<FieldDef>,
        val devFields: List<DevFieldDef>,
    )

    private fun readU16Le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun readU16(b: ByteArray, o: Int, bigEndian: Boolean): Int =
        if (bigEndian) {
            ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
        } else {
            readU16Le(b, o)
        }

    private fun readU32Le(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun readU32(b: ByteArray, o: Int, bigEndian: Boolean): Long =
        if (bigEndian) {
            ((b[o].toLong() and 0xFF) shl 24) or
                ((b[o + 1].toLong() and 0xFF) shl 16) or
                ((b[o + 2].toLong() and 0xFF) shl 8) or
                (b[o + 3].toLong() and 0xFF)
        } else {
            readU32Le(b, o)
        }

    private fun readI32(b: ByteArray, o: Int, bigEndian: Boolean): Int =
        readU32(b, o, bigEndian).toInt()

    private fun readNullTerminatedString(b: ByteArray, offset: Int, size: Int): String {
        var len = 0
        while (len < size && b[offset + len] != 0.toByte()) len++
        return String(b, offset, len, Charsets.UTF_8).trim()
    }
}
