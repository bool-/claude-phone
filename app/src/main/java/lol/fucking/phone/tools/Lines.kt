package lol.fucking.phone.tools

import android.annotation.SuppressLint
import android.content.Context
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager

/** One of the phone's SIM lines, as the settings screen shows it. */
internal data class Line(val subId: Int, val name: String, val iccId: String?, val number: String?)

internal object Lines {
    /** The phone's active lines, by name ("Personal", "Work"). Empty without phone-state access. */
    @SuppressLint("MissingPermission")
    fun list(context: Context): List<Line> = runCatching {
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return@runCatching emptyList<Line>()
        sm.activeSubscriptionInfoList.orEmpty().map { info ->
            val name = info.displayName?.toString()?.trim()?.ifEmpty { null } ?: "SIM ${info.simSlotIndex + 1}"
            Line(info.subscriptionId, name, info.iccId, info.number?.trim()?.ifEmpty { null })
        }
    }.onFailure { android.util.Log.w("Lines", "subscription list failed: ${it.javaClass.simpleName} ${it.message}") }
        .getOrDefault(emptyList())

    /** SMS manager for [subId], or the phone's default texting line when [subId] is -1 or unknown. */
    fun smsManager(context: Context, subId: Int): SmsManager? {
        val base = context.getSystemService(SmsManager::class.java) ?: return null
        val chosen = if (subId >= 0) subId else SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (chosen != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(chosen) else base
    }

    /** The calling account for [subId] (matched on its SIM id), or null to let Telecom choose. */
    @SuppressLint("MissingPermission")
    fun callAccount(context: Context, subId: Int): PhoneAccountHandle? {
        if (subId < 0) return null
        val line = list(context).firstOrNull { it.subId == subId } ?: return null
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
        return runCatching {
            telecom.callCapablePhoneAccounts.firstOrNull { h ->
                val id = h.id
                (line.iccId?.takeIf { it.isNotBlank() }?.let { id.contains(it) } == true) || id.contains(subId.toString())
            }
        }.getOrNull()
    }
}
