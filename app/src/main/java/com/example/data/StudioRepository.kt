package com.example.data

import com.example.core.OperationType
import com.example.core.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class StudioRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("Google hisobingiz bilan kiring.")
    }

    fun observeUserProfile(userId: String): Flow<UserProfile?> = flow {
        val path = "users/$userId"
        emitAll(
            db.collection("users").document(userId)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObject(
                        UserProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(toLog, OperationType.GET, path)
                    }
                    throw error
                },
        )
    }

    fun observeProjects(userId: String): Flow<List<VideoProject>> = flow {
        val path = "users/$userId/projects"
        emitAll(
            db.collection("users").document(userId).collection("projects")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        VideoProject::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    ).sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    suspend fun ensureUserProfile(
        displayName: String,
        email: String,
    ): Result<Unit> {
        var docPath = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            docPath = "users/$uid"
            val docRef = db.collection("users").document(uid)
            val snapshot = docRef.get().await()
            val safeName = displayName.trim().take(80).ifEmpty { "Creator" }
            val safeEmail = email.trim().take(120)

            if (!snapshot.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "displayName" to safeName,
                    "email" to safeEmail,
                    "credits" to STARTING_CREDITS,
                    "costPerVideo" to CREDIT_COST_PER_VIDEO,
                    "totalGenerated" to 0L,
                    "lastRefillAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                docRef.set(payload).await()
            } else {
                val existingName = snapshot.getString("displayName").orEmpty()
                val existingEmail = snapshot.getString("email").orEmpty()
                if (existingName != safeName || existingEmail != safeEmail) {
                    docRef.update(
                        mapOf(
                            "displayName" to safeName,
                            "email" to safeEmail,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    ).await()
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    /**
     * Resets credits back to 5000 if at least 2 hours have elapsed since the last refill
     * (enforced on the backend by Firestore security rules using request.time).
     */
    suspend fun refillCreditsIfDue(profile: UserProfile): Result<Boolean> {
        var docPath = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            if (profile.credits >= STARTING_CREDITS) {
                return Result.success(false)
            }
            val anchorMs = (profile.lastRefillAt ?: profile.createdAt)?.toDate()?.time
                ?: return Result.success(false)
            if (System.currentTimeMillis() - anchorMs < REFILL_INTERVAL_MS) {
                return Result.success(false)
            }
            docPath = "users/$uid"
            db.collection("users").document(uid)
                .update(
                    mapOf(
                        "credits" to STARTING_CREDITS,
                        "lastRefillAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                .await()
            Result.success(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    /**
     * Atomically saves a new VideoProject document and deducts exactly 5 credits from /users/{uid}.
     */
    suspend fun createProjectAndDeductCredits(
        currentProfile: UserProfile,
        mode: GenerationMode,
        userPrompt: String,
        plan: DirectorPlan,
        aspectRatio: AspectRatioOption,
        resolution: ResolutionOption,
        durationSeconds: Long,
        stylePreset: String,
        cameraPreset: String,
        audioEnabled: Boolean,
        sourceMediaName: String?,
    ): Result<VideoProject> {
        var docPath = "users/unauthenticated/projects"
        return try {
            val uid = requireUserId()
            check(currentProfile.credits >= CREDIT_COST_PER_VIDEO) {
                "Kredit yetarli emas. Kamida $CREDIT_COST_PER_VIDEO kredit kerak."
            }
            val userRef = db.collection("users").document(uid)
            val projectRef = userRef.collection("projects").document()
            docPath = projectRef.path

            val safeTitle = plan.title.trim().take(120).ifEmpty { "Veo loyiha" }
            val safeUserPrompt = userPrompt.trim().take(2000).ifEmpty { safeTitle }
            val safeEnhanced = plan.enhancedPrompt.trim().take(4000).ifEmpty { safeUserPrompt }
            val safeBeats = plan.shotBeats.map { it.trim().take(240) }.filter { it.isNotEmpty() }.take(6)

            val projectPayload = buildMap<String, Any> {
                put("userId", uid)
                put("title", safeTitle)
                put("mode", mode.wireName)
                put("userPrompt", safeUserPrompt)
                put("enhancedPrompt", safeEnhanced)
                put("uzbekSummary", plan.uzbekSummary.trim().take(1500))
                put("cameraDirection", plan.cameraDirection.trim().take(600))
                put("lightingAndMood", plan.lightingAndMood.trim().take(600))
                put("audioDesign", plan.audioDesign.trim().take(600))
                put("negativePrompt", plan.negativePrompt.trim().take(600))
                put("shotBeats", safeBeats)
                put("aspectRatio", aspectRatio.wireValue)
                put("resolution", resolution.wireValue)
                put("durationSeconds", durationSeconds.coerceIn(4L, 8L).let { if (it in listOf(4L, 6L, 8L)) it else 8L })
                put("stylePreset", stylePreset.trim().take(80))
                put("cameraPreset", cameraPreset.trim().take(80))
                put("audioEnabled", audioEnabled)
                if (!sourceMediaName.isNullOrBlank()) {
                    put("sourceMediaName", sourceMediaName.trim().take(180))
                }
                put("status", ProjectStatus.DIRECTOR_READY.wireName)
                put("creditCost", CREDIT_COST_PER_VIDEO)
                put("modelTarget", VEO_MODEL_TARGET)
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val nextCredits = (currentProfile.credits - CREDIT_COST_PER_VIDEO).coerceAtLeast(0L)
            val nextTotal = currentProfile.totalGenerated + 1L

            val batch = db.batch()
            batch.set(projectRef, projectPayload)
            batch.update(
                userRef,
                mapOf(
                    "credits" to nextCredits,
                    "totalGenerated" to nextTotal,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()

            val created = VideoProject(
                id = projectRef.id,
                userId = uid,
                title = safeTitle,
                mode = mode.wireName,
                userPrompt = safeUserPrompt,
                enhancedPrompt = safeEnhanced,
                uzbekSummary = plan.uzbekSummary.trim().take(1500),
                cameraDirection = plan.cameraDirection.trim().take(600),
                lightingAndMood = plan.lightingAndMood.trim().take(600),
                audioDesign = plan.audioDesign.trim().take(600),
                negativePrompt = plan.negativePrompt.trim().take(600),
                shotBeats = safeBeats,
                aspectRatio = aspectRatio.wireValue,
                resolution = resolution.wireValue,
                durationSeconds = durationSeconds,
                stylePreset = stylePreset,
                cameraPreset = cameraPreset,
                audioEnabled = audioEnabled,
                sourceMediaName = sourceMediaName?.trim()?.take(180),
                status = ProjectStatus.DIRECTOR_READY.wireName,
                creditCost = CREDIT_COST_PER_VIDEO,
                modelTarget = VEO_MODEL_TARGET,
            )
            Result.success(created)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateProjectStatus(projectId: String, status: ProjectStatus): Result<Unit> {
        var docPath = "users/unauthenticated/projects/$projectId"
        return try {
            val uid = requireUserId()
            require(projectId.isNotBlank()) { "Project ID bo'sh bo'lmasligi kerak." }
            docPath = "users/$uid/projects/$projectId"
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .update(
                    mapOf(
                        "status" to status.wireName,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteProject(projectId: String): Result<Unit> {
        var docPath = "users/unauthenticated/projects/$projectId"
        return try {
            val uid = requireUserId()
            require(projectId.isNotBlank()) { "Project ID bo'sh bo'lmasligi kerak." }
            docPath = "users/$uid/projects/$projectId"
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
