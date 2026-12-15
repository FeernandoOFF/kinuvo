package kinuvo.server

import kinuvo.protocol.RequestType
import kotlinx.serialization.KSerializer

/** A request with a name and payloads the catalog doesn't declare, for sending what a Server must refuse or misread. */
class RawRequest<P, R>(override val name: String, override val params: KSerializer<P>, override val result: KSerializer<R>) : RequestType<P, R>
