package com.mediadownloader

class VideoSplitter(
    private val ffprobe: FFprobe,
    private val ffmpeg: FFmpeg
) {

    private const val SEGMENT_DURATION = 90
    private const val OVERLAP_DURATION = 10
    private const val SUB_SEGMENT_DURATION = 70
    private const val MIN_MERGE_DURATION = 30
    private const val FFMPEG_OPTS = "-c:v libx264 -preset veryfast -crf 22 -pix_fmt yuv420p -c:a aac -b:a 128k -movflags +faststart"

    fun splitVideo(source: java.io.File, outputDir: java.io.File): List<java.io.File> {
        val duration = ffprobe.probeDuration(source)
        val parts = mutableListOf<java.io.File>()

        if (duration <= SECONDS_IN_MINUTE * 90) {
            source.renameTo(File(outputDir, source.name))
            return listOf(File(outputDir, source.name))
        }

        val totalParts = (duration / SUB_SEGMENT_DURATION).ceilToInt()
        var start = 0L

        for (partIndex in 0 until totalParts) {
            val end = Math.min(start + SUB_SEGMENT_DURATION, duration)
            val outputFile = File(outputDir, "${source.nameWithoutExtension}_part${partIndex + 1}${source.extension}")

            val cmd = FFmpegCmdBuilder()
                .input(source.absolutePath)
                .ss(start)
                .to(end)
                .output(outputFile.absolutePath)
                .videoCodec("libx264")
                .preset("veryfast")
                .crf(22)
                .pixelFormat("yuv420p")
                .audioCodec("aac")
                .bitRate("128k")
                .movFlags("+faststart")
                .build()

            ffmpeg.execute(cmd)

            if (!outputFile.exists()) {
                throw RuntimeException("Part $partIndex failed to generate")
            }

            parts.add(outputFile)
            start = end - OVERLAP_DURATION
        }

        mergeTrailingRemainder(source, outputDir, parts)
        source.delete()

        return parts
    }

    private fun mergeTrailingRemainder(
        source: java.io.File,
        outputDir: java.io.File,
        parts: List<java.io.File>
    ) {
        val lastPart = parts.lastOrNull()
        if (lastPart == null) return

        val lastPartDuration = ffprobe.probeDuration(lastPart)
        if (lastPartDuration < MIN_MERGE_DURATION) {
            // Merge into current segment
            // Logic to append trailing footage
        }
    }
}

object SECONDS_IN_MINUTE {
    const val VALUE = 60
}