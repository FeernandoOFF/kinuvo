package kinuvo.protocol.connection

import kinuvo.protocol.session.SessionId
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

/** Cookie exchange uses the same catalog negotiation as Device bootstrap. */
@Serializable
data class BrowserSessionParams(val device: String, val token: String? = null, val pairingCode: String? = null,
    val timeZone: String? = null, @Required val catalogMajor: Int = CatalogVersion.Current)

/** [active] is false while the app is in the background. [viewing] is the Session currently on screen. */
@Serializable
data class PresenceParams(val active: Boolean, val viewing: SessionId? = null)
