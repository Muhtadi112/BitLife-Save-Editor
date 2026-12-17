package com.adi.bitlifesaveeditor

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Read-only NRBF record walker for the specific path:
 * Life.<Finances>k__BackingField ->
 * SimFinances.<BankBalance>k__BackingField (PrimitiveType.Double).
 *
 * This prototype never invokes BinaryFormatter or constructs game classes.
 * It is deliberately not wired into BalancePatchEngine until it is validated
 * against user-supplied real save copies from supported BitLife versions.
 */
internal data class NrbfBalanceLocation(
    val offset: Int,
    val value: Double,
    val rootType: String,
    val financesType: String
)

internal enum class NrbfErrorCode {
    INVALID_HEADER,
    INPUT_TOO_LARGE,
    MALFORMED_STREAM,
    UNSUPPORTED_RECORD,
    RESOURCE_LIMIT,
    TARGET_NOT_FOUND,
    INVALID_BALANCE
}

internal sealed interface NrbfBalanceParseResult {
    data class Success(val location: NrbfBalanceLocation) : NrbfBalanceParseResult
    data class Failure(val code: NrbfErrorCode, val description: String) : NrbfBalanceParseResult
}

internal object NrbfBalanceLocator {
    fun locateDetailed(data: ByteArray): NrbfBalanceParseResult {
        if (data.size < 17 || data.firstOrNull()?.toInt()?.and(0xff) != 0) {
            return NrbfBalanceParseResult.Failure(
                NrbfErrorCode.INVALID_HEADER,
                "File does not begin with a complete NRBF serialization header."
            )
        }
        if (data.size > 64 * 1024 * 1024) {
            return NrbfBalanceParseResult.Failure(
                NrbfErrorCode.INPUT_TOO_LARGE,
                "Save exceeds the 64 MiB parser limit."
            )
        }

        // Validate the complete SerializationHeaderRecord before entering the
        // walker. Otherwise invalid root/header/version fields are misreported
        // as TARGET_NOT_FOUND when Parser.locate() returns null.
        val header = ByteBuffer.wrap(data, 1, 16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val rootId = header.int
        val headerId = header.int
        val majorVersion = header.int
        val minorVersion = header.int
        if (rootId <= 0 || headerId != -1 || majorVersion != 1 || minorVersion != 0) {
            return NrbfBalanceParseResult.Failure(
                NrbfErrorCode.INVALID_HEADER,
                "NRBF serialization header fields are invalid or unsupported."
            )
        }

        return try {
            val location = Parser(data).locate()
            if (location != null) {
                NrbfBalanceParseResult.Success(location)
            } else {
                NrbfBalanceParseResult.Failure(
                    NrbfErrorCode.TARGET_NOT_FOUND,
                    "The expected Life.Finances.SimFinances.BankBalance Double field was not found or did not match its declared type."
                )
            }
        } catch (error: IllegalArgumentException) {
            val message = error.message ?: "Malformed NRBF stream."
            val code = when {
                message.startsWith("Unsupported NRBF record") ||
                    message.startsWith("Unsupported NRBF primitive") ||
                    message.startsWith("Unsupported NRBF binary type") ->
                    NrbfErrorCode.UNSUPPORTED_RECORD
                message.contains("limit") || message.contains("too large") ||
                    message.contains("budget") || message.contains("nesting") ->
                    NrbfErrorCode.RESOURCE_LIMIT
                message.contains("Double") || message.contains("balance") ->
                    NrbfErrorCode.INVALID_BALANCE
                else -> NrbfErrorCode.MALFORMED_STREAM
            }
            NrbfBalanceParseResult.Failure(code, message)
        } catch (_: Exception) {
            NrbfBalanceParseResult.Failure(
                NrbfErrorCode.MALFORMED_STREAM,
                "NRBF parsing failed unexpectedly; no data was modified."
            )
        }
    }

    /** Compatibility adapter for existing callers; new code should inspect locateDetailed(). */
    fun locate(data: ByteArray): NrbfBalanceLocation? =
        (locateDetailed(data) as? NrbfBalanceParseResult.Success)?.location
}

private class Parser(private val data: ByteArray) {
    private companion object {
        const val RECORD_HEADER = 0
        const val RECORD_CLASS_WITH_ID = 1
        const val RECORD_SYSTEM_CLASS = 2
        const val RECORD_CLASS = 3
        const val RECORD_SYSTEM_CLASS_WITH_TYPES = 4
        const val RECORD_CLASS_WITH_TYPES = 5
        const val RECORD_STRING = 6
        const val RECORD_BINARY_ARRAY = 7
        const val RECORD_PRIMITIVE_TYPED = 8
        const val RECORD_REFERENCE = 9
        const val RECORD_NULL = 10
        const val RECORD_MESSAGE_END = 11
        const val RECORD_LIBRARY = 12
        const val RECORD_NULL_RUN_BYTE = 13
        const val RECORD_NULL_RUN_INT = 14
        const val RECORD_ARRAY_PRIMITIVE = 15
        const val RECORD_ARRAY_OBJECT = 16
        const val RECORD_ARRAY_STRING = 17

        const val BINARY_PRIMITIVE = 0
        const val BINARY_SYSTEM_CLASS = 3
        const val BINARY_CLASS = 4
        const val BINARY_PRIMITIVE_ARRAY = 7
        const val BINARY_OBJECT = 2

        const val PRIMITIVE_NULL = 17
        const val PRIMITIVE_STRING = 18
        const val PRIMITIVE_DOUBLE = 6

        const val MAX_SAVE_BYTES = 64 * 1024 * 1024
        const val MAX_STRING_BYTES = 1024 * 1024
        const val MAX_COLLECTION_COUNT = 1_000_000
        const val MAX_CLASS_MEMBERS = 100_000
        const val MAX_TOTAL_MEMBERS = 250_000
        const val MAX_OBJECTS = 250_000
        const val MAX_LIBRARIES = 1_024
        const val MAX_DEPTH = 128
    }

