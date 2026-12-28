package com.koedub.player

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

/**
 * Memory-safe random-access ISO BMFF (MP4) embedded subtitle extractor.
 * Reads tx3g / mov_text / wvtt subtitle tracks straight via FileChannel
 * without loading large anime MP4 files into RAM.
 */
object Mp4SubtitleExtractor {

    data class Box(val type: String, val start: Long, val dataStart: Long, val end: Long)

    data class Result(
        val format: String?,
        val audioChannels: Int,
        val cues: List<SubtitleCue>
    )

    fun extractFromUri(ctx: Context, uri: Uri): Result {
        return try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    parseChannel(fis.channel, fis.channel.size())
                }
            } ?: Result(null, 0, emptyList())
        } catch (_: Throwable) {
            Result(null, 0, emptyList())
        }
    }

    private fun readHeader(ch: FileChannel, pos: Long, limit: Long): Box? {
        if (pos + 8 > limit) return null
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        if (readFully(ch, pos, buf) < 8) return null
        buf.flip()
        var size = buf.int.toLong() and 0xFFFFFFFFL
        val typeBytes = ByteArray(4)
        buf.get(typeBytes)
        val type = String(typeBytes, StandardCharsets.US_ASCII)
        var headerSize = 8L
        if (size == 1L) {
            if (pos + 16 > limit) return null
            val ext = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            if (readFully(ch, pos + 8, ext) < 8) return null
            ext.flip()
            size = ext.long
            headerSize = 16L
        } else if (size == 0L) {
            size = limit - pos
        }
        if (size < headerSize || pos + size > limit + 8) return null
        return Box(type, pos, pos + headerSize, minOf(limit, pos + size))
    }

    private fun iterBoxes(ch: FileChannel, start: Long, end: Long): List<Box> {
        val list = mutableListOf<Box>()
        var pos = start
        while (pos + 8 <= end) {
            val box = readHeader(ch, pos, end) ?: break
            list.add(box)
            pos = box.end
        }
        return list
    }

    private fun readBytes(ch: FileChannel, pos: Long, len: Int): ByteArray {
        if (len <= 0) return ByteArray(0)
        val buf = ByteBuffer.allocate(len)
        readFully(ch, pos, buf)
        return buf.array()
    }

    private fun readFully(ch: FileChannel, pos: Long, buf: ByteBuffer): Int {
        var cur = pos
        var total = 0
        while (buf.hasRemaining()) {
            val n = ch.read(buf, cur)
            if (n <= 0) break
            cur += n
            total += n
        }
        return total
    }

    private fun parseChannel(ch: FileChannel, fileSize: Long): Result {
        val moov = iterBoxes(ch, 0L, fileSize).firstOrNull { it.type == "moov" }
            ?: return Result(null, 0, emptyList())

        var audioChannels = 0
        val traks = iterBoxes(ch, moov.dataStart, moov.end).filter { it.type == "trak" }
        for (trak in traks) {
            val mdia = iterBoxes(ch, trak.dataStart, trak.end).firstOrNull { it.type == "mdia" } ?: continue
            val mdiaChildren = iterBoxes(ch, mdia.dataStart, mdia.end)
            val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: continue
            val hdlrBytes = readBytes(ch, hdlr.dataStart, minOf(32, (hdlr.end - hdlr.dataStart).toInt()))
            if (hdlrBytes.size < 12) continue
            val handler = String(hdlrBytes, 8, 4, StandardCharsets.US_ASCII)

            val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: continue
            val stbl = iterBoxes(ch, minf.dataStart, minf.end).firstOrNull { it.type == "stbl" } ?: continue
            val stblChildren = iterBoxes(ch, stbl.dataStart, stbl.end)
            val stsd = stblChildren.firstOrNull { it.type == "stsd" } ?: continue
            val stsdBytes = readBytes(ch, stsd.dataStart, minOf(128, (stsd.end - stsd.dataStart).toInt()))
            val sampleFormat = if (stsdBytes.size >= 16) String(stsdBytes, 12, 4, StandardCharsets.US_ASCII) else ""

            if (handler == "soun" && stsdBytes.size >= 34) {
                val bb = ByteBuffer.wrap(stsdBytes).order(ByteOrder.BIG_ENDIAN)
                audioChannels = bb.getShort(32).toInt() and 0xFFFF
                continue
            }

            if (handler != "sbtl" && handler != "text" && handler != "subp") continue

            // Parse mdhd timescale
            var timescale = 1000L
            val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" }
            if (mdhd != null) {
                val b = readBytes(ch, mdhd.dataStart, minOf(32, (mdhd.end - mdhd.dataStart).toInt()))
                if (b.size >= 24) {
                    val bb = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
                    val ver = b[0].toInt() and 0xFF
                    timescale = (if (ver == 1) bb.getInt(20) else bb.getInt(12)).toLong() and 0xFFFFFFFFL
                    if (timescale <= 0) timescale = 1000L
                }
            }

            val sttsBox = stblChildren.firstOrNull { it.type == "stts" } ?: continue
            val stscBox = stblChildren.firstOrNull { it.type == "stsc" } ?: continue
            val stszBox = stblChildren.firstOrNull { it.type == "stsz" } ?: continue
            val stcoBox = stblChildren.firstOrNull { it.type == "stco" }
            val co64Box = stblChildren.firstOrNull { it.type == "co64" }
            if (stcoBox == null && co64Box == null) continue

            // stts
            val sttsBb = ByteBuffer.wrap(readBytes(ch, sttsBox.dataStart, (sttsBox.end - sttsBox.dataStart).toInt())).order(ByteOrder.BIG_ENDIAN)
            val sttsCount = sttsBb.getInt(4)
            val deltas = ArrayList<Long>()
            var p = 8
            for (i in 0 until sttsCount) {
                if (p + 8 > sttsBb.capacity()) break
                val cnt = sttsBb.getInt(p)
                val delta = sttsBb.getInt(p + 4).toLong() and 0xFFFFFFFFL
                repeat(cnt.coerceAtMost(50_000)) { deltas.add(delta) }
                p += 8
            }

            // stsz
            val stszBb = ByteBuffer.wrap(readBytes(ch, stszBox.dataStart, (stszBox.end - stszBox.dataStart).toInt())).order(ByteOrder.BIG_ENDIAN)
            val constSize = stszBb.getInt(4)
            val sampleCount = stszBb.getInt(8)
            val sizes = IntArray(sampleCount)
            if (constSize > 0) {
                sizes.fill(constSize)
            } else {
                p = 12
                for (i in 0 until sampleCount) {
                    if (p + 4 > stszBb.capacity()) break
                    sizes[i] = stszBb.getInt(p)
                    p += 4
                }
            }

            // stco / co64
            val chunkOffsets = if (stcoBox != null) {
                val bb = ByteBuffer.wrap(readBytes(ch, stcoBox.dataStart, (stcoBox.end - stcoBox.dataStart).toInt())).order(ByteOrder.BIG_ENDIAN)
                val count = bb.getInt(4)
                LongArray(count) { i -> bb.getInt(8 + i * 4).toLong() and 0xFFFFFFFFL }
            } else {
                val b = co64Box!!
                val bb = ByteBuffer.wrap(readBytes(ch, b.dataStart, (b.end - b.dataStart).toInt())).order(ByteOrder.BIG_ENDIAN)
                val count = bb.getInt(4)
                LongArray(count) { i -> bb.getLong(8 + i * 8) }
            }

            // stsc
            val stscBb = ByteBuffer.wrap(readBytes(ch, stscBox.dataStart, (stscBox.end - stscBox.dataStart).toInt())).order(ByteOrder.BIG_ENDIAN)
            val stscCount = stscBb.getInt(4)
            val runs = ArrayList<Pair<Int, Int>>()
            p = 8
            for (i in 0 until stscCount) {
                if (p + 12 > stscBb.capacity()) break
                runs.add(stscBb.getInt(p) to stscBb.getInt(p + 4))
                p += 12
            }

            val sampleOffsets = LongArray(sizes.size)
            var sIdx = 0
            for (ci in chunkOffsets.indices) {
                val chunkNum = ci + 1
                var spc = runs.firstOrNull()?.second ?: 1
                for ((fc, count) in runs) {
                    if (chunkNum >= fc) spc = count
                }
                var offset = chunkOffsets[ci]
                for (s in 0 until spc) {
                    if (sIdx >= sizes.size) break
                    sampleOffsets[sIdx] = offset
                    offset += sizes[sIdx].toLong()
                    sIdx++
                }
            }

            var curTicks = 0L
            val cues = mutableListOf<SubtitleCue>()
            for (i in sizes.indices) {
                val dur = deltas.getOrElse(i) { 0L }
                val startMs = (curTicks * 1000L) / timescale
                val endMs = ((curTicks + dur) * 1000L) / timescale
                curTicks += dur
                val size = sizes[i]
                val off = sampleOffsets[i]
                if (size <= 0 || off + size > fileSize || size > 65_536) continue

                val sampleBytes = readBytes(ch, off, size)
                val text = when (sampleFormat) {
                    "wvtt" -> parseWvtt(sampleBytes)
                    else -> {
                        if (sampleBytes.size >= 2) {
                            val len = ((sampleBytes[0].toInt() and 0xFF) shl 8) or (sampleBytes[1].toInt() and 0xFF)
                            if (len > 0 && 2 + len <= sampleBytes.size) {
                                String(sampleBytes, 2, len, StandardCharsets.UTF_8)
                            } else ""
                        } else ""
                    }
                }.let(::cleanText)

                if (text.isNotEmpty() && endMs > startMs) {
                    cues.add(
                        SubtitleCue(
                            id = "mp4_${cues.size + 1}",
                            startMs = startMs,
                            endMs = endMs,
                            enText = text,
                            source = sampleFormat.ifEmpty { "mp4" }
                        )
                    )
                }
            }

            if (cues.isNotEmpty()) {
                return Result(sampleFormat.ifEmpty { handler }, audioChannels, cues)
            }
        }
        return Result(null, audioChannels, emptyList())
    }

    private fun parseWvtt(bytes: ByteArray): String {
        val sb = StringBuilder()
        var pos = 0
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        while (pos + 8 <= bytes.size) {
            val size = bb.getInt(pos)
            val type = String(bytes, pos + 4, 4, StandardCharsets.US_ASCII)
            if (size < 8 || pos + size > bytes.size) break
            if (type == "vttc") {
                var inner = pos + 8
                val end = pos + size
                while (inner + 8 <= end) {
                    val isize = bb.getInt(inner)
                    val itype = String(bytes, inner + 4, 4, StandardCharsets.US_ASCII)
                    if (isize < 8 || inner + isize > end) break
                    if (itype == "payl") {
                        sb.append(String(bytes, inner + 8, isize - 8, StandardCharsets.UTF_8)).append(" ")
                    }
                    inner += isize
                }
            }
            pos += size
        }
        return sb.toString().trim()
    }

    fun parseExternalSubtitle(ctx: Context, uri: Uri, fileName: String): List<SubtitleCue> {
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
            ?: return emptyList()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val cues = mutableListOf<SubtitleCue>()

        if (ext == "ass" || ext == "ssa" || text.contains("[Events]")) {
            for (line in text.lineSequence()) {
                if (!line.startsWith("Dialogue:")) continue
                val cols = line.removePrefix("Dialogue:").trim().split(",", limit = 10)
                if (cols.size < 10) continue
                val start = parseTimestampMs(cols[1])
                val end = parseTimestampMs(cols[2])
                val cleaned = cleanText(cols[9])
                if (cleaned.isNotEmpty() && end > start) {
                    cues.add(SubtitleCue("ext_${cues.size + 1}", start, end, cleaned, source = "ass"))
                }
            }
            return cues
        }

        val blocks = text.removePrefix("\uFEFF").replace("\r\n", "\n").split(Regex("\\n{2,}"))
        for (block in blocks) {
            val lines = block.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            val tIdx = lines.indexOfFirst { it.contains("-->") }
            if (tIdx == -1) continue
            val parts = lines[tIdx].split("-->")
            val start = parseTimestampMs(parts[0])
            val end = parseTimestampMs(parts.getOrNull(1)?.trim()?.split(Regex("\\s+"))?.firstOrNull() ?: "")
            val cleaned = cleanText(lines.drop(tIdx + 1).joinToString(" "))
            if (cleaned.isNotEmpty() && end > start) {
                cues.add(SubtitleCue("ext_${cues.size + 1}", start, end, cleaned, source = ext.ifEmpty { "srt" }))
            }
        }
        return cues
    }

    private fun parseTimestampMs(raw: String): Long {
        val norm = raw.trim().replace(',', '.')
        val parts = norm.split(":")
        return try {
            when (parts.size) {
                3 -> ((parts[0].toLong() * 3600 + parts[1].toLong() * 60) * 1000L) + (parts[2].toDouble() * 1000.0).toLong()
                2 -> (parts[0].toLong() * 60 * 1000L) + (parts[1].toDouble() * 1000.0).toLong()
                else -> (norm.toDouble() * 1000.0).toLong()
            }
        } catch (_: Throwable) {
            0L
        }
    }

    fun cleanText(raw: String): String {
        return raw
            .replace(Regex("\\{[^}]*\\}"), "")
            .replace(Regex("<[^>]+>"), "")
            .replace("\\N", " ")
            .replace("\\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
