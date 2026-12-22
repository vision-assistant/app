package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.CatalogRevision
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Only signed sequence numbers and content hashes form storage paths. Never use a remote filename. */
internal data class OtaGeneration(val sequence: Long, val sha: String, val version: String) {
    constructor(manifest: SignedChannelManifestDto) :
        this(manifest.catalogSeq, manifest.catalogSha256, manifest.activeVersion)

    init {
        require(sequence > 0 && ReleaseManifestParser.HEX_DIGEST.matches(sha))
    }

    val revision get() = CatalogRevision(sequence, version, sha)
    val directoryName get() = "$sequence-${sha.lowercase()}"
}

/** A descriptor always gets both the runtime and its model from this single snapshot. */
internal class ModelSet(
    val root: File,
    val generation: OtaGeneration?,
    val files: BundleFiles,
) {
    val verified = ConcurrentHashMap<BundleId, InstalledBundleReceipt>()

    fun directory(id: BundleId): File = File(root, id.wireId).also {
        require(!Files.isSymbolicLink(it.toPath()) && it.canonicalFile.parentFile == root.canonicalFile)
    }
}

/** Pending bytes are resumable, but unreachable from the accepted catalog until its single commit. */
internal class ModelSets(private val home: File, private val releases: ReleaseIndex) {
    private val legacy = File(home, "models")
    private val generations = File(home, "model-sets")

    @Volatile
    private var selected: ModelSet? = null

    private fun checkedChild(parent: File, name: String): File {
        val child = File(parent, name)
        require(!Files.isSymbolicLink(child.toPath()) && child.canonicalFile.parentFile == parent.canonicalFile)
        check(child.isDirectory || child.mkdirs() || child.isDirectory)
        return child
    }

    private fun root(generation: OtaGeneration?): File =
        if (generation == null) checkedChild(home, legacy.name)
        else checkedChild(checkedChild(home, generations.name), generation.directoryName)

    private fun installed(generation: OtaGeneration?): ModelSet {
        val dir = root(generation)
        return ModelSet(dir, generation, BundleFiles(dir, releases::activeVersion, releases::activeCatalogSha, releases::matches))
    }

    fun loaded(): ModelSet? = selected

    fun active(): ModelSet = selected ?: synchronized(this) {
        selected ?: installed(releases.activeGeneration()).also { selected = it }
    }

    fun candidate(): ModelSet {
        val expected = checkNotNull(releases.pendingGeneration())
        val dir = root(expected)
        check(dir != active().root)
        return ModelSet(dir, expected, BundleFiles(dir, { expected.version }, { expected.sha }) { id, receipt ->
            releases.matches(id, receipt, pending = true)
        })
    }

    /** Validate a receipt from a previous process against actual bytes before it can count as ready. */
    suspend fun resume(candidate: ModelSet, id: BundleId): Boolean {
        val dir = candidate.directory(id)
        if (!dir.exists()) return false
        val receipt = candidate.files.validate(id, dir)
        if (receipt != null) {
            candidate.verified[id] = receipt
            return true
        }
        // Keep resumable .part files. A completed but damaged set must be rebuilt from a clean directory.
        val seal = File(dir, BundleFiles.RECEIPT).toPath()
        if (Files.exists(seal, LinkOption.NOFOLLOW_LINKS)) removeTree(dir.toPath())
        return false
    }

    /**
     * No suspension or per-bundle rename at the switch. Allocate the new snapshot before committing.
     * A killed process recovers the same root from the signed catalog and its atomic selector.
     */
    @Synchronized
    fun commit(candidate: ModelSet): Boolean {
        val generation = checkNotNull(candidate.generation)
        if (generation != releases.pendingGeneration() || candidate.root != root(generation) ||
            candidate.root == active().root) return false
        val next = installed(generation)
        for (id in BundleId.entries) {
            val receipt = candidate.verified[id] ?: return false
            if (receipt.version != generation.version || receipt.catalogSha256 != generation.sha ||
                !candidate.files.matchesSeal(id, candidate.directory(id), receipt)) return false
            next.verified[id] = receipt
        }
        if (!releases.commitGeneration(generation)) return false
        selected = next
        return true
    }

    /** Retire only older generations, after all six smoke results for this exact install have passed. */
    fun retireOlderSets(active: ModelSet) {
        val generation = active.generation ?: return
        if (active !== selected || releases.activeGeneration() != generation) return
        val base = generations.toPath()
        if (Files.isSymbolicLink(base)) return
        generations.listFiles().orEmpty().filter { dir ->
            val seq = dir.name.substringBefore('-').toLongOrNull()
            seq != null && seq < generation.sequence && ReleaseManifestParser.HEX_DIGEST.matches(dir.name.substringAfter('-'))
        }.forEach { removeTree(it.toPath()) }
        if (legacy.isDirectory && !Files.isSymbolicLink(legacy.toPath())) {
            for (id in BundleId.entries) {
                removeTree(File(legacy, id.wireId).toPath())
                removeTree(File(legacy, "${id.wireId}.previous").toPath())
            }
        }
    }

    private fun removeTree(path: Path) {
        // Never traverse links, including links underneath an interrupted download.
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (Files.isDirectory(path)) Files.newDirectoryStream(path).use { children ->
            for (child in children) removeTree(child)
        }
        Files.deleteIfExists(path)
    }
}