    private data class MemberType(
        val binaryType: Int,
        val primitiveType: Int? = null,
        val className: String? = null,
        val libraryId: Int? = null
    )

    private data class ClassMetadata(
        val className: String,
        val libraryId: Int?,
        val memberNames: List<String>,
        val memberTypes: List<MemberType>
    )

    private data class ParsedValue(
        val objectId: Int? = null,
        val referenceId: Int? = null,
        val primitiveType: Int? = null,
        val primitiveOffset: Int? = null,
        val doubleValue: Double? = null
    )

    private class ParsedObject(
        val objectId: Int,
        val className: String,
        val libraryId: Int?,
        val memberTypes: Map<String, MemberType>
    ) {
        val members = linkedMapOf<String, ParsedValue>()
    }

    private val metadata = HashMap<Int, ClassMetadata>()
    private val objects = HashMap<Int, ParsedObject>()
    private val libraries = HashMap<Int, String>()
    private val referencedLibraryIds = HashSet<Int>()
    private val objectIds = HashSet<Int>()
    private val referenceIds = HashSet<Int>()
    private var position = 0
    private var rootId = 0
    private var objectCount = 0
    private var totalMemberCount = 0

    fun locate(): NrbfBalanceLocation? {
        if (data.size < 17 || data.size > MAX_SAVE_BYTES) return null
        if (readUnsignedByte() != RECORD_HEADER) return null

        rootId = readInt()
        val headerId = readInt()
        val majorVersion = readInt()
        val minorVersion = readInt()
        if (rootId <= 0 || headerId != -1 || majorVersion != 1 || minorVersion != 0) return null

        var messageEnded = false
        while (position < data.size) {
            if (peekUnsignedByte() == RECORD_MESSAGE_END) {
                readUnsignedByte()
                messageEnded = true
                break
            }
            readRecordValue(0)
        }
        if (!messageEnded || position != data.size) return null
        if (referenceIds.any { it !in objectIds }) fail("Unresolved NRBF object reference")
        if (referencedLibraryIds.any { it !in libraries }) fail("Unresolved NRBF library reference")

        val root = objects[rootId] ?: return null
        if (simpleTypeName(root.className) != "Life") return null
        val rootLibrary = root.libraryId?.let(libraries::get) ?: return null
        if (simpleAssemblyName(rootLibrary) != "Assembly-CSharp") return null

        val financesValue = root.members["<Finances>k__BackingField"] ?: return null
        val financesId = financesValue.objectId ?: financesValue.referenceId ?: return null
        val finances = objects[financesId] ?: return null
        if (simpleTypeName(finances.className) != "SimFinances") return null
        val financesLibrary = finances.libraryId?.let(libraries::get) ?: return null
        if (simpleAssemblyName(financesLibrary) != "Assembly-CSharp") return null

        val declaredFinancesType = root.memberTypes["<Finances>k__BackingField"] ?: return null
        if (declaredFinancesType.binaryType != BINARY_OBJECT) {
            if (declaredFinancesType.binaryType != BINARY_CLASS ||
                simpleTypeName(declaredFinancesType.className ?: "") != "SimFinances" ||
                declaredFinancesType.libraryId != finances.libraryId
            ) return null
        }

        val balance = finances.members["<BankBalance>k__BackingField"] ?: return null
        if (balance.primitiveType != PRIMITIVE_DOUBLE) {
            fail("Invalid BankBalance primitive type: expected Double")
        }
        val offset = balance.primitiveOffset
            ?: fail("Invalid BankBalance value offset")
        val value = balance.doubleValue
            ?: fail("Invalid BankBalance Double value")
        if (!value.isFinite()) {
            fail("Invalid BankBalance value: non-finite Double")
        }

        return NrbfBalanceLocation(
            offset = offset,
            value = value,
            rootType = root.className,
            financesType = finances.className
        )
    }

