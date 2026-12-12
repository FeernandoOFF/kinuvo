package kinuvo.sources

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual fun systemIo(): CoroutineDispatcher = Dispatchers.IO
