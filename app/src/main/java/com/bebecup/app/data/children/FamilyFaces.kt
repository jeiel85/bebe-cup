package com.bebecup.app.data.children

import android.net.Uri
import android.util.Log
import com.bebecup.app.ai.faceid.FaceIdModelStore
import com.bebecup.app.ai.faceid.FaceIdUnavailableException
import com.bebecup.app.ai.faceid.FaceVectors
import com.bebecup.app.ai.faceid.PhotoFaceReader
import com.bebecup.app.data.BabyPhoto
import com.bebecup.app.domain.children.FaceMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 아이 얼굴 구분: finds the faces in photos, matches them to the children the
 * parent has named, and groups the rest so the parent can name them. All local.
 *
 * Only faces the parent named become examples ([FaceReferenceEntity]); faces the
 * app matched itself never do, so one wrong guess cannot teach it more wrong
 * guesses. Matches are recomputed whenever the examples change, except for faces
 * the parent decided ([FaceState.MANUAL]).
 */
class FamilyFaces(
    private val dao: ChildrenDao,
    private val reader: () -> PhotoFaceReader?,
    /**
     * Whether a photo that could not be read is definitely gone from the
     * gallery (only a "not found" counts, as in 보관함's missing-photo card).
     */
    private val isGone: suspend (Uri) -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis
) {
    /**
     * One change at a time: matching reads faces, thinks, then writes, and a name
     * the parent gives in between must not be overwritten by the older result.
     */
    private val lock = Mutex()

    /** Faces that look like the same person and nobody has named yet, newest first. */
    class Group(val faces: List<FaceInPhoto>) {
        val faceIds: List<Long> get() = faces.map { it.face.id }
        val photoCount: Int get() = faces.map { it.face.photoId }.distinct().size
    }

    /**
     * Look at [photos] face-ID has not seen with the current model, store their
     * faces and match everything again. Returns how many photos were looked at.
     * Throws [FaceIdUnavailableException] when the model or runtime is missing.
     *
     * A photo that cannot be read is tried again next time (its permission may
     * come back), unless its file is gone: that one is marked as looked at with
     * no faces, so it is not opened again at every start. Matching runs again
     * only when some photo's faces were stored.
     */
    suspend fun identify(photos: List<BabyPhoto>, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int {
        val pending = photos.filter { it.faceIdVersion < VERSION }.distinctBy { it.id }
        if (pending.isEmpty()) return 0
        val faceReader = reader() ?: throw FaceIdUnavailableException("face-ID model is not downloaded")
        var done = 0
        var stored = 0
        onProgress(0, pending.size)
        for (photo in pending) {
            val uri = Uri.parse(photo.uriString)
            // Reading a photo is slow and needs no lock; only storing what was found does.
            val read = try {
                faceReader.read(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FaceIdUnavailableException) {
                throw e
            } catch (e: Exception) {
                // One locked or broken photo must not stop the rest; it is tried again next time.
                Log.w(TAG, "could not read faces in photo ${photo.id}", e)
                null
            }
            val samples = read ?: if (isGone(uri)) {
                Log.i(TAG, "photo ${photo.id} is gone from the gallery; not looking at it again")
                emptyList()
            } else {
                null
            }
            if (samples != null) lock.withLock {
                dao.replaceFaces(
                    photoId = photo.id,
                    faces = samples.map {
                        PhotoFaceEntity(
                            photoId = photo.id,
                            boxLeft = it.left,
                            boxTop = it.top,
                            boxRight = it.right,
                            boxBottom = it.bottom,
                            embedding = FaceVectors.toBytes(it.embedding),
                            modelVersion = VERSION
                        )
                    },
                    version = VERSION
                )
                stored++
            }
            done++
            onProgress(done, pending.size)
        }
        if (stored > 0) rematch()
        return done
    }

    /** Match every face the parent has not decided against the current examples. */
    suspend fun rematch() = lock.withLock { rematchLocked() }

    private suspend fun rematchLocked() {
        val references = references()
        val faces = dao.getUndecidedFaces(VERSION)
        if (faces.isEmpty()) return
        val manualByPhoto = dao.getManualFaces(VERSION).groupBy { it.photoId }
        val updates = withContext(Dispatchers.Default) {
            faces.groupBy { it.photoId }.flatMap { (photoId, photoFaces) ->
                // A child the parent already put in this photo is not matched again in it.
                val taken = manualByPhoto[photoId].orEmpty().mapNotNull { it.childId }.toSet()
                val refs = references.filterKeys { it !in taken }
                val usable = photoFaces.mapNotNull { face -> FaceVectors.fromBytes(face.embedding)?.let { face to it } }
                val matches = FaceMatcher.assignPhoto(usable.map { it.second }, refs)
                usable.mapIndexedNotNull { i, (face, _) ->
                    val match = matches[i]
                    val (childId, state) = when {
                        match == null -> null to FaceState.UNKNOWN
                        match.person == FaceMatcher.NOT_CHILD -> null to FaceState.AUTO
                        else -> match.person to FaceState.AUTO
                    }
                    if (childId == face.childId && state == face.state) null else Triple(face.id, childId, state)
                }
            }
        }
        updates.groupBy({ it.second to it.third }, { it.first }).forEach { (owner, ids) ->
            ids.chunked(MAX_SQL_ARGS).forEach { dao.setUndecidedFaces(it, owner.first, owner.second) }
        }
    }

    /** Unknown faces grouped by likeness; groups of fewer than [minFaces] faces are left out. */
    suspend fun unknownGroups(minFaces: Int = 2): List<Group> {
        val unknown = dao.getUnknownFaces(VERSION, FaceMatcher.MAX_CLUSTER_FACES)
        val usable = unknown.mapNotNull { f -> FaceVectors.fromBytes(f.face.embedding)?.let { f to it } }
        val clusters = withContext(Dispatchers.Default) { FaceMatcher.cluster(usable.map { it.second }) }
        return clusters.filter { it.size >= minFaces }.map { group -> Group(group.map { usable[it].first }) }
    }

    /**
     * The parent says [faceIds] are [childId] (null = none of the children). They
     * become examples of that person, and everything else is matched again.
     */
    suspend fun name(faceIds: List<Long>, childId: Long?) = lock.withLock {
        if (faceIds.isEmpty()) return@withLock
        val stamp = now()
        val faces = faceIds.chunked(MAX_SQL_ARGS).flatMap { ids ->
            dao.setFaces(ids, childId, FaceState.MANUAL)
            dao.deleteReferencesFrom(ids)
            dao.getFaces(ids)
        }
        dao.insertReferences(
            faces.map {
                FaceReferenceEntity(
                    childId = childId,
                    embedding = it.embedding,
                    sourceFaceId = it.id,
                    createdAtMillis = stamp,
                    modelVersion = it.modelVersion
                )
            }
        )
        if (childId != null) dao.trimReferencesOf(childId, REFERENCES_PER_PERSON)
        else dao.trimNotChildReferences(REFERENCES_PER_PERSON)
        rematchLocked()
    }

    suspend fun facesIn(photoId: Int): List<FaceInPhoto> = dao.getFacesInPhoto(photoId)

    /** A face to show for [childId]: one the parent named if there is one. */
    suspend fun faceOf(childId: Long): FaceInPhoto? = dao.getLatestFaceOf(childId)

    suspend fun keptPhotosToLookAt(): List<BabyPhoto> = dao.getKeptPhotosWithoutFaces(VERSION)

    suspend fun deleteAll() = lock.withLock { dao.deleteAllFaceData() }

    private suspend fun references(): Map<Long, List<FloatArray>> {
        dao.deleteOtherVersionReferences(VERSION)
        return dao.getReferences(VERSION)
            .mapNotNull { ref -> FaceVectors.fromBytes(ref.embedding)?.let { (ref.childId ?: FaceMatcher.NOT_CHILD) to it } }
            .groupBy({ it.first }, { it.second })
    }

    companion object {
        private const val TAG = "FamilyFaces"
        const val VERSION = FaceIdModelStore.MODEL_VERSION

        /** Newest examples kept per child (and for "not a child"), so they follow the children as they grow. */
        const val REFERENCES_PER_PERSON = 40

        /** Old SQLite (Android 11 and below) allows 999 bound values per statement. */
        private const val MAX_SQL_ARGS = 500
    }
}