    private fun readRecordValue(depth: Int): ParsedValue {
        if (depth > MAX_DEPTH) fail("NRBF nesting limit exceeded")

        var recordType = readUnsignedByte()
        while (recordType == RECORD_LIBRARY) {
            val libraryId = readInt()
            if (libraryId <= 0 || libraries.size >= MAX_LIBRARIES || libraries.containsKey(libraryId)) {
                fail("Invalid or duplicate NRBF library id")
            }
            libraries[libraryId] = readString()
            recordType = readUnsignedByte()
        }

        return when (recordType) {
            RECORD_CLASS_WITH_ID -> readClassWithId(depth)
            RECORD_SYSTEM_CLASS -> readClassWithoutTypes(depth, systemClass = true)
            RECORD_CLASS -> readClassWithoutTypes(depth, systemClass = false)
            RECORD_SYSTEM_CLASS_WITH_TYPES -> readClassWithTypes(depth, systemClass = true)
            RECORD_CLASS_WITH_TYPES -> readClassWithTypes(depth, systemClass = false)
            RECORD_STRING -> {
                val objectId = readInt()
                registerObjectId(objectId)
                readString()
                ParsedValue(objectId = objectId)
            }
            RECORD_BINARY_ARRAY -> readBinaryArray(depth)
            RECORD_PRIMITIVE_TYPED -> readPrimitive(readUnsignedByte())
            RECORD_REFERENCE -> {
                val referenceId = readInt()
                if (referenceId <= 0) fail("Invalid NRBF object reference")
                referenceIds += referenceId
                if (referenceIds.size > MAX_OBJECTS) fail("NRBF reference limit exceeded")
                ParsedValue(referenceId = referenceId)
            }
            RECORD_NULL -> ParsedValue()
            RECORD_ARRAY_PRIMITIVE -> readSinglePrimitiveArray()
            RECORD_ARRAY_OBJECT, RECORD_ARRAY_STRING -> readSingleRecordArray(depth)
            else -> fail("Unsupported NRBF record type $recordType")
        }
    }

    private fun readClassWithId(depth: Int): ParsedValue {
        val objectId = readInt()
        val metadataId = readInt()
        val classMetadata = metadata[metadataId] ?: fail("Unknown NRBF metadata id $metadataId")
        return readClassInstance(objectId, classMetadata, depth + 1)
    }

    private fun readClassWithoutTypes(depth: Int, systemClass: Boolean): ParsedValue {
        val objectId = readInt()
        val className = readString()
        val memberNames = readMemberNames()
        val libraryId = if (systemClass) null else readLibraryId()

        val classMetadata = ClassMetadata(
            className = className,
            libraryId = libraryId,
            memberNames = memberNames,
            memberTypes = List(memberNames.size) { MemberType(BINARY_OBJECT) }
        )
        metadata[objectId] = classMetadata
        return readClassInstance(objectId, classMetadata, depth + 1)
    }

    private fun readClassWithTypes(depth: Int, systemClass: Boolean): ParsedValue {
        val objectId = readInt()
        val className = readString()
        val memberNames = readMemberNames()

        val binaryTypes = List(memberNames.size) { readUnsignedByte() }
        val memberTypes = binaryTypes.map { readMemberType(it) }
        val libraryId = if (systemClass) null else readLibraryId()

        val classMetadata = ClassMetadata(className, libraryId, memberNames, memberTypes)
        metadata[objectId] = classMetadata
        return readClassInstance(objectId, classMetadata, depth + 1)
    }

