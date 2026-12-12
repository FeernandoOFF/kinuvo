package kinuvo.server.jvm

import arrow.core.getOrElse
import arrow.core.raise.either
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.service.ServiceSetup
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.server.ServerSettings

/** Saves service settings, throwing a declared error as [IllegalArgumentException]. */
internal fun ServerSettings.saveServiceOrThrow(kind: ServiceKind, s: ServiceSettings, secretUpdates: Map<String, SecretUpdate> = emptyMap()): ServiceSetup =
    either { saveService(kind, s, secretUpdates) }.getOrElse { throw IllegalArgumentException(it.message) }
