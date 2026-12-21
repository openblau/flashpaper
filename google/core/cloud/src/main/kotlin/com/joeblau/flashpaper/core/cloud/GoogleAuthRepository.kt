package com.joeblau.flashpaper.core.cloud

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.ProfileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.math.roundToLong

/**
 * Google Sign-In + Firebase Auth + DataStore session persistence implementation of [AuthRepository].
 *
 * Works seamlessly both when Firebase / Google Cloud (`google-services.json`) is configured
 * AND in local/demo/emulator/JVM mode when Firebase is absent.
 */
class GoogleAuthRepository(
    private val dataStore: DataStore<Preferences>,
    private val context: Context? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    private val httpClientProvider: (() -> OkHttpClient)? = null,
    private val firebaseIdentityBackend: FirebaseIdentityBackend? = null,
) : AuthRepository {

    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        context = context.applicationContext,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        scope = scope,
    )

    private val _authState = MutableStateFlow<AuthState>(AuthState.Loading)
    override val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _isSigningOut = MutableStateFlow(false)
    override val isSigningOut: StateFlow<Boolean> = _isSigningOut.asStateFlow()

    private val stateMutex = Mutex()
    private val identityChangeListeners = java.util.concurrent.CopyOnWriteArrayList<suspend (String?) -> Unit>()

    @Volatile
    private var suggestedNameCache: String? = null

    @Volatile
    private var demoSessionFlag: Boolean = false

    @Volatile
    internal var accountDeletionHandler: (suspend () -> Result<Unit>)? = null

    @Volatile
    internal var accountIdentityChangeHandler: (suspend (outgoingUid: String) -> Unit)? = null

    /**
     * Around-transition serialization hook (wired by [FlashpaperCloudContainer] to hold
     * `pushIdentityMutex` across the entire identity retirement, Firebase sign-out, and
     * `_authState` publication so concurrent FCM registrations can never write under an outgoing UID).
     */
    @Volatile
    internal var identityTransitionRunner: (suspend (suspend () -> Unit) -> Unit)? = null

    private suspend fun <T> withIdentityTransitionLocked(block: suspend () -> T): T {
        val runner = identityTransitionRunner ?: return block()
        var result: Any? = null
        runner {
            result = block()
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Registers a suspending cleanup hook invoked on sign-out, account switch, or external sign-out. */
    fun addIdentityChangeListener(listener: suspend (outgoingUid: String?) -> Unit): () -> Unit {
        identityChangeListeners += listener
        return { identityChangeListeners -= listener }
    }

    private suspend fun retirePreviousIdentity(outgoingUid: String? = currentUidOrNull()) {
        withContext(NonCancellable) {
            val targetUid = outgoingUid?.takeIf { it.isNotBlank() } ?: currentUidOrNull()
            if (!targetUid.isNullOrBlank()) {
                runCatching { accountIdentityChangeHandler?.invoke(targetUid) }
            }
            for (listener in identityChangeListeners) {
                runCatching { listener(targetUid) }
            }
        }
    }

    private val firebase: FirebaseIdentityBackend
        get() = firebaseIdentityBackend ?: FirebaseSdkIdentityBackend

    private var removeFirebaseIdentityListener: (() -> Unit)? = null

    init {
        scope.launch {
            restorePersistedSessionIfLoading()
        }
        if (isFirebaseAvailable) {
            removeFirebaseIdentityListener = firebase.addIdentityListener {
                scope.launch {
                    reconcileFirebaseIdentity()
                }
            }
        }
    }

    val driveAccess: DriveAccess by lazy {
        DriveAccess(requireNotNull(context), httpClientProvider = httpClientProvider)
    }

    internal val driveAccessOrNull: DriveAccess?
        get() = if (context != null) driveAccess else null

    @Volatile
    internal var driveOverride: PersonalDrive? = null
    internal val drive: PersonalDrive get() = driveOverride ?: driveAccess.files

    val isFirebaseAvailable: Boolean
        get() = firebaseIdentityBackend != null || FirebaseRuntime.isConfigured(context)

    fun isDemoSession(): Boolean = demoSessionFlag || !isFirebaseAvailable

    fun currentUserOrNull(): FlashUser? = (_authState.value as? AuthState.SignedIn)?.user

    fun currentUidOrNull(): String? = currentUserOrNull()?.uid

    /** Follows external Firebase sign-outs and user switches so the app never acts for a stale account. */
    private suspend fun reconcileFirebaseIdentity() {
        val current = _authState.value as? AuthState.SignedIn ?: return
        if (demoSessionFlag) return
        val firebaseUid = firebase.currentIdentity()?.uid
        if (firebaseUid == null) {
            stateMutex.withLock {
                // Re-read under the lock: a sign-in that finished meanwhile must not be cleared.
                val signedIn = _authState.value as? AuthState.SignedIn
                if (signedIn != null && !demoSessionFlag &&
                    firebase.currentIdentity() == null
                ) {
                    withIdentityTransitionLocked {
                        retirePreviousIdentity(signedIn.user.uid)
                        clearLocalSessionLocked()
                    }
                }
            }
        } else if (firebaseUid != current.user.uid) {
            refreshSession()
        }
    }

    internal fun close() {
        removeFirebaseIdentityListener?.invoke()
        removeFirebaseIdentityListener = null
    }

    /** Merges fields into the signed-in user's `users/{uid}` profile record. */
    internal suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) {
        firebase.mergeUserProfile(uid, fields)
    }

    /**
     * Suspends until the initial persisted DataStore session restoration completes so cold-start
     * FCM push wakeups never fail with [CloudSyncError.AccountUnavailable] while [authState] is
     * still [AuthState.Loading].
     */
    suspend fun awaitSessionRestored(): AuthState {
        val current = _authState.value
        return if (current is AuthState.Loading) restorePersistedSessionIfLoading() else current
    }

    /**
     * Private local name suggestion derived from Google ID credential metadata.
     * Mirrors Apple's `suggestedProfileName(for:)` — never published to Firestore until
     * the user confirms their display name in Profile Setup.
     */
    fun suggestedProfileName(): String? = ProfileName.usable(suggestedNameCache)

    /**
     * Interactive Google Sign-In flow via Android Credential Manager (`GetGoogleIdOption`),
     * delegating the returned ID token to [signInWithGoogle].
     */
    suspend fun signInWithCredentialManager(
        activityContext: Context,
        serverClientId: String,
        filterByAuthorizedAccounts: Boolean = false,
        autoSelectEnabled: Boolean = false,
    ): Result<FlashUser> {
        val trimmedClientId = serverClientId.trim()
        if (trimmedClientId.isEmpty()) {
            return Result.failure(
                CloudSyncError.ValidationError("Google Sign-In server client ID is not configured."),
            )
        }
        return runCatching {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
                .setServerClientId(trimmedClientId)
                .setAutoSelectEnabled(autoSelectEnabled)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val credentialManager = CredentialManager.create(activityContext)
            val response = credentialManager.getCredential(
                context = activityContext,
                request = request,
            )

            val credential = response.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                throw CloudSyncError.AccountUnavailable("Unsupported sign-in credential type.")
            }

            val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
            signInWithGoogle(
                idToken = googleCredential.idToken,
                displayName = googleCredential.displayName,
                email = googleCredential.id,
                photoUrl = googleCredential.profilePictureUri?.toString(),
            ).getOrThrow()
        }
    }

    /**
     * Re-authenticates the currently signed-in Firebase user via Android Credential Manager
     * before sensitive actions such as permanent account deletion.
     */
    suspend fun reauthenticateWithCredentialManager(
        activityContext: Context,
        serverClientId: String,
    ): Result<Unit> {
        val trimmedClientId = serverClientId.trim()
        if (trimmedClientId.isEmpty()) {
            return Result.failure(
                CloudSyncError.ValidationError("Google Sign-In server client ID is not configured."),
            )
        }
        return runCatching {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(trimmedClientId)
                .setAutoSelectEnabled(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val credentialManager = CredentialManager.create(activityContext)
            val response = withReauthenticationCredentialFallback { filterByAuthorizedAccounts ->
                if (filterByAuthorizedAccounts) {
                    credentialManager.getCredential(context = activityContext, request = request)
                } else {
                    val fallbackOption = GetGoogleIdOption.Builder()
                        .setFilterByAuthorizedAccounts(false)
                        .setServerClientId(trimmedClientId)
                        .setAutoSelectEnabled(false)
                        .build()
                    credentialManager.getCredential(
                        context = activityContext,
                        request = GetCredentialRequest.Builder()
                            .addCredentialOption(fallbackOption)
                            .build(),
                    )
                }
            }

            val credential = response.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                throw CloudSyncError.AccountUnavailable("Unsupported sign-in credential type.")
            }

            val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
            reauthenticateWithGoogle(googleCredential.idToken).getOrThrow()
        }
    }

    /**
     * Re-authenticates the active Firebase user using a fresh Google ID token.
     */
    suspend fun reauthenticateWithGoogle(idToken: String): Result<Unit> = withContext(ioDispatcher) {
        if (idToken.isBlank()) {
            return@withContext Result.failure(
                CloudSyncError.AccountUnavailable("Sign in to your Google Account, then try again."),
            )
        }
        runCatching {
            if (!isFirebaseAvailable || demoSessionFlag) return@runCatching
            firebase.currentIdentity() ?: throw CloudSyncError.AccountUnavailable()
            firebase.reauthenticateWithGoogleIdToken(idToken)
        }
    }

    /**
     * Authenticates with Google ID token (Firebase Auth when configured, local persisted fallback
     * when `google-services.json` is absent) and provisions the user's profile record with a single
     * short retry backoff (`0..5s`) matching Apple's `CKContainer.signIn()`.
     */
    override suspend fun signInWithGoogle(
        idToken: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): Result<FlashUser> = withContext(ioDispatcher) {
        if (idToken.isBlank()) {
            return@withContext Result.failure(
                CloudSyncError.AccountUnavailable("Sign in to your Google Account, then try again."),
            )
        }
        stateMutex.withLock {
            withIdentityTransitionLocked {
                retirePreviousIdentity()
                runCatching {
                    try {
                        performGoogleSignInAttemptWithCleanup(idToken, displayName, email, photoUrl)
                    } catch (error: Throwable) {
                        val retrySeconds = (error as? CloudSyncError.NetworkError)
                            ?.retryAfterSeconds
                            ?.let(CloudSyncError::signInRetryDelaySeconds)
                        if (retrySeconds != null) {
                            delay((retrySeconds * 1000.0).roundToLong())
                            performGoogleSignInAttemptWithCleanup(idToken, displayName, email, photoUrl)
                        } else {
                            throw error
                        }
                    }
                }
            }
        }
    }

    override suspend fun hasCompletedProfileSetup(uid: String): Boolean = withContext(ioDispatcher) {
        safeReadPreferences()[profileSetupKey(uid)] ?: false
    }

    override suspend fun signInDemoOffline(displayName: String): Result<FlashUser> =
        withContext(ioDispatcher) {
            stateMutex.withLock {
                withIdentityTransitionLocked {
                    retirePreviousIdentity()
                    runCatching {
                        val now = clockMs()
                        val usableName = ProfileName.usable(displayName)
                        val resolvedName = usableName ?: ProfileName.PLACEHOLDER
                        val prefs = safeReadPreferences()
                        val existingUid = prefs[KEY_DEMO_UID]?.takeIf { it.isNotBlank() } ?: DEFAULT_DEMO_UID
                        val cachedUid = prefs[KEY_UID]
                        val existingAvatarPath = prefs[KEY_LOCAL_AVATAR_PATH].takeIf { cachedUid == existingUid }
                        val setupAlreadyDone = prefs[profileSetupKey(existingUid)] ?: false
                        val needsSetup = usableName == null && !setupAlreadyDone

                        val user = FlashUser(
                            uid = existingUid,
                            displayName = resolvedName,
                            email = prefs[KEY_EMAIL].takeIf { cachedUid == existingUid } ?: "demo@flashpaper.app",
                            avatarUrl = prefs[KEY_AVATAR_URL].takeIf { cachedUid == existingUid },
                            localAvatarPath = existingAvatarPath,
                            updatedAtEpochMs = now,
                        )

                        demoSessionFlag = true
                        persistSession(
                            user = user,
                            needsProfileSetup = needsSetup,
                            isDemo = true,
                            markSetupDone = !needsSetup,
                            recordsDemoUid = true,
                        )
                        suggestedNameCache = usableName
                        _authState.value = AuthState.SignedIn(user = user, needsProfileSetup = needsSetup)
                        user
                    }
                }
            }
        }

    override suspend fun refreshSession(): AuthState = withContext(ioDispatcher) {
        stateMutex.withLock {
            val prefs = safeReadPreferences()
            val cachedUid = prefs[KEY_UID]
            val isDemo = prefs[KEY_IS_DEMO] ?: false
            val staleLocalFallback = cachedUid != null &&
                isStaleLocalGoogleFallback(cachedUid, isDemo, firebaseAvailable = isFirebaseAvailable)

            if (isFirebaseAvailable && (!isDemo || staleLocalFallback)) {
                val firebaseUser = firebase.currentIdentity()
                if (firebaseUser == null) {
                    withIdentityTransitionLocked {
                        if (cachedUid != null || currentUidOrNull() != null) {
                            retirePreviousIdentity(currentUidOrNull() ?: cachedUid)
                        }
                        clearLocalSessionLocked()
                    }
                    return@withLock AuthState.SignedOut
                }

                if (!cachedUid.isNullOrBlank() && cachedUid != firebaseUser.uid) {
                    withIdentityTransitionLocked {
                        retirePreviousIdentity(currentUidOrNull() ?: cachedUid)
                        clearLocalSessionLocked()
                    }
                }
                val refreshed = runCatching {
                    provisionOrLoadFirestoreUser(
                        uid = firebaseUser.uid,
                        fallbackEmail = firebaseUser.email,
                        existingLocalAvatarPath = prefs[KEY_LOCAL_AVATAR_PATH]
                            .takeIf { cachedUid == firebaseUser.uid },
                    )
                }.getOrNull()
                if (refreshed != null) {
                    val (user, hasCloudName) = refreshed
                    val setupDone = hasCloudName || (prefs[profileSetupKey(user.uid)] ?: false)
                    val needsSetup = !setupDone || ProfileName.usable(user.displayName) == null
                    demoSessionFlag = false
                    persistSession(
                        user = user,
                        needsProfileSetup = needsSetup,
                        isDemo = false,
                        markSetupDone = !needsSetup,
                    )
                    val state = AuthState.SignedIn(user = user, needsProfileSetup = needsSetup)
                    _authState.value = state
                    return@withLock state
                }
                if (cachedUid != firebaseUser.uid) {
                    withIdentityTransitionLocked {
                        val outgoing = currentUidOrNull() ?: cachedUid
                        if (!outgoing.isNullOrBlank()) {
                            retirePreviousIdentity(outgoing)
                        }
                        clearLocalSessionLocked()
                    }
                    return@withLock AuthState.SignedOut
                }
            }

            restorePersistedSessionLocked()
        }
    }

    override suspend fun signOut() {
        withContext(ioDispatcher + NonCancellable) {
            stateMutex.withLock {
                _isSigningOut.value = true
                try {
                    // Revokes peer routes, clears Spotify tokens, and unregisters this device's
                    // FCM token while holding the push identity transition lock across Firebase
                    // sign-out and local session teardown so concurrent token registrations cannot
                    // recreate users/{oldUid}/devices/{deviceId}.
                    withIdentityTransitionLocked {
                        val outgoingUid = currentUidOrNull() ?: safeReadPreferences()[KEY_UID]
                        retirePreviousIdentity(outgoingUid)
                        if (isFirebaseAvailable) {
                            runCatching { firebase.signOut() }
                        }
                        if (isFirebaseAvailable && !demoSessionFlag && context != null) {
                            runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                                    CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
                                }
                            }
                        }
                        clearLocalSessionLocked()
                    }
                } finally {
                    _isSigningOut.value = false
                }
            }
        }
    }

    override suspend fun deleteAccount(): Result<Unit> {
        val handler = accountDeletionHandler
        return if (handler != null) {
            handler()
        } else {
            deleteAccountInternal(beforeAuthDelete = null, reauthenticate = null)
        }
    }

    /**
     * Permanently deletes the signed-in Flashpaper account:
     * 1. Ensures recent Firebase credentials when required before touching cloud data.
     * 2. Runs [beforeAuthDelete] while the Firebase auth token is still valid so Firestore & Drive
     *    records can be removed cleanly.
     * 3. Deletes the Firebase Authentication user (retrying once after [reauthenticate] if Firebase
     *    requires a fresh sign-in).
     * 4. Clears local session, per-account DataStore keys, and Credential Manager state.
     */
    internal suspend fun deleteAccountInternal(
        beforeAuthDelete: (suspend (uid: String, useFirebase: Boolean) -> Unit)? = null,
        reauthenticate: (suspend () -> Result<Unit>)? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        stateMutex.withLock {
            runCatching {
                val uid = currentUidOrNull()?.takeIf { it.isNotBlank() }
                    ?: throw CloudSyncError.AccountUnavailable()
                val useFirebase = isFirebaseAvailable && !demoSessionFlag

                if (useFirebase) {
                    val firebaseUser = firebase.currentIdentity()
                        ?: throw CloudSyncError.AccountUnavailable()
                    if (firebaseUser.uid != uid) {
                        throw CloudSyncError.AccountUnavailable("Signed-in account changed. Try again.")
                    }
                    val signInClock = firebase.authoritativeRecentSignInClock(clockMs())
                    val needsRecentAuthentication = shouldReauthenticateBeforeDeletion(signInClock)
                    if (needsRecentAuthentication) {
                        if (reauthenticate == null) {
                            throw CloudSyncError.AccountUnavailable(
                                "Sign out and sign back in with Google, then try deleting your account again.",
                            )
                        }
                        reauthenticate().getOrThrow()
                        if (firebase.currentIdentity()?.uid != firebaseUser.uid) {
                            throw CloudSyncError.AccountUnavailable("Signed-in account changed during reauthentication.")
                        }
                    }
                }

                beforeAuthDelete?.invoke(uid, useFirebase)

                withIdentityTransitionLocked {
                    if (useFirebase) {
                        if (firebase.currentIdentity() != null) {
                            try {
                                firebase.deleteCurrentUser()
                            } catch (error: FirebaseAuthRecentLoginRequiredException) {
                                if (reauthenticate != null) {
                                    reauthenticate().getOrThrow()
                                    if (firebase.currentIdentity()?.uid != uid) {
                                        throw CloudSyncError.AccountUnavailable("Signed-in account changed during reauthentication.")
                                    }
                                    firebase.deleteCurrentUser()
                                } else {
                                    throw CloudSyncError.AccountUnavailable(
                                        "Sign out and sign back in with Google, then try deleting your account again.",
                                    )
                                }
                            }
                        }
                    }

                    if (isFirebaseAvailable) {
                        runCatching { firebase.signOut() }
                    }
                    if (isFirebaseAvailable && !demoSessionFlag && context != null) {
                        runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                                CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
                            }
                        }
                    }
                    demoSessionFlag = false
                    suggestedNameCache = null
                    dataStore.edit { prefs ->
                        prefs.remove(KEY_UID)
                        prefs.remove(KEY_DISPLAY_NAME)
                        prefs.remove(KEY_EMAIL)
                        prefs.remove(KEY_AVATAR_URL)
                        prefs.remove(KEY_LOCAL_AVATAR_PATH)
                        prefs.remove(KEY_UPDATED_AT_MS)
                        prefs.remove(KEY_NEEDS_PROFILE_SETUP)
                        prefs.remove(KEY_IS_DEMO)
                        prefs.remove(profileSetupKey(uid))
                        prefs.remove(stringPreferencesKey(CloudGroupRepository.groupOrderKeyName(uid)))
                        prefs.remove(stringPreferencesKey("cached_groups.$uid"))
                        if (prefs[KEY_DEMO_UID] == uid) {
                            prefs.remove(KEY_DEMO_UID)
                        }
                    }
                    _authState.value = AuthState.SignedOut
                }
            }
        }
    }

    /**
     * Called by [CloudUserRepository] after an atomic profile update succeeds so [authState]
     * and persisted DataStore session stay 100% consistent. When [expectedPreviousUser] is
     * provided, performs a compare-and-swap inside [stateMutex] so stale background snapshots
     * cannot overwrite a newer profile commit.
     */
    suspend fun updateCachedUser(
        user: FlashUser,
        markProfileSetupComplete: Boolean = ProfileName.usable(user.displayName) != null,
        expectedPreviousUser: FlashUser? = null,
    ): Boolean = withContext(ioDispatcher) {
        stateMutex.withLock {
            val current = _authState.value as? AuthState.SignedIn ?: return@withLock false
            if (current.user.uid != user.uid) return@withLock false
            if (expectedPreviousUser != null && current.user != expectedPreviousUser) return@withLock false
            val nextNeedsSetup = !markProfileSetupComplete && current.needsProfileSetup
            persistSession(
                user = user,
                needsProfileSetup = nextNeedsSetup,
                isDemo = isDemoSession(),
                markSetupDone = markProfileSetupComplete,
            )
            _authState.value = AuthState.SignedIn(user = user, needsProfileSetup = nextNeedsSetup)
            true
        }
    }

    /**
     * Returns the current Firebase Auth ID token when signed into Firebase, or `null` offline.
     */
    suspend fun currentFirebaseIdToken(forceRefresh: Boolean = false): String? {
        if (!isFirebaseAvailable || demoSessionFlag) return null
        return runCatching {
            CloudPushBridge.withTokenRetrievalTimeout {
                FirebaseAuth.getInstance().currentUser?.getIdToken(forceRefresh)?.await()?.token
            }
        }.getOrNull()
    }

    private suspend fun performGoogleSignInAttemptWithCleanup(
        idToken: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): FlashUser = try {
        performGoogleSignInAttempt(idToken, displayName, email, photoUrl).also {
            suggestedNameCache = ProfileName.usable(displayName)
        }
    } catch (error: Throwable) {
        if (isFirebaseAvailable) {
            runCatching { firebase.signOut() }
        }
        clearLocalSessionLocked()
        throw error
    }

    private suspend fun performGoogleSignInAttempt(
        idToken: String,
        displayName: String?,
        email: String?,
        photoUrl: String?,
    ): FlashUser {
        val prefs = safeReadPreferences()
        if (isFirebaseAvailable) {
            val firebaseUser = firebase.signInWithGoogleIdToken(idToken)
            val (user, hasCloudName) = provisionOrLoadFirestoreUser(
                uid = firebaseUser.uid,
                fallbackEmail = firebaseUser.email ?: email,
                existingLocalAvatarPath = prefs[KEY_LOCAL_AVATAR_PATH]
                    .takeIf { prefs[KEY_UID] == firebaseUser.uid },
            )
            val setupAlreadyDone = hasCloudName || (prefs[profileSetupKey(user.uid)] ?: false)
            val needsSetup = !setupAlreadyDone || ProfileName.usable(user.displayName) == null
            demoSessionFlag = false
            persistSession(
                user = user,
                needsProfileSetup = needsSetup,
                isDemo = false,
                markSetupDone = !needsSetup,
            )
            _authState.value = AuthState.SignedIn(user = user, needsProfileSetup = needsSetup)
            return user
        }

        // Offline / unconfigured Firebase fallback so Google Sign-In callbacks still persist cleanly.
        val deterministicUid = buildLocalUid(email, idToken)
        val usableName = ProfileName.usable(displayName)
        val setupAlreadyDone = prefs[profileSetupKey(deterministicUid)] ?: false
        val needsSetup = !setupAlreadyDone && usableName == null
        val user = FlashUser(
            uid = deterministicUid,
            displayName = usableName ?: ProfileName.PLACEHOLDER,
            email = email,
            avatarUrl = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(photoUrl),
            localAvatarPath = prefs[KEY_LOCAL_AVATAR_PATH].takeIf { prefs[KEY_UID] == deterministicUid },
            updatedAtEpochMs = clockMs(),
        )
        demoSessionFlag = true
        persistSession(
            user = user,
            needsProfileSetup = needsSetup,
            isDemo = true,
            markSetupDone = !needsSetup,
        )
        _authState.value = AuthState.SignedIn(user = user, needsProfileSetup = needsSetup)
        return user
    }

    private suspend fun provisionOrLoadFirestoreUser(
        uid: String,
        fallbackEmail: String?,
        existingLocalAvatarPath: String?,
    ): Pair<FlashUser, Boolean> {
        val snapshot = firebase.fetchUserProfile(uid)
        val now = clockMs()

        if (snapshot != null) {
            val remoteName = ProfileName.usable(snapshot[CloudSchema.UserAliasKey.NAME.rawValue] as? String)
            val remoteAvatar = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(
                (snapshot[CloudSchema.UserAliasKey.AVATAR.rawValue] as? String)
                    ?: (snapshot["avatarUrl"] as? String),
            )
            val remoteEmail = fallbackEmail ?: snapshot["email"] as? String
            val updatedAt = (snapshot["updatedAtEpochMs"] as? Number)?.toLong() ?: now
            val user = FlashUser(
                uid = uid,
                displayName = remoteName ?: ProfileName.PLACEHOLDER,
                email = remoteEmail,
                avatarUrl = remoteAvatar,
                localAvatarPath = existingLocalAvatarPath,
                updatedAtEpochMs = updatedAt,
            )
            return user to (remoteName != null)
        }

        // New account: store placeholder name and omit Google photo URL until user confirms in Profile Setup.
        val newUser = FlashUser(
            uid = uid,
            displayName = ProfileName.PLACEHOLDER,
            email = fallbackEmail,
            avatarUrl = null,
            localAvatarPath = existingLocalAvatarPath,
            updatedAtEpochMs = now,
        )
        val payload = hashMapOf<String, Any?>(
            "uid" to uid,
            CloudSchema.UserAliasKey.NAME.rawValue to ProfileName.PLACEHOLDER,
            CloudSchema.UserAliasKey.CREATOR.rawValue to uid,
            "updatedAtEpochMs" to now,
        )
        firebase.mergeUserProfile(uid, payload)
        return newUser to false
    }

    private suspend fun clearLocalSessionLocked() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_UID)
            prefs.remove(KEY_DISPLAY_NAME)
            prefs.remove(KEY_EMAIL)
            prefs.remove(KEY_AVATAR_URL)
            prefs.remove(KEY_LOCAL_AVATAR_PATH)
            prefs.remove(KEY_UPDATED_AT_MS)
            prefs.remove(KEY_NEEDS_PROFILE_SETUP)
            prefs.remove(KEY_IS_DEMO)
        }
        demoSessionFlag = false
        suggestedNameCache = null
        _authState.value = AuthState.SignedOut
    }

    private suspend fun restorePersistedSessionIfLoading(): AuthState = stateMutex.withLock {
        if (_authState.value !is AuthState.Loading) {
            return@withLock _authState.value
        }
        restorePersistedSessionLocked()
    }

    private suspend fun restorePersistedSessionLocked(): AuthState {
        val prefs = safeReadPreferences()
        val uid = prefs[KEY_UID]
        if (uid.isNullOrBlank()) {
            _authState.value = AuthState.SignedOut
            return AuthState.SignedOut
        }
        val isDemo = prefs[KEY_IS_DEMO] ?: !isFirebaseAvailable
        if (isFirebaseAvailable && (!isDemo || isStaleLocalGoogleFallback(uid, isDemo, firebaseAvailable = true))) {
            val firebaseUid = firebase.currentIdentity()?.uid
            if (!shouldRestorePersistedIdentity(uid, firebaseUid, isDemo = isDemo, firebaseAvailable = true)) {
                withIdentityTransitionLocked {
                    retirePreviousIdentity(uid)
                    clearLocalSessionLocked()
                }
                return AuthState.SignedOut
            }
        }
        demoSessionFlag = isDemo
        val name = prefs[KEY_DISPLAY_NAME] ?: ProfileName.PLACEHOLDER
        val setupDone = prefs[profileSetupKey(uid)] ?: false
        val needsSetup = prefs[KEY_NEEDS_PROFILE_SETUP] ?: (!setupDone || ProfileName.usable(name) == null)
        val user = FlashUser(
            uid = uid,
            displayName = name,
            email = prefs[KEY_EMAIL],
            avatarUrl = prefs[KEY_AVATAR_URL],
            localAvatarPath = prefs[KEY_LOCAL_AVATAR_PATH],
            updatedAtEpochMs = prefs[KEY_UPDATED_AT_MS] ?: 0L,
        )
        val state = AuthState.SignedIn(user = user, needsProfileSetup = needsSetup)
        _authState.value = state
        return state
    }

    private suspend fun persistSession(
        user: FlashUser,
        needsProfileSetup: Boolean,
        isDemo: Boolean,
        markSetupDone: Boolean,
        // Only the offline demo account owns the demo identity; the offline Google fallback must not.
        recordsDemoUid: Boolean = false,
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_UID] = user.uid
            prefs[KEY_DISPLAY_NAME] = user.displayName
            prefs[KEY_UPDATED_AT_MS] = user.updatedAtEpochMs
            prefs[KEY_NEEDS_PROFILE_SETUP] = needsProfileSetup
            prefs[KEY_IS_DEMO] = isDemo
            if (recordsDemoUid) {
                prefs[KEY_DEMO_UID] = user.uid
            }
            val email = user.email
            if (email != null) {
                prefs[KEY_EMAIL] = email
            } else {
                prefs.remove(KEY_EMAIL)
            }
            val avatarUrl = user.avatarUrl
            if (avatarUrl != null) {
                prefs[KEY_AVATAR_URL] = avatarUrl
            } else {
                prefs.remove(KEY_AVATAR_URL)
            }
            val localAvatarPath = user.localAvatarPath
            if (localAvatarPath != null) {
                prefs[KEY_LOCAL_AVATAR_PATH] = localAvatarPath
            } else {
                prefs.remove(KEY_LOCAL_AVATAR_PATH)
            }
            if (markSetupDone) {
                prefs[profileSetupKey(user.uid)] = true
            }
        }
    }

    private suspend fun safeReadPreferences(): Preferences = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .first()

    companion object {
        const val DEFAULT_DEMO_UID: String = "demo-local-user"
        private const val LOCAL_FALLBACK_UID_PREFIX: String = "local-"
        private const val RECENT_LOGIN_WINDOW_MS: Long = 4L * 60L * 1000L

        /**
         * A Google Sign-In completed on a build missing `google-services.json` persists a `local-*`
         * fallback UID with `isDemo = true`. Once Firebase is configured, never stay trapped in that
         * offline fallback where cloud push and phone pairing silently fail.
         */
        internal fun isStaleLocalGoogleFallback(
            cachedUid: String,
            isDemo: Boolean,
            firebaseAvailable: Boolean,
        ): Boolean = firebaseAvailable && isDemo && cachedUid.startsWith(LOCAL_FALLBACK_UID_PREFIX)

        internal fun shouldRestorePersistedIdentity(
            cachedUid: String,
            firebaseUid: String?,
            isDemo: Boolean,
            firebaseAvailable: Boolean,
        ): Boolean {
            if (isStaleLocalGoogleFallback(cachedUid, isDemo, firebaseAvailable)) return false
            return isDemo || !firebaseAvailable || cachedUid == firebaseUid
        }

        /**
         * Compares Firebase's server-clock `auth_time` against server-clock `iat` from a forced-refresh
         * ID token. Fails closed (requiring fresh reauthentication) whenever either claim is missing,
         * inverted (`issuedAtMs < authTimeMs`), or older than [RECENT_LOGIN_WINDOW_MS].
         */
        internal fun shouldReauthenticateBeforeDeletion(clock: AuthoritativeSignInClock?): Boolean =
            clock == null || clock.issuedAtMs < clock.authTimeMs || clock.issuedAtMs - clock.authTimeMs > RECENT_LOGIN_WINDOW_MS

        internal fun shouldReauthenticateBeforeDeletion(lastSignInMs: Long?, nowMs: Long): Boolean =
            lastSignInMs == null || nowMs < lastSignInMs || nowMs - lastSignInMs > RECENT_LOGIN_WINDOW_MS

        /** Converts a Firebase ID token `auth_time` claim (epoch seconds) to epoch milliseconds. */
        internal fun authTimeClaimToEpochMs(claim: Any?): Long? {
            val authTime = (claim as? Number)?.toLong() ?: return null
            if (authTime <= 0L) return null
            return if (authTime < 100_000_000_000L) authTime * 1_000L else authTime
        }

        /**
         * Requests a reauthentication credential from previously authorized accounts first. Only a
         * credential failure (for example no saved credential) retries once with every account;
         * user and coroutine cancellation propagate without opening a second picker.
         */
        internal suspend fun <T> withReauthenticationCredentialFallback(
            fetch: suspend (filterByAuthorizedAccounts: Boolean) -> T,
        ): T = try {
            fetch(true)
        } catch (cancelled: GetCredentialCancellationException) {
            throw cancelled
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: GetCredentialException) {
            fetch(false)
        }

        private val KEY_UID = stringPreferencesKey("current_user_cloudkit_record_name")
        private val KEY_DISPLAY_NAME = stringPreferencesKey("current_user_name")
        private val KEY_EMAIL = stringPreferencesKey("current_user_email")
        private val KEY_AVATAR_URL = stringPreferencesKey("current_user_avatar_url")
        private val KEY_LOCAL_AVATAR_PATH = stringPreferencesKey("current_user_local_avatar_path")
        private val KEY_UPDATED_AT_MS = longPreferencesKey("current_user_updated_at_ms")
        private val KEY_NEEDS_PROFILE_SETUP = booleanPreferencesKey("current_user_needs_profile_setup")
        private val KEY_IS_DEMO = booleanPreferencesKey("current_user_is_demo")
        private val KEY_DEMO_UID = stringPreferencesKey("demo_local_user_uid")

        fun profileSetupKey(uid: String): Preferences.Key<Boolean> =
            booleanPreferencesKey("profile_setup.$uid")

        private fun buildLocalUid(email: String?, idToken: String): String {
            val seed = email?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: idToken
            val sanitized = seed.replace(Regex("[^a-z0-9._-]"), "_")
            return "local-${sanitized.take(40)}"
        }
    }
}

