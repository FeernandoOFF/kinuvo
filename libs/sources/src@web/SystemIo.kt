package kinuvo.sources

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual fun systemIo(): CoroutineDispatcher = Dispatchers.Default