    private fun readLibraryId(): Int {
        val libraryId = readInt()
        if (libraryId <= 0) fail("Invalid NRBF library reference")
        referencedLibraryIds += libraryId
        if (referencedLibraryIds.size > MAX_LIBRARIES) fail("NRBF library reference limit exceeded")
        return libraryId
    }

    private fun readMemberNames(): List<String> {
        val count = readCount()
        if (count > MAX_CLASS_MEMBERS || totalMemberCount > MAX_TOTAL_MEMBERS - count) {
            fail("NRBF class member budget exceeded")
        }
        totalMemberCount += count
        val names = List(count) { readString() }
        ensureUniqueMemberNames(names)
        return names
    }

    private fun readMemberType(binaryType: Int): MemberType {
        return when (binaryType) {
            BINARY_PRIMITIVE -> MemberType(binaryType, readUnsignedByte())
            BINARY_SYSTEM_CLASS -> MemberType(binaryType, className = readString())
            BINARY_CLASS -> {
                val className = readString()
                val libraryId = readLibraryId()
                MemberType(binaryType, className = className, libraryId = libraryId)
            }
            BINARY_PRIMITIVE_ARRAY -> MemberType(binaryType, readUnsignedByte())
            in 1..6 -> MemberType(binaryType)
            else -> fail("Unsupported NRBF binary type $binaryType")
        }
    }

    private fun readClassInstance(
        objectId: Int,
        classMetadata: ClassMetadata,
        depth: Int
    ): ParsedValue {
        registerObjectId(objectId)
        val memberTypesByName = classMetadata.memberNames.zip(classMetadata.memberTypes).toMap()
        val instance = ParsedObject(objectId, classMetadata.className, classMetadata.libraryId, memberTypesByName)
        objects[objectId] = instance

        classMetadata.memberNames.forEachIndexed { index, memberName ->
            val memberType = classMetadata.memberTypes[index]
            val value = if (
                memberType.binaryType == BINARY_PRIMITIVE &&
                memberType.primitiveType != PRIMITIVE_STRING
            ) {
                readPrimitive(memberType.primitiveType ?: fail("Missing primitive type"))
            } else {
                readRecordValue(depth + 1)
            }
            instance.members[memberName] = value
        }
        return ParsedValue(objectId = objectId)
    }

    private fun readBinaryArray(depth: Int): ParsedValue {
        val objectId = readInt()
        registerObjectId(objectId)
        val arrayType = readUnsignedByte()
        if (arrayType !in 0..5) fail("Invalid NRBF binary array kind")

        val rank = readCount()
        if (rank == 0 || rank > 32) fail("Invalid NRBF array rank")
        val lengths = List(rank) { readCount() }
        if (arrayType in 3..5) repeat(rank) { readInt() }

        val elementBinaryType = readUnsignedByte()
        val elementType = readMemberType(elementBinaryType)
        var elementCount = 1L
        for (length in lengths) {
            if (length != 0 && elementCount > MAX_COLLECTION_COUNT.toLong() / length.toLong()) {
                fail("NRBF array is too large")
            }
            elementCount *= length.toLong()
        }

        if (elementType.binaryType == BINARY_PRIMITIVE) {
            val primitiveType = elementType.primitiveType ?: fail("Missing array primitive type")
            repeat(elementCount.toInt()) { readPrimitive(primitiveType) }
        } else {
            readArrayElements(elementCount.toInt(), depth + 1)
        }
        return ParsedValue(objectId = objectId)
    }

    private fun readSinglePrimitiveArray(): ParsedValue {
        val objectId = readInt()
        registerObjectId(objectId)
        val length = readCount()
        val primitiveType = readUnsignedByte()
        repeat(length) { readPrimitive(primitiveType) }
        return ParsedValue(objectId = objectId)
    }

    private fun readSingleRecordArray(depth: Int): ParsedValue {
        val objectId = readInt()
        registerObjectId(objectId)
        val length = readCount()
        readArrayElements(length, depth + 1)
        return ParsedValue(objectId = objectId)
    }

    private fun readArrayElements(count: Int, depth: Int) {
        var remaining = count
        while (remaining > 0) {
            when (peekUnsignedByte()) {
                RECORD_NULL_RUN_BYTE -> {
                    readUnsignedByte()
                    val nullCount = readUnsignedByte()
                    if (nullCount == 0 || nullCount > remaining) fail("Invalid NRBF null run")
                    remaining -= nullCount
                }
                RECORD_NULL_RUN_INT -> {
                    readUnsignedByte()
                    val nullCount = readCount()
                    if (nullCount == 0 || nullCount > remaining) fail("Invalid NRBF null run")
                    remaining -= nullCount
                }
                else -> {
                    readRecordValue(depth + 1)
                    remaining--
                }
            }
        }
    }

