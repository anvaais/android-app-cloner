package com.appcloner.work.data.cloner

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary AndroidManifest.xml (AXML) patcher that rewrites package identity, component
 * class names, ContentProvider authorities, custom permissions, and application label
 * while preserving resource-map string pool indices intact.
 */
object AxmlManifestPatcher {

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102

    private const val UTF8_FLAG = 0x00000100
    private const val TYPE_STRING = 0x03

    fun patchManifest(
        rawAxml: ByteArray,
        originalPackage: String,
        clonedPackage: String,
        cloneSuffix: String,
        clonedAppLabel: String?,
    ): ByteArray {
        val buf = ByteBuffer.wrap(rawAxml).order(ByteOrder.LITTLE_ENDIAN)

        val fileType = buf.getShort(0).toInt() and 0xFFFF
        val fileHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        require(fileType == RES_XML_TYPE) { "Invalid AXML header type: 0x${fileType.toString(16)}" }

        // Chunk 1 must be the string pool.
        val spOffset = fileHeaderSize
        val spType = buf.getShort(spOffset).toInt() and 0xFFFF
        require(spType == RES_STRING_POOL_TYPE) { "Expected StringPool chunk at offset $spOffset" }

        val spHeaderSize = buf.getShort(spOffset + 2).toInt() and 0xFFFF
        val spChunkSize = buf.getInt(spOffset + 4)
        val stringCount = buf.getInt(spOffset + 8)
        val styleCount = buf.getInt(spOffset + 12)
        val spFlags = buf.getInt(spOffset + 16)
        val stringsStart = buf.getInt(spOffset + 20)
        val stylesStart = buf.getInt(spOffset + 24)
        val isUtf8 = (spFlags and UTF8_FLAG) != 0

        val strings = MutableList(stringCount) { idx ->
            val strRelOffset = buf.getInt(spOffset + spHeaderSize + idx * 4)
            val absOffset = spOffset + stringsStart + strRelOffset
            if (isUtf8) readUtf8String(rawAxml, absOffset) else readUtf16String(rawAxml, absOffset)
        }

        val originalStyleBytes = if (styleCount > 0 && stylesStart > 0) {
            rawAxml.copyOfRange(spOffset + stylesStart, spOffset + spChunkSize)
        } else {
            ByteArray(0)
        }
        val styleOffsets = if (styleCount > 0) {
            IntArray(styleCount) { idx ->
                buf.getInt(spOffset + spHeaderSize + stringCount * 4 + idx * 4)
            }
        } else {
            IntArray(0)
        }

        val addedStringCache = HashMap<String, Int>()
        fun internNewString(value: String): Int {
            addedStringCache[value]?.let { return it }
            val idx = strings.size
            strings.add(value)
            addedStringCache[value] = idx
            return idx
        }

        // Copy XML body (all chunks after the string pool) so we can patch attribute indices.
        val bodyBytes = rawAxml.copyOfRange(spOffset + spChunkSize, rawAxml.size)
        val bodyBuf = ByteBuffer.wrap(bodyBytes).order(ByteOrder.LITTLE_ENDIAN)

        var pos = 0
        while (pos + 8 <= bodyBytes.size) {
            val chunkType = bodyBuf.getShort(pos).toInt() and 0xFFFF
            val chunkHeaderSize = bodyBuf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = bodyBuf.getInt(pos + 4)
            if (chunkSize <= 0 || pos + chunkSize > bodyBytes.size) break

            if (chunkType == RES_XML_START_ELEMENT_TYPE && chunkSize >= 36) {
                val tagNameIdx = bodyBuf.getInt(pos + 20)
                val tagName = strings.getOrNull(tagNameIdx) ?: ""
                val attrStart = bodyBuf.getShort(pos + 24).toInt() and 0xFFFF
                val attrSize = bodyBuf.getShort(pos + 26).toInt() and 0xFFFF
                val attrCount = bodyBuf.getShort(pos + 28).toInt() and 0xFFFF

                val attrsBase = pos + chunkHeaderSize + (attrStart - 20).coerceAtLeast(0)
                // Standard ResXMLTree_attrExt starts at pos + chunkHeaderSize, and attrStart is
                // relative to ResXMLTree_attrExt (always 20 bytes).
                val actualAttrsOffset = pos + chunkHeaderSize + attrStart

                for (i in 0 until attrCount) {
                    val attrPos = actualAttrsOffset + i * attrSize
                    if (attrPos + 20 > pos + chunkSize) break

                    val nsIdx = bodyBuf.getInt(attrPos)
                    val attrNameIdx = bodyBuf.getInt(attrPos + 4)
                    val rawValIdx = bodyBuf.getInt(attrPos + 8)
                    val dataType = bodyBuf.get(attrPos + 15).toInt() and 0xFF
                    val data = bodyBuf.getInt(attrPos + 16)

                    val attrName = strings.getOrNull(attrNameIdx) ?: ""
                    val hasAndroidNs = nsIdx >= 0 &&
                        (strings.getOrNull(nsIdx)?.contains("schemas.android.com/apk/res/android") == true)

                    fun currentStringValue(): String? {
                        return when {
                            dataType == TYPE_STRING && data in strings.indices -> strings[data]
                            rawValIdx in strings.indices -> strings[rawValIdx]
                            else -> null
                        }
                    }

                    fun setStringAttribute(newValue: String) {
                        val newIdx = internNewString(newValue)
                        bodyBuf.putInt(attrPos + 8, newIdx)
                        bodyBuf.putShort(attrPos + 12, 8.toShort())
                        bodyBuf.put(attrPos + 14, 0.toByte())
                        bodyBuf.put(attrPos + 15, TYPE_STRING.toByte())
                        bodyBuf.putInt(attrPos + 16, newIdx)
                    }

                    when {
                        tagName == "manifest" && nsIdx == -1 && attrName == "package" -> {
                            setStringAttribute(clonedPackage)
                        }

                        tagName == "manifest" && hasAndroidNs && attrName == "sharedUserId" -> {
                            val current = currentStringValue()
                            if (!current.isNullOrBlank()) {
                                setStringAttribute("${current}.$cloneSuffix")
                            }
                        }

                        tagName == "application" && hasAndroidNs && attrName == "label" && clonedAppLabel != null -> {
                            setStringAttribute(clonedAppLabel)
                        }

                        tagName == "application" && hasAndroidNs && attrName == "taskAffinity" -> {
                            val affinity = currentStringValue()
                            if (affinity == originalPackage) {
                                setStringAttribute(clonedPackage)
                            }
                        }

                        (tagName == "application" || tagName == "activity" || tagName == "activity-alias" ||
                            tagName == "service" || tagName == "receiver" || tagName == "provider") &&
                            hasAndroidNs && (attrName == "name" || attrName == "targetActivity") -> {
                            val cls = currentStringValue()
                            if (!cls.isNullOrBlank()) {
                                val resolved = qualifyClassName(originalPackage, cls)
                                if (resolved != cls) {
                                    setStringAttribute(resolved)
                                }
                            }
                        }

                        tagName == "provider" && hasAndroidNs && attrName == "authorities" -> {
                            val auth = currentStringValue()
                            if (!auth.isNullOrBlank()) {
                                val rewritten = auth.split(";")
                                    .joinToString(";") { part ->
                                        val trimmed = part.trim()
                                        if (trimmed.isEmpty()) trimmed else "$trimmed.$cloneSuffix"
                                    }
                                setStringAttribute(rewritten)
                            }
                        }

                        (tagName == "permission" || tagName == "uses-permission") &&
                            hasAndroidNs && attrName == "name" -> {
                            val perm = currentStringValue()
                            if (!perm.isNullOrBlank() &&
                                (perm.startsWith("$originalPackage.") || perm == originalPackage)
                            ) {
                                setStringAttribute("$perm.$cloneSuffix")
                            }
                        }
                    }
                    // Keep attrsBase unused warning quiet if optimizer inspects
                    if (attrsBase < 0) break
                }
            }

            pos += chunkSize
        }

        val rebuiltStringPool = buildStringPoolChunk(
            strings = strings,
            isUtf8 = isUtf8,
            spFlags = spFlags,
            styleOffsets = styleOffsets,
            styleBytes = originalStyleBytes,
        )

        val totalSize = fileHeaderSize + rebuiltStringPool.size + bodyBytes.size
        val result = ByteArray(totalSize)
        val outBuf = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        outBuf.putShort(RES_XML_TYPE.toShort())
        outBuf.putShort(fileHeaderSize.toShort())
        outBuf.putInt(totalSize)
        if (fileHeaderSize > 8) {
            System.arraycopy(rawAxml, 8, result, 8, fileHeaderSize - 8)
        }
        System.arraycopy(rebuiltStringPool, 0, result, fileHeaderSize, rebuiltStringPool.size)
        System.arraycopy(bodyBytes, 0, result, fileHeaderSize + rebuiltStringPool.size, bodyBytes.size)
        return result
    }

