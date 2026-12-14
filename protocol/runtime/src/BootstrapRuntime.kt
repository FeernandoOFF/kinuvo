package kinuvo.protocol.runtime

import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription

/** Bootstrap never opens a stream or elects a Device receiver. [peer] is host-verified tunnel identity. */
interface BootstrapRuntime {
    suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String? = null): Outcome<BootstrapResult>
    suspend fun describe(credential: Credential, catalogMajor: Int): Outcome<ConnectionDescription>
}