    private fun readPrimitive(primitiveType: Int): ParsedValue {
        val valueOffset = position
        return when (primitiveType) {
            1, 2, 10 -> {
                skip(1)
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            3, 7, 14 -> {
                skip(2)
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            5 -> {
                skip(16)
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            PRIMITIVE_DOUBLE -> {
                val value = Double.fromBits(readLong())
                ParsedValue(
                    primitiveType = primitiveType,
                    primitiveOffset = valueOffset,
                    doubleValue = value
                )
            }
            8, 11, 15 -> {
                skip(4)
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            9, 12, 13, 16 -> {
                skip(8)
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            PRIMITIVE_NULL -> ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            PRIMITIVE_STRING -> {
                readString()
                ParsedValue(primitiveType = primitiveType, primitiveOffset = valueOffset)
            }
            else -> fail("Unsupported NRBF primitive type $primitiveType")
        }
    }

    private fun registerObjectId(objectId: Int) {
        if (objectId <= 0) fail("Invalid NRBF object id")
        objectCount++
        if (objectCount > MAX_OBJECTS) fail("NRBF object limit exceeded")
        if (!objectIds.add(objectId)) fail("Duplicate NRBF object id $objectId")
    }

    private fun ensureUniqueMemberNames(names: List<String>) {
        if (names.toSet().size != names.size) fail("Duplicate NRBF member name")
    }

    private fun simpleTypeName(name: String): String {
        // NRBF stores the class name separately from its BinaryLibrary identity.
        // A comma here is not an assembly qualifier; accepting and stripping it
        // could make a malformed/ambiguous class name look like a trusted target.
        if (name.contains(',')) return ""
        return name.substringAfterLast('.').trim()
    }

    private fun simpleAssemblyName(name: String): String =
        name.substringBefore(',').trim()

    private fun readString(): String {
        var length = 0L
        for (index in 0 until 5) {
            val next = readUnsignedByte()
            val payload = next and 0x7f
            // A 32-bit 7-bit encoded length has only four usable bits in byte five.
            if (index == 4 && payload > 0x07) fail("NRBF string length overflows Int32")
            length = length or (payload.toLong() shl (index * 7))
            if ((next and 0x80) == 0) {
                if (index > 0 && payload == 0) fail("Non-canonical NRBF string length")
                if (length > MAX_STRING_BYTES) fail("NRBF string is too large")
                return decodeUtf8(readBytes(length.toInt()))
            }
        }
        fail("Malformed NRBF string length")
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            fail("Malformed NRBF UTF-8 string")
        }
    }

    private fun readCount(): Int {
        val count = readInt()
        if (count < 0 || count > MAX_COLLECTION_COUNT) fail("Invalid NRBF collection count")
        return count
    }

    private fun readUnsignedByte(): Int {
        if (position >= data.size) fail("Unexpected end of NRBF stream")
        return data[position++].toInt() and 0xff
    }

    private fun peekUnsignedByte(): Int {
        if (position >= data.size) fail("Unexpected end of NRBF stream")
        return data[position].toInt() and 0xff
    }

    private fun readInt(): Int {
        if (position > data.size - 4) fail("Unexpected end of NRBF stream")
        val value =
            (data[position].toInt() and 0xff) or
                ((data[position + 1].toInt() and 0xff) shl 8) or
                ((data[position + 2].toInt() and 0xff) shl 16) or
                ((data[position + 3].toInt() and 0xff) shl 24)
        position += 4
        return value
    }

    private fun readLong(): Long {
        if (position > data.size - 8) fail("Unexpected end of NRBF stream")
        var value = 0L
        repeat(8) { index ->
            value = value or ((data[position + index].toLong() and 0xffL) shl (index * 8))
        }
        position += 8
        return value
    }

    private fun readBytes(length: Int): ByteArray {
        if (length < 0 || position > data.size - length) fail("Unexpected end of NRBF stream")
        val result = data.copyOfRange(position, position + length)
        position += length
        return result
    }

    private fun skip(length: Int) {
        if (length < 0 || position > data.size - length) fail("Unexpected end of NRBF stream")
        position += length
    }

    private fun fail(message: String): Nothing = throw IllegalArgumentException(message)

}