/** The Firebase user this device is signed in as. */
data class FirebaseIdentity(val uid: String, val email: String?)

/**
 * Server-clock `(auth_time, iat)` pair from a forced-refresh Firebase ID token so recent-login
 * checks never compare Firebase server timestamps against a skewed local device clock.
 */
data class AuthoritativeSignInClock(
    val authTimeMs: Long,
    val issuedAtMs: Long,
)

/**
 * Firebase Auth and the `users/{uid}` profile record used by [GoogleAuthRepository]. The default
 * implementation talks to the Firebase SDK; tests inject a fake to drive identity transitions.
 */
interface FirebaseIdentityBackend {
    fun currentIdentity(): FirebaseIdentity?
    suspend fun signInWithGoogleIdToken(idToken: String): FirebaseIdentity
    suspend fun reauthenticateWithGoogleIdToken(idToken: String)
    fun signOut()

    /**
     * The current ID token's server-clock `(auth_time, iat)` in epoch milliseconds, or `null`
     * when unavailable. Production [FirebaseSdkIdentityBackend] strictly reads both server claims
     * and ignores [fallbackNowMs]; legacy test fakes that only override [authoritativeRecentSignInMs]
     * pair that timestamp with the test's [fallbackNowMs].
     */
    suspend fun authoritativeRecentSignInClock(fallbackNowMs: Long = System.currentTimeMillis()): AuthoritativeSignInClock? =
        authoritativeRecentSignInMs()?.let { authTimeMs ->
            AuthoritativeSignInClock(authTimeMs = authTimeMs, issuedAtMs = fallbackNowMs)
        }

