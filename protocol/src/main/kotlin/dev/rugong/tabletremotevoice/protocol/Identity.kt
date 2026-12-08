// SPDX-License-Identifier: GPL-3.0-only
// Strict RC003-MS identity from OpenRemoteAssistant DeviceProfile.swift.
// A.7.0.7 is the tuple reported in OpenRemoteAssistant issue #1 and is not accepted.

package dev.rugong.tabletremotevoice.protocol

data class PnpIdentity(
    val vendorIdSource: Int,
    val vendorId: Int,
    val productId: Int,
    val productVersion: Int,
) {
    companion object {
        fun parse(data: ByteArray): PnpIdentity? {
            if (data.size != 7) return null
            fun le(offset: Int) = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            return PnpIdentity(
                vendorIdSource = data[0].toInt() and 0xFF,
                vendorId = le(1),
                productId = le(3),
                productVersion = le(5),
            )
        }
    }
}

data class RemoteIdentity(
    val manufacturer: String,
    val model: String,
    val hardware: String,
    val firmware: String,
    val software: String,
    val pnp: PnpIdentity?,
) {
    companion object {
        fun clean(raw: String?): String? {
            if (raw == null) return null
            val cleaned = raw.filter { !it.isWhitespace() && !it.isISOControl() }
            return cleaned.ifEmpty { null }
        }

        fun fromGatt(
            manufacturer: String?,
            model: String?,
            hardware: String?,
            firmware: String?,
            software: String?,
            pnp: PnpIdentity?,
        ): RemoteIdentity? {
            val m = clean(manufacturer) ?: return null
            val mo = clean(model) ?: return null
            val h = clean(hardware) ?: return null
            val f = clean(firmware) ?: return null
            val s = clean(software) ?: return null
            return RemoteIdentity(m, mo, h, f, s, pnp)
        }
    }
}

enum class IdentityVerdict {
    ACCEPTED,
    DIAGNOSTIC_A707,
    REJECTED_A707,
    UNSUPPORTED,
}

data class IdentityDecision(
    val verdict: IdentityVerdict,
    val message: String,
) {
    val mayOpenMicrophone: Boolean
        get() = verdict == IdentityVerdict.ACCEPTED || verdict == IdentityVerdict.DIAGNOSTIC_A707
}

object Rc003Profile {
    const val VENDOR_ID = 0x2717
    const val PRODUCT_ID = 0x32B8

    val accepted = RemoteIdentity(
        manufacturer = "MIOM",
        model = "RC003",
        hardware = "V2.0",
        firmware = "2671",
        software = "A.7.0.6",
        pnp = PnpIdentity(1, VENDOR_ID, PRODUCT_ID, 0x00A4),
    )

    private const val rejectedSoftware = "A.7.0.7"

    fun classify(identity: RemoteIdentity, allowUnverifiedA707: Boolean = false): IdentityDecision {
        if (identity == accepted) {
            return IdentityDecision(
                IdentityVerdict.ACCEPTED,
                "RC003-MS 身份通过：MIOM / RC003 / V2.0 / 2671 / A.7.0.6。",
            )
        }
        if (isRecordedA707(identity)) {
            val base = "软件版本是 A.7.0.7。OpenRemoteAssistant 0.2.10 拒绝这一固件（Issue #1）。" +
                "除软件版本外，制造商、型号、硬件、固件和 PnP 与 A.7.0.6 相同。" +
                "本程序不把它当作已验证可用。"
            return if (allowUnverifiedA707) {
                IdentityDecision(
                    IdentityVerdict.DIAGNOSTIC_A707,
                    "$base 诊断开关已打开：可以试听，界面会一直标明未验证。",
                )
            } else {
                IdentityDecision(
                    IdentityVerdict.REJECTED_A707,
                    "$base 默认不开麦。若要在这只遥控器上自行试听，请打开「未验证固件诊断」。",
                )
            }
        }
        return IdentityDecision(
            IdentityVerdict.UNSUPPORTED,
            "型号或硬件/固件/软件/PnP 不在已验证列表中：" +
                "${identity.manufacturer} / ${identity.model} / ${identity.hardware} / " +
                "${identity.firmware} / ${identity.software}。不会开麦。",
        )
    }

    private fun isRecordedA707(identity: RemoteIdentity): Boolean =
        identity.manufacturer == accepted.manufacturer &&
            identity.model == accepted.model &&
            identity.hardware == accepted.hardware &&
            identity.firmware == accepted.firmware &&
            identity.software == rejectedSoftware &&
            identity.pnp == accepted.pnp
}
