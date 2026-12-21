package com.joeblau.flashpaper.core.crypto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.IdentityHashMap

internal object BinaryPropertyList {
    private val HEADER = "bplist00".toByteArray(StandardCharsets.US_ASCII)
    private const val TRAILER_BYTES = 32
    private const val REFERENCE_BYTES = 8
    internal const val MAX_DEPTH = 32
    internal const val MAX_OBJECT_COUNT = 65_536
    internal const val MAX_VISITED_OBJECTS = 4_096
    internal const val MAX_DECODED_BYTES = 1_024 * 1_024

    fun isBinary(bytes: ByteArray): Boolean =
        bytes.size >= HEADER.size && bytes.copyOfRange(0, HEADER.size).contentEquals(HEADER)

    fun encode(root: Map<String, Any?>): ByteArray {
        val objects = ArrayList<Any?>()
        val references = IdentityHashMap<Any, Int>()

        fun register(value: Any?): Int {
            references[value]?.let { return it }
            val index = objects.size
            objects.add(value)
            if (value != null) references[value] = index
            when (value) {
                is Map<*, *> -> for ((key, item) in value) {
                    register(key)
                    register(item)
                }
                is List<*> -> for (item in value) register(item)
            }
            return index
        }

        register(root)
        val offsets = LongArray(objects.size)
        var offsetTableOffset = HEADER.size
        val encodedObjects = objects.mapIndexed { index, value ->
            offsets[index] = offsetTableOffset.toLong()
            encodeObject(value) { references.getValue(it as Any) }.also { offsetTableOffset += it.size }
        }
        val output = ByteArrayOutputStream(offsetTableOffset + REFERENCE_BYTES * (objects.size + 4))
        output.write(HEADER)
        encodedObjects.forEach(output::write)
        offsets.forEach { output.write(it.toByteArray()) }
        output.write(ByteArray(6))
        output.write(REFERENCE_BYTES)
        output.write(REFERENCE_BYTES)
        output.write(objects.size.toLong().toByteArray())
        output.write(0L.toByteArray())
        output.write(offsetTableOffset.toLong().toByteArray())
        return output.toByteArray()
    }

    fun decodeRootDictionary(bytes: ByteArray): Map<String, Any?> {
        val root = Reader(bytes).decode()
        @Suppress("UNCHECKED_CAST")
        return root as? Map<String, Any?>
            ?: throw IllegalArgumentException("Binary property-list root must be a dictionary.")
    }