    /** Legacy single-claim hook kept for test compatibility. */
    suspend fun authoritativeRecentSignInMs(): Long? = null
    suspend fun deleteCurrentUser()

    /** Server copy of `users/{uid}`, or `null` when the record does not exist. */
    suspend fun fetchUserProfile(uid: String): Map<String, Any?>?
    suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>)

    /** Registers [onChange] for Firebase sign-in state changes and returns its removal. */
    fun addIdentityListener(onChange: () -> Unit): () -> Unit
}

internal object FirebaseSdkIdentityBackend : FirebaseIdentityBackend {
    private val auth: FirebaseAuth get() = FirebaseAuth.getInstance()

    private fun profile(uid: String) =
        FirebaseFirestore.getInstance().collection(CloudSchema.COLLECTION_USERS).document(uid)

    override fun currentIdentity(): FirebaseIdentity? =
        runCatching { auth.currentUser }.getOrNull()?.let { FirebaseIdentity(it.uid, it.email) }

    override suspend fun signInWithGoogleIdToken(idToken: String): FirebaseIdentity {
        val result = auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
        val user = result.user ?: throw CloudSyncError.MissingUserRecordId()
        return FirebaseIdentity(user.uid, user.email)
    }

    override suspend fun reauthenticateWithGoogleIdToken(idToken: String) {
        val user = auth.currentUser ?: throw CloudSyncError.AccountUnavailable()
        user.reauthenticate(GoogleAuthProvider.getCredential(idToken, null)).await()
    }