    private fun qualifyClassName(originalPackage: String, rawClassName: String): String {
        return when {
            rawClassName.startsWith(".") -> "$originalPackage$rawClassName"
            !rawClassName.contains(".") -> "$originalPackage.$rawClassName"
            else -> rawClassName
        }
    }

    private fun readUtf8String(data: ByteArray, offset: Int): String {
        var p = offset
        // Skip UTF-16 char length
        val b0 = data[p++].toInt() and 0xFF
        if ((b0 and 0x80) != 0) p++
        // Read UTF-8 byte length
        var byteLen = data[p++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0) {
            val low = data[p++].toInt() and 0xFF
            byteLen = ((byteLen and 0x7F) shl 8) or low
        }
        return String(data, p, byteLen, Charsets.UTF_8)
    }

    private fun readUtf16String(data: ByteArray, offset: Int): String {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var p = offset
        var charLen = buf.getShort(p).toInt() and 0xFFFF
        p += 2
        if ((charLen and 0x8000) != 0) {
            val low = buf.getShort(p).toInt() and 0xFFFF
            p += 2
            charLen = ((charLen and 0x7FFF) shl 16) or low
        }
        return String(data, p, charLen * 2, Charsets.UTF_16LE)
    }

    private fun buildStringPoolChunk(
        strings: List<String>,
        isUtf8: Boolean,
        spFlags: Int,
        styleOffsets: IntArray,
        styleBytes: ByteArray,
    ): ByteArray {
        val headerSize = 28
        val stringDataStream = ByteArrayOutputStream()
        val stringOffsets = IntArray(strings.size)

        for (i in strings.indices) {
            stringOffsets[i] = stringDataStream.size()
            val str = strings[i]
            if (isUtf8) {
                writeUtf8String(stringDataStream, str)
            } else {
                writeUtf16String(stringDataStream, str)
            }
        }

        // Pad string data to 4-byte boundary.
        while (stringDataStream.size() % 4 != 0) {
            stringDataStream.write(0)
        }

        val rawStringBytes = stringDataStream.toByteArray()
        val offsetsSize = (strings.size + styleOffsets.size) * 4
        val stringsStart = headerSize + offsetsSize
        val stylesStart = if (styleOffsets.isNotEmpty()) stringsStart + rawStringBytes.size else 0
        val unpaddedTotal = stringsStart + rawStringBytes.size + styleBytes.size
        val paddedTotal = (unpaddedTotal + 3) and 3.inv()

        val chunk = ByteArray(paddedTotal)
        val out = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(RES_STRING_POOL_TYPE.toShort())
        out.putShort(headerSize.toShort())
        out.putInt(paddedTotal)
        out.putInt(strings.size)
        out.putInt(styleOffsets.size)
        out.putInt(spFlags)
        out.putInt(stringsStart)
        out.putInt(stylesStart)

        for (offset in stringOffsets) {
            out.putInt(offset)
        }
        for (styleOffset in styleOffsets) {
            out.putInt(styleOffset)
        }
        System.arraycopy(rawStringBytes, 0, chunk, stringsStart, rawStringBytes.size)
        if (styleBytes.isNotEmpty()) {
            System.arraycopy(styleBytes, 0, chunk, stylesStart, styleBytes.size)
        }
        return chunk
    }

