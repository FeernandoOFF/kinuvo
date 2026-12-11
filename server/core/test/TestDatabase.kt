package kinuvo.server

import kinuvo.server.storage.KinuvoDatabase
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path

/** Installs an in-memory database on the caller's dispatcher, the test scheduler inside a test scope. */
internal val inMemoryDatabase: suspend (Path) -> KinuvoDatabase = { KinuvoDatabase.inMemory(currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default) }