    override fun signOut() = auth.signOut()

    override suspend fun authoritativeRecentSignInClock(fallbackNowMs: Long): AuthoritativeSignInClock? {
        val result = CloudPushBridge.withTokenRetrievalTimeout {
            auth.currentUser?.getIdToken(true)?.await()
        } ?: return null
        val authTimeMs = GoogleAuthRepository.authTimeClaimToEpochMs(result.claims["auth_time"])
            ?: return null
        val issuedAtMs = GoogleAuthRepository.authTimeClaimToEpochMs(result.claims["iat"])
            ?: GoogleAuthRepository.authTimeClaimToEpochMs(result.issuedAtTimestamp)
            ?: return null
        return AuthoritativeSignInClock(authTimeMs = authTimeMs, issuedAtMs = issuedAtMs)
    }

    override suspend fun authoritativeRecentSignInMs(): Long? =
        authoritativeRecentSignInClock()?.authTimeMs

    override suspend fun deleteCurrentUser() {
        auth.currentUser?.delete()?.await()
    }

    override suspend fun fetchUserProfile(uid: String): Map<String, Any?>? {
        val snapshot = profile(uid).get(Source.SERVER).await()
        return if (snapshot.exists()) snapshot.data.orEmpty() else null
    }

    override suspend fun mergeUserProfile(uid: String, fields: Map<String, Any?>) {
        profile(uid).set(fields, SetOptions.merge()).await()
    }

    override fun addIdentityListener(onChange: () -> Unit): () -> Unit {
        val listener = FirebaseAuth.AuthStateListener { onChange() }
        auth.addAuthStateListener(listener)
        return { runCatching { auth.removeAuthStateListener(listener) } }
    }
}
