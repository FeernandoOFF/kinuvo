package kinuvo.server.devices

import kinuvo.server.PairedDevice
import kinuvo.server.plugin.isFile
import kinuvo.server.plugin.readBytes
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.storage.NewDevice
import kinuvo.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Where the Devices file of an imported home is kept, readable only by its owner. */
class DevicesArchive(home: Path) {
    private val root = Path(home, "archive", "devices")

    fun file(name: String = DevicesImport.FILE) = Path(root, name)
}

/** The devices store could not be imported or archived; its file is kept. */
class DevicesImportFailed(reason: String, cause: Throwable? = null) :
    IllegalStateException("The devices store could not be imported: $reason. Its file was kept.", cause)

@Serializable
private data class DevicesFile(val devices: List<PairedDevice> = emptyList())

/** The id a token record takes from the hash it stores. */
internal fun tokenId(tokenSha256: String) = tokenSha256.take(24)

/**
 * Imports the paired Devices file (`server-devices.json`) of an earlier release into the database. The store imports at start while it has
 * no import receipt, in one transaction with the receipt, so a failed import retries; every Device goes to the Owner, which a fresh home
 * gets too. Once the receipt exists the file is archived by copy, verified and deleted, resuming after a crash.
 */
internal class DevicesImport(private val file: Path, private val database: KinuvoDatabase, private val archive: DevicesArchive, private val kinuvoSources: Sources) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun run() {
        val source = file.takeIf { it.isFile() }
        if (!database.ownership.imported()) {
            try {
                database.ownership.import(kinuvoSources.clock.now().toEpochMilliseconds(), source?.let(::devices).orEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw DevicesImportFailed(e.message ?: e::class.simpleName.orEmpty(), e)
            }
        }
        source?.let(::archive)
    }

    private fun devices(source: Path): List<NewDevice> = json.decodeFromString(DevicesFile.serializer(), source.readBytes().decodeToString()).devices.map { device ->
        val expiresAt = Instant.parse(device.expiresAt).toEpochMilliseconds()
        NewDevice(device.id, device.name, Instant.parse(device.pairedAt).toEpochMilliseconds(), device.lastSeen?.let { Instant.parse(it).toEpochMilliseconds() },
            device.tools, expiresAt, device.push, device.tailcatPhone, tokenId(device.tokenSha256), device.tokenSha256, device.capabilities)
    }

    private fun archive(source: Path) {
        val bytes = source.readBytes()
        val copy = archive.file(source.name)
        try {
            writeAtomically(copy, bytes, private = true)
            check(copy.readBytes().contentEquals(bytes)) { "the copy differs from its source" }
        } catch (e: Exception) {
            throw DevicesImportFailed("archiving $source failed (${e.message})", e)
        }
        SystemFileSystem.delete(source, mustExist = false)
    }

    companion object {
        const val FILE = "server-devices.json"
    }
}