    private fun writeUtf8String(out: ByteArrayOutputStream, value: String) {
        val utf16Len = value.length
        val utf8Bytes = value.toByteArray(Charsets.UTF_8)
        val utf8Len = utf8Bytes.size

        if (utf16Len >= 0x80) {
            out.write(((utf16Len ushr 8) and 0x7F) or 0x80)
            out.write(utf16Len and 0xFF)
        } else {
            out.write(utf16Len)
        }

        if (utf8Len >= 0x80) {
            out.write(((utf8Len ushr 8) and 0x7F) or 0x80)
            out.write(utf8Len and 0xFF)
        } else {
            out.write(utf8Len)
        }

        out.write(utf8Bytes)
        out.write(0)
    }

    private fun writeUtf16String(out: ByteArrayOutputStream, value: String) {
        val len = value.length
        if (len >= 0x8000) {
            val high = ((len ushr 16) and 0x7FFF) or 0x8000
            val low = len and 0xFFFF
            out.write(high and 0xFF)
            out.write((high ushr 8) and 0xFF)
            out.write(low and 0xFF)
            out.write((low ushr 8) and 0xFF)
        } else {
            out.write(len and 0xFF)
            out.write((len ushr 8) and 0xFF)
        }
        val bytes = value.toByteArray(Charsets.UTF_16LE)
        out.write(bytes)
        out.write(0)
        out.write(0)
    }
}
