package kinuvo.server

import kinuvo.server.execution.ExecutionRecoveryStore
import kinuvo.server.execution.InboxJournal
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.storage.KinuvoDatabase
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path

/** Installs an in-memory database on the caller's dispatcher, the test scheduler inside a test scope. */
internal val inMemoryDatabase: suspend (Path) -> KinuvoDatabase = { KinuvoDatabase.inMemory(requireNotNull(currentCoroutineContext()[ContinuationInterceptor])) }

/** A fresh in-memory journal, for a ServerRuntime or NativeExecution a test builds without exercising persistence. */
internal suspend fun testInboxJournal(): InboxJournal = RoomInboxJournal(inMemoryDatabase(Path("unused")))

/** A fresh in-memory recovery store, for a ServerRuntime a test builds without exercising persistence. */
internal suspend fun testExecutionRecovery(): ExecutionRecoveryStore = RoomExecutionRecoveryStore(inMemoryDatabase(Path("unused")))
