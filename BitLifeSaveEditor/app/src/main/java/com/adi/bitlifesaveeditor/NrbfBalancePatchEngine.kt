package com.adi.bitlifesaveeditor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Copy-on-write patcher driven exclusively by the read-only NRBF locator.
 * It intentionally does not fall back to marker-relative offsets.
 */
internal data class NrbfBalanceInspection(
    val location: NrbfBalanceLocation,
    val sourceSha256: String
)

internal object NrbfBalancePatchEngine {
    internal const val MAX_BALANCE = 1.0e18

    fun inspect(source: ByteArray): NrbfBalanceInspection? {
        val parsed = NrbfBalanceLocator.locateDetailed(source)
        val location = (parsed as? NrbfBalanceParseResult.Success)?.location ?: return null
        return NrbfBalanceInspection(location, sha256(source))
    }

    fun patch(
        source: ByteArray,
        inspection: NrbfBalanceInspection,
        amount: Double
    ): ByteArray? {
        if (!amount.isFinite() || amount < 0.0 || amount > MAX_BALANCE) return null
        if (sha256(source) != inspection.sourceSha256) return null

        val current = inspect(source) ?: return null
        if (current.location != inspection.location ||
            current.sourceSha256 != inspection.sourceSha256
        ) return null

        val offset = inspection.location.offset
        if (offset < 0 || offset > source.size - java.lang.Double.BYTES) return null

        val edited = source.copyOf()
        ByteBuffer.wrap(edited, offset, java.lang.Double.BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putDouble(amount)

        return edited.takeIf { verify(source, it, inspection, amount) }
    }

    fun verify(
        source: ByteArray,
        edited: ByteArray,
        inspection: NrbfBalanceInspection,
        expectedAmount: Double
    ): Boolean {
        if (source.size != edited.size) return false
        if (sha256(source) != inspection.sourceSha256) return false
        if (!expectedAmount.isFinite() || expectedAmount < 0.0 || expectedAmount > MAX_BALANCE) return false

        val sourceResult = NrbfBalanceLocator.locateDetailed(source)
        val sourceLocation = (sourceResult as? NrbfBalanceParseResult.Success)?.location ?: return false
        if (sourceLocation != inspection.location) return false

        val editedResult = NrbfBalanceLocator.locateDetailed(edited)
        val editedLocation = (editedResult as? NrbfBalanceParseResult.Success)?.location ?: return false
        if (editedLocation.offset != sourceLocation.offset ||
            editedLocation.rootType != sourceLocation.rootType ||
            editedLocation.financesType != sourceLocation.financesType ||
            editedLocation.value != expectedAmount
        ) return false

        val changedStart = sourceLocation.offset
        val changedEnd = changedStart + java.lang.Double.BYTES
        if (changedStart < 0 || changedEnd > source.size) return false
        return source.indices.all { index ->
            index in changedStart until changedEnd || source[index] == edited[index]
        }
    }

    fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(data)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