    private fun encodeObject(value: Any?, reference: (Any?) -> Int): ByteArray = when (value) {
        null -> byteArrayOf(0x00)
        is Boolean -> byteArrayOf(if (value) 0x09 else 0x08)
        is Byte -> byteArrayOf(0x10, value)
        is Short -> ByteBuffer.allocate(3).order(ByteOrder.BIG_ENDIAN).put(0x11).putShort(value).array()
        is Int -> ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN).put(0x12).putInt(value).array()
        is Long -> ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN).put(0x13).putLong(value).array()
        is ByteArray -> encodePayload(0x40, value.size).let { header -> header + value }
        is String -> {
            val ascii = value.all { it.code in 0..0x7F }
            if (ascii) {
                val bytes = value.toByteArray(StandardCharsets.US_ASCII)
                encodePayload(0x50, value.length) + bytes
            } else {
                val bytes = value.toByteArray(StandardCharsets.UTF_16BE)
                encodePayload(0x60, value.length) + bytes
            }
        }
        is Map<*, *> -> {
            val output = ByteArrayOutputStream()
            output.write(encodePayload(0xD0, value.size))
            value.keys.forEach { output.write(reference(it).toLong().toByteArray()) }
            value.values.forEach { output.write(reference(it).toLong().toByteArray()) }
            output.toByteArray()
        }
        is List<*> -> {
            val output = ByteArrayOutputStream()
            output.write(encodePayload(0xA0, value.size))
            value.forEach { output.write(reference(it).toLong().toByteArray()) }
            output.toByteArray()
        }
        else -> throw IllegalArgumentException("Unsupported binary property-list value: ${value::class.java.name}.")
    }

    private fun encodePayload(type: Int, length: Int): ByteArray {
        require(length >= 0)
        if (length < 15) return byteArrayOf((type or length).toByte())
        val (marker, bytes) = unsignedInteger(length.toLong())
        return byteArrayOf((type or 0x0F).toByte()) + byteArrayOf(marker) + bytes
    }

    private fun unsignedInteger(value: Long): Pair<Byte, ByteArray> {
        require(value >= 0)
        return when {
            value <= 0xFF -> 0x10.toByte() to byteArrayOf(value.toByte())
            value <= 0xFFFF -> 0x11.toByte() to ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(value.toShort()).array()
            value <= 0xFFFF_FFFF -> 0x12.toByte() to ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()
            else -> 0x13.toByte() to value.toByteArray()
        }
    }

    private fun Long.toByteArray(): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(this).array()

    private class Reader(bytes: ByteArray) {
        private val bytes = bytes.copyOf()
        private val offsetSize: Int
        private val referenceSize: Int
        private val objectCount: Int
        private val topObject: Int
        private val offsetTableOffsetInt: Int
        private val offsets: LongArray
        private val visiting: BooleanArray
        private var visitedObjects: Int = 0
        private var decodedBytes: Int = 0

        init {
            require(bytes.size >= HEADER.size + TRAILER_BYTES) { "Truncated binary property list." }
            require(bytes.copyOfRange(0, HEADER.size).contentEquals(HEADER)) { "Unsupported property-list format." }
            val trailer = ByteBuffer.wrap(bytes, bytes.size - TRAILER_BYTES, TRAILER_BYTES).order(ByteOrder.BIG_ENDIAN)
            trailer.position(trailer.position() + 6)
            offsetSize = trailer.get().toInt() and 0xFF
            referenceSize = trailer.get().toInt() and 0xFF
            val count = trailer.long
            val top = trailer.long
            val offsetTableOffset = trailer.long
            require(offsetSize in 1..8 && referenceSize in 1..8) { "Invalid binary property-list reference sizes." }
            require(count in 1..MAX_OBJECT_COUNT.toLong() && top in 0 until count) {
                "Invalid binary property-list object table."
            }
            val trailerStart = (bytes.size - TRAILER_BYTES).toLong()
            require(offsetTableOffset >= HEADER.size && offsetTableOffset <= trailerStart) {
                "Invalid binary property-list offset table."
            }
            val availableOffsetTableBytes = trailerStart - offsetTableOffset
            require(count <= availableOffsetTableBytes / offsetSize.toLong()) {
                "Truncated binary property-list offset table."
            }
            objectCount = count.toInt()
            topObject = top.toInt()
            offsetTableOffsetInt = offsetTableOffset.toInt()
            visiting = BooleanArray(objectCount)
            offsets = LongArray(objectCount) { index ->
                readUnsigned(offsetTableOffset + index.toLong() * offsetSize.toLong(), offsetSize)
            }
        }

        fun decode(): Any? = readObject(topObject, 0)

        private fun remainingBytes(position: Position): Int =
            (offsetTableOffsetInt - position.value).coerceAtLeast(0)

        private fun chargeDecodedBytes(amount: Int) {
            require(amount >= 0 && amount <= MAX_DECODED_BYTES - decodedBytes) {
                "Binary property-list exceeds maximum decoded byte budget."
            }
            decodedBytes += amount
        }

        private fun readObject(index: Int, depth: Int): Any? {
            require(index in offsets.indices && depth <= MAX_DEPTH) { "Invalid binary property-list object reference." }
            require(!visiting[index]) { "Cyclic binary property-list object reference." }
            visitedObjects += 1
            require(visitedObjects <= MAX_VISITED_OBJECTS) {
                "Binary property-list exceeds maximum visited object budget."
            }
            val start = offsets[index]
            require(start >= HEADER.size && start < offsetTableOffsetInt) { "Invalid binary property-list object offset." }
            visiting[index] = true
            try {
                val position = Position(start.toInt())
                val marker = readByte(position).toInt() and 0xFF
                val type = marker and 0xF0
                val info = marker and 0x0F
                return when (type) {
                    0x00 -> when (info) {
                        0x00 -> null
                        0x08 -> false
                        0x09 -> true
                        else -> throw IllegalArgumentException("Unsupported binary property-list simple value.")
                    }
                    0x10 -> {
                        val size = 1 shl info
                        require(size in 1..8) { "Invalid binary property-list integer size." }
                        readSigned(position, size)
                    }
                    0x40 -> {
                        val length = readLength(info, position)
                        require(length <= remainingBytes(position)) { "Truncated binary property-list data payload." }
                        chargeDecodedBytes(length)
                        readBytes(position, length)
                    }
                    0x50 -> {
                        val length = readLength(info, position)
                        require(length <= remainingBytes(position)) { "Truncated binary property-list ASCII string." }
                        chargeDecodedBytes(length)
                        String(readBytes(position, length), StandardCharsets.US_ASCII)
                    }
                    0x60 -> {
                        val length = readLength(info, position)
                        val byteLength = Math.multiplyExact(length, 2)
                        require(byteLength <= remainingBytes(position)) { "Truncated binary property-list UTF-16 string." }
                        chargeDecodedBytes(byteLength)
                        String(readBytes(position, byteLength), StandardCharsets.UTF_16BE)
                    }
                    0xA0 -> {
                        val count = readLength(info, position)
                        require(count <= MAX_VISITED_OBJECTS && count <= remainingBytes(position) / referenceSize) {
                            "Truncated binary property-list array."
                        }
                        val references = readReferences(position, count)
                        references.map { readObject(it, depth + 1) }
                    }
                    0xD0 -> {
                        val count = readLength(info, position)
                        val pairStride = Math.multiplyExact(referenceSize, 2)
                        require(count <= MAX_VISITED_OBJECTS && count <= remainingBytes(position) / pairStride) {
                            "Truncated binary property-list dictionary."
                        }
                        val keys = readReferences(position, count)
                        val values = readReferences(position, count)
                        LinkedHashMap<String, Any?>(count).also { result ->
                            repeat(count) { item ->
                                val key = readObject(keys[item], depth + 1) as? String
                                    ?: throw IllegalArgumentException("Binary property-list dictionary key must be a string.")
                                result[key] = readObject(values[item], depth + 1)
                            }
                        }
                    }
                    else -> throw IllegalArgumentException("Unsupported binary property-list object type 0x${type.toString(16)}.")
                }
            } finally {
                visiting[index] = false
            }
        }

        private fun readLength(info: Int, position: Position): Int {
            if (info < 15) return info
            val marker = readByte(position).toInt() and 0xFF
            require(marker and 0xF0 == 0x10) { "Invalid binary property-list extended length." }
            val size = 1 shl (marker and 0x0F)
            require(size in 1..8) { "Invalid binary property-list length size." }
            val value = readUnsigned(position, size)
            require(value in 0..Int.MAX_VALUE.toLong()) { "Binary property-list value is too large." }
            return value.toInt()
        }

        private fun readReferences(position: Position, count: Int): IntArray {
            require(count >= 0 && count <= remainingBytes(position) / referenceSize) {
                "Truncated binary property-list reference table."
            }
            val result = IntArray(count)
            repeat(count) { index ->
                val reference = readUnsigned(position, referenceSize)
                require(reference in 0 until objectCount.toLong()) { "Invalid binary property-list object reference." }
                result[index] = reference.toInt()
            }
            return result
        }

        private fun readByte(position: Position): Byte {
            require(position.value < offsetTableOffsetInt) { "Truncated binary property-list value." }
            return bytes[position.value++]
        }

        private fun readBytes(position: Position, count: Int): ByteArray {
            require(count >= 0 && position.value <= offsetTableOffsetInt - count) {
                "Truncated binary property-list payload."
            }
            return bytes.copyOfRange(position.value, position.value + count).also { position.value += count }
        }

        private fun readSigned(position: Position, size: Int): Long {
            var result = readUnsigned(position, size)
            if (size < 8 && size > 0) {
                val signBit = 1L shl (size * 8 - 1)
                if (result and signBit != 0L) result -= 1L shl (size * 8)
            }
            return result
        }

        private fun readUnsigned(offset: Long, size: Int): Long {
            require(offset >= 0 && size in 1..8 && offset + size <= bytes.size) { "Truncated binary property-list integer." }
            var result = 0L
            var cursor = offset.toInt()
            repeat(size) {
                result = (result shl 8) or (bytes[cursor++].toLong() and 0xFFL)
            }
            return result
        }

        private fun readUnsigned(position: Position, size: Int): Long {
            var result = 0L
            repeat(size) { result = (result shl 8) or (readByte(position).toLong() and 0xFFL) }
            return result
        }

        private data class Position(var value: Int)
    }
}
