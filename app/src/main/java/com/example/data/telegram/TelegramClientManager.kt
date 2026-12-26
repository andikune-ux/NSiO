package com.example.data.telegram

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import com.example.data.security.TelegramApiCredentialStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Semaphore
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide TDLib bridge. TDLib owns its own persistent encrypted database in app-private storage.
 * No Telegram phone number, OTP, or 2FA password is persisted by NSiO.
 */
object TelegramClientManager {
    enum class AuthStage { NOT_CONFIGURED, INITIALIZING, WAITING_PHONE, WAITING_CODE, WAITING_PASSWORD, READY, ERROR }

    data class TelegramChat(val id: Long, val title: String, val kind: String, val unreadCount: Int, val photoFileId: Int = 0, val isArchived: Boolean = false, val photoPath: String = "")

    data class MessageMediaLookup(
        val media: TelegramMedia? = null,
        val confirmedUnavailable: Boolean = false,
        val failure: String? = null
    )

    data class TelegramMedia(
        val chatId: Long,
        val messageId: Long,
        val title: String,
        val fileId: Int,
        val isPhoto: Boolean,
        val mimeType: String,
        val caption: String = "",
        val createdAt: Long = 0L,
        val thumbnailFileId: Int = 0
    )

    data class State(
        val stage: AuthStage = AuthStage.NOT_CONFIGURED,
        val message: String = "Telegram belum dihubungkan.",
        val accountName: String = "",
        val chats: List<TelegramChat> = emptyList(),
        val media: List<TelegramMedia> = emptyList(),
        val isLoadingChats: Boolean = false,
        val isLoadingMedia: Boolean = false,
        val mediaChatId: Long? = null,
        val hasMoreMedia: Boolean = false,
        val isAuthenticating: Boolean = false
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()
    @Volatile private var client: Client? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var activeProfileId: String = ""
    @Volatile private var clientGeneration: Long = 0L
    private val playbackVerificationCache = TelegramPlaybackVerificationCache()
    @Volatile var onNewMediaMessage: ((Long) -> Unit)? = null
    // Never create a second TDLib client until the previous client acknowledges Close().
    @Volatile private var clientClosing: Boolean = false
    private val downloadCallbacks = ConcurrentHashMap<Int, CopyOnWriteArrayList<(String?) -> Unit>>()
    private val thumbnailDownloadsInFlight = ConcurrentHashMap.newKeySet<Int>()
    private val botInteractionChecksInFlight = ConcurrentHashMap.newKeySet<Long>()
    private val verifiedBotChats = ConcurrentHashMap.newKeySet<Long>()
    private val sourceChatMetadata = ConcurrentHashMap<Long, TelegramChat>()
    private val latestFileUpdates = ConcurrentHashMap<Int, TdApi.File>()
    // TDLib has one mutable local download window per file. Range reads and full downloads
    // share the same fair permit so their DownloadFile windows can never race.
    private val fileOperationPermits = Array(64) { Semaphore(1, true) }
    private val queuedFullDownloads = ConcurrentHashMap.newKeySet<Int>()
    private val activeDownloadPermits = ConcurrentHashMap<Int, Semaphore>()
    private val cacheCleanupLock = Any()
    private val activeDownloadCallbacks = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeMediaStreams = java.util.concurrent.atomic.AtomicInteger(0)
    private val pendingUnreferencedFileCleanup = ConcurrentHashMap.newKeySet<Int>()
    private val unreferencedFileCleanupRetries = ConcurrentHashMap<Int, Int>()
    @Volatile private var cacheCleanupInProgress = false
    private val initializationHandler = Handler(Looper.getMainLooper())
    @Volatile private var initializationTimeout: Runnable? = null
    @Volatile private var closeTimeout: Runnable? = null
    @Volatile private var closeRequestInFlight: Boolean = false
    @Volatile private var closeRequestToken: Long = 0L
    @Volatile private var pendingLifecycleCloseCallback: (() -> Unit)? = null
    @Volatile private var pendingAccountResetCallback: ((Boolean) -> Unit)? = null

    /**
     * TDLib may fail to emit its first authorization update on damaged runtime/session
     * state. Never leave the settings screen spinning forever in INITIALIZING.
     */
    @Synchronized
    private fun armInitializationTimeout(generation: Long, phase: String) {
        initializationTimeout?.let(initializationHandler::removeCallbacks)
        val timeout = Runnable {
            if (generation != clientGeneration || mutableState.value.stage != AuthStage.INITIALIZING) return@Runnable
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "Inisialisasi Telegram melewati batas waktu pada tahap $phase. Database sesi dan kunci tetap dipertahankan. NSiO sedang menutup koneksi TDLib dengan aman sebelum percobaan ulang."
            )
            closeClientForLifecycle(
                allowRecoveryOnFailure = true,
                onClosed = {
                    mutableState.value = mutableState.value.copy(
                        stage = AuthStage.ERROR,
                        message = "Inisialisasi Telegram melewati batas waktu pada tahap $phase. Koneksi TDLib lama sudah ditutup; ketuk Coba hubungkan kembali. Sesi tidak dihapus."
                    )
                }
            )
        }
        initializationTimeout = timeout
        initializationHandler.postDelayed(timeout, 30_000L)
    }

    /**
     * Close TDLib and wait for its Close() response before releasing the client reference.
     * TDLib holds an exclusive lock on td.binlog; starting another client before this
     * acknowledgement causes "file is already in use" and can strand initialization.
     */
    @Synchronized
    private fun closeClientForLifecycle(
        onClosed: (() -> Unit)? = null,
        allowRecoveryOnFailure: Boolean = true
    ) {
        val closingClient = client
        if (closingClient == null) {
            if (clientClosing) {
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    message = "TDLib masih menutup database. NSiO menunggu AuthorizationStateClosed."
                )
                return
            }
            onClosed?.invoke()
            return
        }

        if (!clientClosing) {
            clientClosing = true
            pendingLifecycleCloseCallback = onClosed
            clientGeneration++
        } else if (onClosed != null) {
            pendingLifecycleCloseCallback = onClosed
        }

        if (closeRequestInFlight) {
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.INITIALIZING,
                message = "TDLib sedang menutup database sesi. Menunggu konfirmasi penutupan…"
            )
            return
        }

        closeRequestInFlight = true
        val closeToken = ++closeRequestToken
        val closingGeneration = clientGeneration
        mutableState.value = mutableState.value.copy(
            stage = AuthStage.INITIALIZING,
            message = "Mengirim permintaan penutupan database TDLib…"
        )
        closeTimeout?.let(initializationHandler::removeCallbacks)
        val timeout = Runnable {
            synchronized(this) {
                if (closingGeneration != clientGeneration || closeToken != closeRequestToken || !clientClosing || client !== closingClient) return@synchronized
                closeRequestInFlight = false
                closeTimeout = null
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    message = "TDLib belum menyelesaikan penutupan database setelah 20 detik. Sesi lama tetap ditahan; tekan Coba hubungkan kembali untuk mengulangi permintaan penutupan dengan aman."
                )
            }
        }
        closeTimeout = timeout
        initializationHandler.postDelayed(timeout, 20_000L)

        try {
            closingClient.send(TdApi.Close()) { result ->
                synchronized(this) {
                    // AuthorizationStateClosed may arrive before the Close() result callback.
                    // Ignore stale acknowledgements so they cannot overwrite a newer client state.
                    if (closingGeneration != clientGeneration || closeToken != closeRequestToken || !clientClosing || client !== closingClient) return@synchronized
                    when (result) {
                        is TdApi.Ok -> {
                            if (closeRequestInFlight) {
                                mutableState.value = mutableState.value.copy(
                                    stage = AuthStage.INITIALIZING,
                                    message = "Permintaan diterima TDLib. Menunggu AuthorizationStateClosed agar database benar-benar dilepas…"
                                )
                            } else {
                                mutableState.value = mutableState.value.copy(
                                    stage = AuthStage.ERROR,
                                    message = "TDLib terlambat mengakui permintaan penutupan. NSiO tetap menahan sesi lama; tekan Coba hubungkan kembali jika belum tertutup."
                                )
                            }
                        }
                        is TdApi.Error -> {
                            closeRequestInFlight = false
                            closeTimeout?.let(initializationHandler::removeCallbacks)
                            closeTimeout = null
                            mutableState.value = mutableState.value.copy(
                                stage = AuthStage.ERROR,
                                message = if (allowRecoveryOnFailure) {
                                    "TDLib menolak permintaan penutupan database (${result.code}): ${result.message}. Sesi lama tetap aman; tekan Coba hubungkan kembali untuk mengulang penutupan."
                                } else {
                                    "TDLib belum mengonfirmasi penutupan database sesi. Database dan kunci dipertahankan; jangan hapus data aplikasi."
                                }
                            )
                        }
                        else -> {
                            closeRequestInFlight = false
                            closeTimeout?.let(initializationHandler::removeCallbacks)
                            closeTimeout = null
                            mutableState.value = mutableState.value.copy(
                                stage = AuthStage.ERROR,
                                message = "Respons penutupan TDLib tidak dikenal. Database lama tetap dikunci; tekan Coba hubungkan kembali untuk mengulang penutupan."
                            )
                        }
                    }
                }
            }
        } catch (error: Exception) {
            closeRequestInFlight = false
            closeTimeout?.let(initializationHandler::removeCallbacks)
            closeTimeout = null
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "Gagal mengirim permintaan penutupan TDLib: ${error.localizedMessage ?: error.javaClass.simpleName}. Database lama tetap dikunci; tekan Coba hubungkan kembali untuk mengulang penutupan."
            )
            if (!allowRecoveryOnFailure) {
                mutableState.value = mutableState.value.copy(
                    message = "TDLib gagal menutup database sesi. Database dan kunci tetap dipertahankan; jangan hapus data aplikasi."
                )
            }
        }
    }

    @Synchronized
    private fun clearInitializationTimeout() {
        initializationTimeout?.let(initializationHandler::removeCallbacks)
        initializationTimeout = null
    }

    /**
     * A lease covers the complete lifetime of a Telegram Media3 upstream.
     * Cache maintenance must not evict TDLib files while a stream is reading them.
     */
    fun beginMediaStream(): Boolean = synchronized(cacheCleanupLock) {
        if (cacheCleanupInProgress) false
        else {
            activeMediaStreams.incrementAndGet()
            true
        }
    }

    fun endMediaStream() {
        synchronized(cacheCleanupLock) {
            if (activeMediaStreams.get() > 0) activeMediaStreams.decrementAndGet()
        }
        retryPendingUnreferencedFileCleanup()
    }

    fun beginCacheCleanup(): Boolean = synchronized(cacheCleanupLock) {
        if (cacheCleanupInProgress || downloadCallbacks.isNotEmpty() ||
            activeDownloadCallbacks.get() > 0 || activeMediaStreams.get() > 0) {
            false
        } else {
            cacheCleanupInProgress = true
            true
        }
    }

    fun endCacheCleanup() {
        synchronized(cacheCleanupLock) { cacheCleanupInProgress = false }
        retryPendingUnreferencedFileCleanup()
    }

    private fun restorePendingUnreferencedFileCleanup(context: Context) {
        val stored = context.applicationContext
            .getSharedPreferences("telegram_cache_cleanup", Context.MODE_PRIVATE)
            .getStringSet("pending_file_ids", emptySet())
            .orEmpty()
        stored.mapNotNull { it.toIntOrNull()?.takeIf { id -> id > 0 } }
            .forEach(pendingUnreferencedFileCleanup::add)
    }

    private fun persistPendingUnreferencedFileCleanup() {
        val snapshot = pendingUnreferencedFileCleanup.map { it.toString() }.toSet()
        appContext?.getSharedPreferences("telegram_cache_cleanup", Context.MODE_PRIVATE)
            ?.edit()?.putStringSet("pending_file_ids", snapshot)?.commit()
    }

    private fun retryPendingUnreferencedFileCleanup() {
        val pending = synchronized(cacheCleanupLock) {
            if (cacheCleanupInProgress || downloadCallbacks.isNotEmpty() ||
                activeDownloadCallbacks.get() > 0 || activeMediaStreams.get() > 0
            ) emptySet() else pendingUnreferencedFileCleanup.toSet()
        }
        if (pending.isNotEmpty()) {
            deleteUnreferencedDownloadedFiles(pending) { _, _ -> }
        }
    }

    /** Telegram is an application-level integration, never owned by an NSiO profile. */
    private const val GLOBAL_OWNER_ID = "__nsio_app_global__"

    fun ownerProfileId(context: Context): String = GLOBAL_OWNER_ID

    fun isProfileOwner(context: Context, profileId: String): Boolean = profileId.isNotBlank()

    fun claimProfile(context: Context, profileId: String): Boolean = true

    @Synchronized
    fun selectProfile(context: Context, profileId: String) {
        // Profile switching must not close, replace, or rebind the app-global TDLib session.
        if (profileId.isBlank()) return
        activeProfileId = GLOBAL_OWNER_ID
        appContext = context.applicationContext
        // Start TDLib only after the user submits the staged login form.
    }

    @Synchronized
    fun releaseProfile(context: Context, profileId: String) {
        // Kept as a source-compatible legacy API. A profile cannot delete a global integration.
        mutableState.value = mutableState.value.copy(
            stage = AuthStage.ERROR,
            message = "Integrasi Telegram bersifat global. Gunakan tindakan Keluar Telegram untuk mengakhiri sesi."
        )
    }

    @Synchronized
    fun initialize(context: Context, profileId: String = GLOBAL_OWNER_ID) {
        val app = context.applicationContext
        appContext = app
        activeProfileId = GLOBAL_OWNER_ID
        restorePendingUnreferencedFileCleanup(app)
        if (clientClosing) {
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "TDLib masih menutup database sesi sebelumnya. Ketuk Coba hubungkan kembali untuk pemulihan aman; sesi tidak dihapus."
            )
            return
        }
        // TDLib database and credentials belong to the application, not the selected profile.
        restoreCatalog(app)
        if (clientClosing) {
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "TDLib masih menutup database sesi. NSiO menahan inisialisasi baru untuk mencegah konflik kunci database."
            )
            return
        }
        if (client != null) return
        val credentialStore = TelegramApiCredentialStore(app)
        val credentials = try {
            credentialStore.loadOrThrow()
        } catch (error: Exception) {
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = error.localizedMessage ?: "Kredensial Telegram tidak dapat dibuka. Data sesi tidak dihapus."
            )
            return
        }
        if (credentials == null) {
            mutableState.value = mutableState.value.copy(stage = AuthStage.NOT_CONFIGURED, message = "Masukkan API ID dan API Hash di Manajemen Sumber > Integrasi Telegram.")
            return
        }
        val apiId = credentials.apiId.toIntOrNull()
        if (apiId == null) {
            mutableState.value = mutableState.value.copy(stage = AuthStage.ERROR, message = "API ID Telegram tidak valid.")
            return
        }
        mutableState.value = mutableState.value.copy(stage = AuthStage.INITIALIZING, message = "Menginisialisasi koneksi Telegram…")
        val generation = clientGeneration
        armInitializationTimeout(generation, "menunggu respons awal TDLib")
        // The stable 256-bit database key is wrapped by Android Keystore.
        val databaseRoot = File(app.filesDir, "telegram/tdlib/database").apply { mkdirs() }
        val mediaCacheRoot = File(app.cacheDir, "telegram/tdlib/files").apply { mkdirs() }
        val hasExistingDatabase = databaseRoot.listFiles()?.any { it.isFile || it.isDirectory } == true
        val databaseKey = try {
            credentialStore.loadOrCreateDatabaseEncryptionKey(allowCreate = !hasExistingDatabase)
        } catch (error: Exception) {
            // Never replace an unreadable database key automatically: doing so would
            // make the existing encrypted TDLib session permanently inaccessible.
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "Kunci database Telegram tidak dapat dibuka: ${error.localizedMessage ?: error.javaClass.simpleName}. Data sesi tidak dihapus."
            )
            return
        }
        // TDLib sends AuthorizationStateWaitTdlibParameters after Client.create.
        pendingApiId = apiId
        pendingApiHash = credentials.apiHash
        pendingDatabaseDirectory = databaseRoot.absolutePath
        pendingFilesDirectory = mediaCacheRoot.absolutePath
        pendingDatabaseKey = databaseKey
        pendingHadExistingDatabase = hasExistingDatabase
        try {
            client = Client.create({ update ->
                val isFinalCloseUpdate = update is TdApi.UpdateAuthorizationState &&
                    update.authorizationState is TdApi.AuthorizationStateClosed
                if (generation == clientGeneration || (clientClosing && isFinalCloseUpdate)) handleUpdate(update)
            }, { error ->
                if (generation == clientGeneration) {
                    clearInitializationTimeout()
                    mutableState.value = mutableState.value.copy(
                        stage = AuthStage.ERROR,
                        message = error.message ?: "Kesalahan inisialisasi TDLib."
                    )
                }
            }, { error ->
                if (generation == clientGeneration) {
                    clearInitializationTimeout()
                    mutableState.value = mutableState.value.copy(
                        stage = AuthStage.ERROR,
                        message = error.message ?: "Kesalahan TDLib."
                    )
                }
            })
        } catch (error: Exception) {
            client = null
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                message = "TDLib gagal dimulai: ${error.localizedMessage ?: error.javaClass.simpleName}. Data sesi tidak dihapus."
            )
        }
    }

    /**
     * Retry a stalled/failed initialization without touching TDLib's database,
     * encryption key, saved API credentials, or source playlists.
     */
    @Synchronized
    fun retryInitialization(context: Context, profileId: String = GLOBAL_OWNER_ID) {
        val app = context.applicationContext
        activeProfileId = GLOBAL_OWNER_ID
        when (mutableState.value.stage) {
            AuthStage.READY, AuthStage.WAITING_PHONE, AuthStage.WAITING_CODE, AuthStage.WAITING_PASSWORD -> return
            else -> Unit
        }
        clearInitializationTimeout()
        appContext = app

        if (clientClosing) {
            if (client == null) {
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    message = "TDLib belum mengirim AuthorizationStateClosed. NSiO menahan database lama dan tidak membuka sesi kedua."
                )
                return
            }
            if (closeRequestInFlight) {
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    message = "Permintaan penutupan TDLib masih berjalan. Tunggu indikator selesai sebelum mencoba lagi."
                )
                return
            }
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.INITIALIZING,
                message = "Mengulangi permintaan penutupan database TDLib…"
            )
            closeClientForLifecycle(
                onClosed = { initialize(app, GLOBAL_OWNER_ID) },
                allowRecoveryOnFailure = true
            )
            return
        }

        if (client != null) {
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.INITIALIZING,
                message = "Menutup koneksi TDLib lama sebelum mencoba menghubungkan kembali…"
            )
            closeClientForLifecycle(
                allowRecoveryOnFailure = true,
                onClosed = {
                    activeProfileId = profileId
                    initialize(app, profileId)
                }
            )
            return
        }
        activeProfileId = profileId
        initialize(app, profileId)
    }

    private var pendingApiId: Int = 0
    private var pendingApiHash: String = ""
    private var pendingDatabaseDirectory: String = ""
    private var pendingFilesDirectory: String = ""
    private var pendingDatabaseKey: ByteArray = byteArrayOf()
    @Volatile private var pendingHadExistingDatabase: Boolean = false
    @Volatile private var pendingAccountResetNotice: String = ""

    private fun handleUpdate(update: TdApi.Object) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> handleAuthorizationState(update.authorizationState)
            is TdApi.UpdateNewChat -> upsertChat(update.chat)
            is TdApi.UpdateNewMessage -> {
                val message = update.message
                if (extractMedia(message.chatId, message) != null) onNewMediaMessage?.invoke(message.chatId)
            }
            is TdApi.UpdateMessageContent -> playbackVerificationCache.invalidate(update.chatId, update.messageId)
            is TdApi.UpdateChatTitle -> refreshChat(update.chatId)
            is TdApi.UpdateChatLastMessage -> {
                // Metadata refreshes may arrive before TDLib has populated dialog positions.
                refreshChat(update.chatId)
            }
            // Only a position update is allowed to confirm removal from both account dialog lists.
            is TdApi.UpdateChatPosition -> refreshChat(update.chatId, allowRemoval = true)
            is TdApi.UpdateFile -> {
                val file = update.file
                latestFileUpdates[file.id] = file
                val local = file.local
                if (local.isDownloadingCompleted && local.path.isNotBlank()) {
                    completeDownload(file.id, local.path)
                }
            }
        }
    }

    private fun handleAuthorizationState(auth: TdApi.AuthorizationState) {
        if (auth is TdApi.AuthorizationStateWaitTdlibParameters) {
            armInitializationTimeout(clientGeneration, "mengirim parameter dan kunci database TDLib")
        } else {
            clearInitializationTimeout()
        }
        mutableState.value = mutableState.value.copy(isAuthenticating = false)
        when (auth) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                val parameters = TdApi.SetTdlibParameters().apply {
                    useTestDc = false
                    databaseDirectory = pendingDatabaseDirectory
                    filesDirectory = pendingFilesDirectory
                    databaseEncryptionKey = pendingDatabaseKey
                    useFileDatabase = true
                    useChatInfoDatabase = true
                    // Message history is fetched from Telegram on demand instead of
                    // accumulating a persistent local copy in app-private data.
                    useMessageDatabase = false
                    useSecretChats = false
                    apiId = pendingApiId
                    apiHash = pendingApiHash
                    systemLanguageCode = "id"
                    deviceModel = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Android" }
                    systemVersion = Build.VERSION.RELEASE.orEmpty()
                    applicationVersion = "NSiO"
                }
                send(parameters)
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                val message = if (pendingHadExistingDatabase) {
                    "TDLib menemukan database sesi lama tetapi meminta login ulang. Database dan kunci tidak dihapus; kemungkinan sesi tidak terbaca atau sudah tidak berlaku. Perlu pemeriksaan log perangkat sebelum login ulang."
                } else {
                    "Belum ada sesi Telegram pada database ini. Masukkan nomor telepon dengan kode negara."
                }
                mutableState.value = mutableState.value.copy(stage = AuthStage.WAITING_PHONE, message = message)
            }
            is TdApi.AuthorizationStateWaitCode ->
                mutableState.value = mutableState.value.copy(stage = AuthStage.WAITING_CODE, message = "Masukkan kode verifikasi yang dikirim Telegram.")
            is TdApi.AuthorizationStateWaitPassword ->
                mutableState.value = mutableState.value.copy(stage = AuthStage.WAITING_PASSWORD, message = "Masukkan kata sandi verifikasi dua langkah Telegram.")
            is TdApi.AuthorizationStateReady -> {
                mutableState.value = mutableState.value.copy(stage = AuthStage.READY, message = "Telegram terhubung.")
                retryPendingUnreferencedFileCleanup()
                client?.send(TdApi.GetMe()) { result ->
                    if (result is TdApi.User) {
                        val displayName = listOf(result.firstName, result.lastName).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Akun Telegram" }
                        mutableState.value = mutableState.value.copy(accountName = displayName)
                    }
                }
                loadChats()
            }
            is TdApi.AuthorizationStateClosed -> {
                clearInitializationTimeout()
                closeTimeout?.let(initializationHandler::removeCallbacks)
                closeTimeout = null
                closeRequestToken++
                closeRequestInFlight = false
                val wasClosing = clientClosing
                val isAccountLogout = pendingAccountResetCallback != null
                chatsLoading = false
                // Stop accepting new downloads before draining operations owned by this
                // TDLib client. The persistent Telegram database/session is untouched.
                client = null
                clientClosing = false
                val hasCredentials = runCatching { appContext?.let { TelegramApiCredentialStore(it).load() } }.getOrNull() != null
                val pendingCloseCallback = pendingLifecycleCloseCallback.also { pendingLifecycleCloseCallback = null }
                val pendingResetCallback = pendingAccountResetCallback.also { pendingAccountResetCallback = null }
                mutableState.value = mutableState.value.copy(
                    isLoadingChats = false,
                    stage = when {
                        isAccountLogout -> AuthStage.INITIALIZING
                        hasCredentials -> AuthStage.ERROR
                        else -> AuthStage.NOT_CONFIGURED
                    },
                    message = when {
                        isAccountLogout -> "Logout sesi NSiO terkonfirmasi. Melanjutkan penghapusan seluruh data lokal Telegram…"
                        hasCredentials && wasClosing -> "Koneksi TDLib ditutup sebelum siap. Sesi dan kunci tetap dipertahankan; ketuk Coba hubungkan kembali."
                        hasCredentials -> "Sesi Telegram terputus. Sesi dan kunci tetap dipertahankan; ketuk Coba hubungkan kembali."
                        else -> "Sesi Telegram ditutup."
                    }
                )
                failOutstandingDownloadsAfterClientClosed()
                pendingCloseCallback?.invoke()
                pendingResetCallback?.invoke(true)
            }
            else -> mutableState.value = mutableState.value.copy(stage = AuthStage.INITIALIZING, message = auth.javaClass.simpleName)
        }
    }

    fun submitPhoneNumber(phone: String) {
        val normalized = phone.trim().replace(" ", "").replace("-", "")
        require(Regex("^\\+[1-9][0-9]{7,14}$").matches(normalized)) {
            "Gunakan format internasional, contoh +628123456789."
        }
        mutableState.value = mutableState.value.copy(isAuthenticating = true, message = "Mengirim nomor telepon ke Telegram…")
        send(TdApi.SetAuthenticationPhoneNumber(normalized, null))
    }

    fun submitCode(code: String) {
        val value = code.trim()
        require(value.length in 3..10 && value.all(Char::isDigit)) { "Kode verifikasi tidak valid." }
        mutableState.value = mutableState.value.copy(isAuthenticating = true, message = "Memverifikasi kode Telegram…")
        send(TdApi.CheckAuthenticationCode(value))
    }

    fun resendAuthenticationCode() {
        val activeClient = client ?: run {
            mutableState.value = mutableState.value.copy(stage = AuthStage.ERROR, message = "Koneksi Telegram belum tersedia untuk meminta kode ulang.")
            return
        }
        mutableState.value = mutableState.value.copy(isAuthenticating = true, message = "Meminta Telegram mengirim ulang kode verifikasi…")
        activeClient.send(TdApi.ResendAuthenticationCode()) { result ->
            mutableState.value = mutableState.value.copy(
                isAuthenticating = false,
                message = when (result) {
                    is TdApi.Ok -> "Permintaan kode ulang diterima Telegram. Periksa metode pengiriman yang ditampilkan Telegram."
                    is TdApi.Error -> "Telegram menolak pengiriman ulang kode (${result.code}): ${result.message}"
                    else -> "Telegram memberikan respons kode ulang yang tidak dikenal."
                }
            )
        }
    }

    fun submitPassword(password: String) {
        require(password.isNotBlank()) { "Kata sandi tidak boleh kosong." }
        mutableState.value = mutableState.value.copy(isAuthenticating = true, message = "Memverifikasi kata sandi dua langkah…")
        send(TdApi.CheckAuthenticationPassword(password))
    }

    @Volatile private var chatsLoading = false
    @Volatile private var mediaHistoryLoading = false
    @Volatile private var mediaHistoryChatId: Long? = null
    @Volatile private var mediaHistoryCursorMessageId = 0L
    @Volatile private var mediaHistoryExhausted = false
    @Volatile private var mediaHistoryRequestToken = 0L
    @Volatile private var mainDialogBatchesLoaded = 0
    @Volatile private var archiveDialogBatchesLoaded = 0
    @Volatile private var dialogListsExhausted = false

    /**
     * Load a bounded preview of dialogs from Main and Archive.
     * Three 100-dialog requests per list prevent a large account from triggering
     * unbounded catalog discovery. It never searches the public bot directory.
     */
    @Synchronized
    /**
     * Seed a bounded snapshot of already-loaded dialog IDs, then fetch their Chat objects.
     * TDLib updates remain authoritative; this snapshot makes existing persisted dialogs
     * visible immediately even when the initial update stream arrives late.
     */
    private fun seedLoadedChatList(chatList: TdApi.ChatList, limit: Int, onComplete: () -> Unit) {
        val activeClient = client ?: run { onComplete(); return }
        activeClient.send(TdApi.GetChats(chatList, limit.coerceIn(1, 1000))) { result ->
            if (result !is TdApi.Chats || result.chatIds.isEmpty()) { onComplete(); return@send }
            val ids = result.chatIds.distinct()
            val lock = Any()
            val completed = java.util.concurrent.atomic.AtomicBoolean(false)
            var cursor = 0
            var inFlight = 0
            fun pump() {
                val batch = synchronized(lock) {
                    buildList {
                        while (inFlight < 12 && cursor < ids.size) {
                            add(ids[cursor++])
                            inFlight++
                        }
                    }
                }
                if (batch.isEmpty()) {
                    val done = synchronized(lock) { cursor >= ids.size && inFlight == 0 }
                    if (done && completed.compareAndSet(false, true)) onComplete()
                } else {
                    batch.forEach { chatId ->
                        activeClient.send(TdApi.GetChat(chatId)) { chatResult ->
                            if (client === activeClient && chatResult is TdApi.Chat) upsertChat(chatResult)
                            synchronized(lock) { inFlight-- }
                            pump()
                        }
                    }
                }
            }
            pump()
        }
    }
    /**
     * Load every dialog available in TDLib Main and Archive lists.
     * LoadChats is paged by TDLib; 404 is the only exhaustion signal. No app-side
     * dialog-count cap is applied. TDLib update events populate all loaded chats.
     */
    @Synchronized
    fun loadChats() {
        val activeClient = client ?: return
        if (chatsLoading || mutableState.value.stage != AuthStage.READY) return
        chatsLoading = true
        dialogListsExhausted = false
        mainDialogBatchesLoaded = 0
        archiveDialogBatchesLoaded = 0
        mutableState.value = mutableState.value.copy(
            isLoadingChats = true,
            message = "Memuat seluruh grup, channel, dan bot dari dialog akun Telegram…"
        )
        val lists = listOf(TdApi.ChatListMain() to "utama", TdApi.ChatListArchive() to "arsip")

        fun finishWithSeed() {
            // GetChats accepts at most 1000 IDs. Further dialogs are collected from
            // TDLib's UpdateNewChat/UpdateChatPosition events while LoadChats runs.
            seedLoadedChatList(TdApi.ChatListMain(), 1000) {
                seedLoadedChatList(TdApi.ChatListArchive(), 1000) {
                    chatsLoading = false
                    dialogListsExhausted = true
                    mutableState.value = mutableState.value.copy(
                        isLoadingChats = false,
                        message = "Pemuatan dialog utama dan arsip selesai. " + mutableState.value.chats.size + " sumber ditemukan."
                    )
                }
            }
        }

        fun loadList(index: Int) {
            if (index >= lists.size) {
                finishWithSeed()
                return
            }
            val (chatList, label) = lists[index]
            mutableState.value = mutableState.value.copy(isLoadingChats = true, message = "Memuat seluruh dialog " + label + " Telegram…")
            fun loadNextBatch() {
                if (client !== activeClient) {
                    chatsLoading = false
                    mutableState.value = mutableState.value.copy(
                        isLoadingChats = false,
                        message = "Koneksi Telegram berubah saat memuat dialog. Hubungkan kembali untuk melanjutkan."
                    )
                    return
                }
                activeClient.send(TdApi.LoadChats(chatList, 100)) { result ->
                    when (result) {
                        is TdApi.Ok -> {
                            if (index == 0) mainDialogBatchesLoaded++ else archiveDialogBatchesLoaded++
                            val loaded = if (index == 0) mainDialogBatchesLoaded else archiveDialogBatchesLoaded
                            mutableState.value = mutableState.value.copy(
                                isLoadingChats = true,
                                message = "Dialog " + label + " dimuat: sekitar " + (loaded * 100) + ". Melanjutkan…"
                            )
                            loadNextBatch()
                        }
                        is TdApi.Error -> {
                            if (result.code == 404) loadList(index + 1)
                            else {
                                chatsLoading = false
                                mutableState.value = mutableState.value.copy(
                                    isLoadingChats = false,
                                    message = "Gagal memuat dialog " + label + " Telegram (" + result.code + "): " + result.message + ". Daftar yang sudah ditemukan tetap dipertahankan."
                                )
                            }
                        }
                        else -> {
                            chatsLoading = false
                            mutableState.value = mutableState.value.copy(
                                isLoadingChats = false,
                                message = "Respons tidak dikenal saat memuat dialog " + label + " Telegram."
                            )
                        }
                    }
                }
            }
            loadNextBatch()
        }
        loadList(0)
    }

    /** Re-run TDLib's exhaustion check; no artificial ten-batch ceiling. */
    @Synchronized
    fun loadMoreChats() {
        if (!dialogListsExhausted) loadChats()
    }

    private fun refreshChat(chatId: Long, allowRemoval: Boolean = false) {
        client?.send(TdApi.GetChat(chatId), { result ->
            if (result is TdApi.Chat) {
                val stillInAccountDialogs = result.positions.any { position ->
                    position.list is TdApi.ChatListMain || position.list is TdApi.ChatListArchive
                }
                if (stillInAccountDialogs) {
                    upsertChat(result)
                } else if (allowRemoval) {
                    // A missing position is authoritative only after a dialog-position update,
                    // never after title/last-message metadata refreshes.
                    removeChatFromCatalog(chatId)
                }
            }
        })
    }

    /** Fetch authoritative title/type/photo metadata for a configured source. */
    fun refreshSourceChat(chatId: Long, onFinished: (TelegramChat?) -> Unit) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onFinished(null)
            return
        }
        activeClient.send(TdApi.GetChat(chatId)) { result ->
            if (client !== activeClient || result !is TdApi.Chat) {
                onFinished(null)
                return@send
            }
            val chat = result
            val inAccountDialogs = chat.positions.any { position ->
                position.list is TdApi.ChatListMain || position.list is TdApi.ChatListArchive
            }
            if (inAccountDialogs) upsertChat(chat)

            fun finish(kind: String) {
                if (client !== activeClient) {
                    onFinished(null)
                    return
                }
                val metadata = TelegramChat(
                    id = chat.id,
                    title = chat.title,
                    kind = kind,
                    unreadCount = chat.unreadCount,
                    photoFileId = chat.photo?.small?.id ?: 0,
                    isArchived = chat.positions.any { it.list is TdApi.ChatListArchive },
                    photoPath = mutableState.value.chats.firstOrNull { it.id == chatId }?.photoPath.orEmpty()
                )
                sourceChatMetadata[chatId] = metadata
                onFinished(metadata)
            }

            when (val type = chat.type) {
                is TdApi.ChatTypeSupergroup -> finish(if (type.isChannel) "Channel" else "Grup")
                is TdApi.ChatTypeBasicGroup -> finish("Grup")
                is TdApi.ChatTypePrivate -> {
                    if (chatId in verifiedBotChats) {
                        finish("Bot")
                    } else {
                        activeClient.send(TdApi.GetUser(type.userId)) { userResult ->
                            if (client !== activeClient) {
                                onFinished(null)
                                return@send
                            }
                            val isBot = userResult is TdApi.User && userResult.type is TdApi.UserTypeBot
                            if (isBot) verifiedBotChats.add(chatId)
                            val previousKind = mutableState.value.chats.firstOrNull { it.id == chatId }?.kind
                            finish(if (isBot) "Bot" else previousKind ?: "Sumber")
                        }
                    }
                }
                else -> finish("Sumber")
            }
        }
    }

    private fun removeChatFromCatalog(chatId: Long) {
        val remaining = mutableState.value.chats.filterNot { it.id == chatId }
        if (remaining.size != mutableState.value.chats.size) {
            mutableState.value = mutableState.value.copy(chats = remaining)
            persistCatalog()
        }
    }

    /** Resolve public Telegram links through TDLib; never auto-join private invites. */
    fun resolveSourceLink(rawUrl: String, onResolved: (Long?, String) -> Unit) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onResolved(null, "Hubungkan akun Telegram terlebih dahulu melalui Manajemen Sumber > Integrasi Telegram.")
            return
        }
        val parsed = runCatching { com.example.data.model.TelegramSourceLinkPolicy.parse(rawUrl) }
            .getOrElse { onResolved(null, it.localizedMessage ?: "Link Telegram tidak valid."); return }
        val path = runCatching { java.net.URI(parsed.url).path.orEmpty().split('/').filter(String::isNotBlank) }.getOrDefault(emptyList())
        if (parsed.sourceType == "TELEGRAM_INVITE") {
            onResolved(null, "Ini link undangan private. Buka melalui Telegram resmi dan gabung secara manual dengan persetujuan Anda, lalu coba link kembali.")
            return
        }
        if (path.firstOrNull() == "c" && path.size >= 2) {
            val internalId = path.getOrNull(1)?.toLongOrNull()
            val chatId = internalId?.let { "-100$it".toLongOrNull() }
            if (chatId == null) { onResolved(null, "ID channel private pada link tidak valid."); return }
            activeClient.send(TdApi.GetChat(chatId), { result ->
                if (result is TdApi.Chat) {
                    upsertChat(result)
                    onResolved(result.id, "Sumber private ditemukan. Akun Anda memiliki akses. Pilih media secara manual setelah sumber tersimpan.")
                } else if (result is TdApi.Error) {
                    onResolved(null, "Channel private belum dapat diakses (${result.code}). Pastikan akun sudah bergabung dan memiliki izin melihat pesan.")
                } else onResolved(null, "Telegram tidak mengembalikan informasi channel tersebut.")
            })
            return
        }
        val username = path.firstOrNull()
        if (username.isNullOrBlank() || username.startsWith("+") || username.equals("joinchat", true)) {
            onResolved(null, "Link undangan private harus dibuka melalui Telegram resmi terlebih dahulu.")
            return
        }
        activeClient.send(TdApi.SearchPublicChat(username), { result ->
            if (result is TdApi.Chat) {
                upsertChat(result)
                onResolved(result.id, "Sumber Telegram ditemukan: ${result.title}. Pilih media secara manual setelah sumber tersimpan.")
            } else if (result is TdApi.Error) {
                onResolved(null, if (result.code == 400 || result.code == 404)
                    "Sumber tidak ditemukan atau tidak dapat diakses. Periksa link dan izin akun."
                else "Telegram gagal memeriksa sumber (${result.code}): ${result.message}")
            } else onResolved(null, "Telegram tidak dapat mengenali link tersebut.")
        })
    }

    private fun extractMedia(chatId: Long, message: TdApi.Message): TelegramMedia? {
        return when (val content = message.content) {
            is TdApi.MessageVideo -> content.video?.video?.let {
                TelegramMedia(chatId, message.id, content.video.fileName.orEmpty().ifBlank { "Video Telegram" }, it.id, false, telegramDocumentMimeType(content.video.mimeType, content.video.fileName).orEmpty(), content.caption?.text.orEmpty(), message.date * 1000L, content.video.thumbnail?.file?.id ?: 0)
            }
            is TdApi.MessageAnimation -> content.animation?.let { animation ->
                TelegramMedia(
                    chatId, message.id,
                    animation.fileName.orEmpty().ifBlank { "Animasi Telegram" },
                    animation.animation.id, false,
                    telegramDocumentMimeType(animation.mimeType, animation.fileName).orEmpty(),
                    content.caption?.text.orEmpty(), message.date * 1000L,
                    animation.thumbnail?.file?.id ?: 0
                )
            }
            is TdApi.MessageVideoNote -> content.videoNote?.let { note ->
                TelegramMedia(
                    chatId, message.id, "Video Telegram",
                    note.video.id, false, "video/mp4",
                    "", message.date * 1000L, note.thumbnail?.file?.id ?: 0
                )
            }
            is TdApi.MessagePhoto -> content.photo?.let { photo ->
                photo.sizes.maxByOrNull { it.width.toLong() * it.height }?.let { largest ->
                    val smallest = photo.sizes.minByOrNull { it.width.toLong() * it.height }
                    TelegramMedia(chatId, message.id, "Foto Telegram", largest.photo.id, true, "image/jpeg",
                        content.caption?.text.orEmpty(), message.date * 1000L, smallest?.photo?.id ?: 0)
                }
            }
            is TdApi.MessageDocument -> content.document?.let { document ->
                val mime = telegramDocumentMimeType(document.mimeType, document.fileName)
                if (mime != null) {
                    val isPhoto = mime.startsWith("image/")
                    TelegramMedia(
                        chatId, message.id,
                        document.fileName.orEmpty().ifBlank { if (isPhoto) "Foto Telegram" else "Video Telegram" },
                        document.document.id, isPhoto, mime, content.caption?.text.orEmpty(),
                        message.date * 1000L, document.thumbnail?.file?.id ?: 0
                    )
                } else null
            }
            else -> null
        }
    }

    /** Fetch one known media message on demand; does not scan chat history. */
    fun lookupMessageMedia(
        chatId: Long,
        messageId: Long,
        shouldDeliver: () -> Boolean = { true },
        onFinished: (MessageMediaLookup) -> Unit
    ) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            if (shouldDeliver()) onFinished(MessageMediaLookup(failure = "Sesi Telegram belum siap"))
            return
        }
        activeClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
            // A timed-out caller may no longer need this response. Ignore it before
            // extracting or persisting metadata to avoid stale background side effects.
            if (!shouldDeliver()) return@send
            if (client !== activeClient) {
                onFinished(MessageMediaLookup(failure = "Sesi Telegram berubah saat pemeriksaan"))
                return@send
            }
            when (result) {
                is TdApi.Message -> {
                    val media = extractMedia(chatId, result)
                    if (media == null) {
                        onFinished(MessageMediaLookup(confirmedUnavailable = true))
                    } else {
                        cacheDiscoveredMedia(chatId, listOf(media))
                        val normalized = cachedMediaCandidates(chatId)
                            .firstOrNull { it.messageId == messageId } ?: media
                        if (!normalized.isPhoto && normalized.fileId > 0 && client === activeClient) {
                            playbackVerificationCache.remember(
                                chatId, messageId, normalized.fileId, clientGeneration,
                                System.nanoTime() / 1_000_000L
                            )
                        }
                        onFinished(MessageMediaLookup(media = normalized))
                    }
                }
                is TdApi.Error -> {
                    if (result.code == 404) {
                        onFinished(MessageMediaLookup(confirmedUnavailable = true))
                    } else {
                        onFinished(MessageMediaLookup(failure = "TDLib ${result.code}: ${result.message}"))
                    }
                }
                else -> onFinished(MessageMediaLookup(failure = "Respons TDLib tidak dikenal"))
            }
        }
    }

    /**
     * Resolve the playable file from one exact Telegram message before Media3 opens it.
     * This is a bounded, single-message lookup; it never scans chat history or downloads
     * the media body. A changed file_id is returned to the caller for this playback.
     */
    fun resolvePlaybackFileIdBlocking(
        chatId: Long,
        messageId: Long,
        expectedFileId: Int,
        timeoutSeconds: Long = 25L
    ): Int {
        require(chatId != 0L && messageId > 0L && expectedFileId > 0) {
            "Identitas media Telegram tidak lengkap."
        }
        if (mutableState.value.stage != AuthStage.READY || client == null) {
            throw java.io.IOException("Sesi Telegram belum siap untuk memverifikasi pesan asal.")
        }
        playbackVerificationCache.resolve(chatId, messageId, clientGeneration, System.nanoTime() / 1_000_000L)
            ?.let { verifiedFileId ->
                if (verifiedFileId != expectedFileId) {
                    android.util.Log.i("NSiO.Telegram", "Reusing verified identity chat=$chatId message=$messageId; fileId $expectedFileId->$verifiedFileId")
                }
                return verifiedFileId
            }
        val delivered = java.util.concurrent.atomic.AtomicBoolean(true)
        val latch = CountDownLatch(1)
        val response = AtomicReference<MessageMediaLookup?>()
        refreshMediaMessage(
            chatId = chatId,
            messageId = messageId,
            shouldDeliver = { delivered.get() }
        ) { result ->
            if (delivered.get()) {
                response.set(result)
                latch.countDown()
            }
        }
        val completed = try {
            latch.await(timeoutSeconds, TimeUnit.SECONDS)
        } catch (interrupted: InterruptedException) {
            delivered.set(false)
            Thread.currentThread().interrupt()
            throw java.io.IOException("Verifikasi pesan Telegram dibatalkan.", interrupted)
        }
        if (!completed) {
            delivered.set(false)
            throw java.io.IOException("Verifikasi pesan Telegram melewati batas waktu ($timeoutSeconds detik).")
        }
        val lookup = response.get()
            ?: throw java.io.IOException("TDLib tidak mengembalikan hasil verifikasi pesan Telegram.")
        if (lookup.confirmedUnavailable) {
            throw java.io.IOException("Pesan Telegram asal tidak ditemukan atau sudah tidak berisi media.")
        }
        lookup.failure?.let { failure ->
            throw java.io.IOException("Gagal memverifikasi pesan Telegram: $failure")
        }
        val media = lookup.media
            ?: throw java.io.IOException("Media tidak ditemukan pada pesan Telegram asal.")
        if (media.chatId != chatId || media.messageId != messageId || media.fileId <= 0 || media.isPhoto) {
            throw java.io.IOException("Media yang dikembalikan TDLib tidak cocok dengan identitas video yang diminta.")
        }
        if (media.fileId != expectedFileId) {
            android.util.Log.i(
                "NSiO.Telegram",
                "Playback file identity refreshed for chat=$chatId message=$messageId; previousFileId=$expectedFileId newFileId=${media.fileId}"
            )
        }
        return media.fileId
    }

    /**
     * Playback recovery first primes the exact chat in TDLib's local database, then
     * requests only the known message. This is not a history scan.
     */
    fun refreshMediaMessage(
        chatId: Long,
        messageId: Long,
        shouldDeliver: () -> Boolean = { true },
        onFinished: (MessageMediaLookup) -> Unit
    ) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            if (shouldDeliver()) onFinished(MessageMediaLookup(failure = "Sesi Telegram belum siap (${mutableState.value.stage})."))
            return
        }
        activeClient.send(TdApi.GetChat(chatId)) { chatResult ->
            if (!shouldDeliver()) return@send
            if (client !== activeClient) {
                onFinished(MessageMediaLookup(failure = "Sesi Telegram berubah saat memuat chat asal."))
                return@send
            }
            if (chatResult !is TdApi.Chat) {
                val detail = (chatResult as? TdApi.Error)?.let { "TDLib ${it.code}: ${it.message}" }
                    ?: "TDLib tidak mengembalikan chat asal."
                onFinished(MessageMediaLookup(failure = detail))
                return@send
            }
            lookupMessageMedia(chatId, messageId, shouldDeliver, onFinished)
        }
    }

    fun removeUnavailableCandidate(context: Context, chatId: Long, messageId: Long): Boolean =
        removeUnavailableCandidates(context, chatId, setOf(messageId))

    fun removeUnavailableCandidates(context: Context, chatId: Long, messageIds: Set<Long>): Boolean {
        if (messageIds.isEmpty()) return true
        val app = context.applicationContext
        migrateLegacyCandidateCache(app, chatId)
        val removed = runCatching {
            TelegramMediaCatalogStore(app).use { it.remove(chatId, messageIds) }
        }.getOrDefault(false)
        if (mutableState.value.mediaChatId == chatId) {
            val remaining = loadCachedMediaCandidates(chatId)
            mutableState.value = mutableState.value.copy(media = remaining)
        }
        return removed
    }

    /** Persist only metadata for discovered photos/videos; never downloads video bodies. */
    fun cacheDiscoveredMedia(chatId: Long, mediaItems: List<TelegramMedia>) {
        if (mediaItems.isEmpty()) return
        val app = appContext ?: return
        migrateLegacyCandidateCache(app, chatId)
        val saved = runCatching {
            TelegramMediaCatalogStore(app).use {
                val sourceTitle = sourceChatMetadata[chatId]?.title
                    ?: mutableState.value.chats.firstOrNull { it.id == chatId }?.title
                    ?: "Telegram"
                it.upsert(chatId, mediaItems, sourceTitle)
            }
            true
        }.getOrDefault(false)
        if (!saved) {
            android.util.Log.w("NSiO.Telegram", "Unable to persist Telegram media metadata for chat $chatId")
            return
        }
        if (mutableState.value.mediaChatId == chatId) {
            mutableState.value = mutableState.value.copy(media = loadCachedMediaCandidates(chatId))
        }
    }

    fun cachedMediaCandidates(chatId: Long): List<TelegramMedia> =
        loadCachedMediaCandidates(chatId)

    fun cachedMediaFileIds(context: Context, chatId: Long): Set<Int> {
        val app = context.applicationContext
        migrateLegacyCandidateCache(app, chatId)
        return runCatching { TelegramMediaCatalogStore(app).use { it.fileIds(chatId) } }.getOrDefault(emptySet())
    }

    fun cachedMediaFileIdsOutside(context: Context, chatId: Long): Set<Int> =
        runCatching { TelegramMediaCatalogStore(context.applicationContext).use { it.fileIds(chatId, outsideChat = true) } }
            .getOrDefault(emptySet())

    /** Migrate the previous bounded SharedPreferences catalog once into SQLite. */
    private fun migrateLegacyCandidateCache(context: Context, chatId: Long) {
        val preferences = context.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
        val key = "candidates_$chatId"
        val legacy = preferences.getString(key, null) ?: return
        val parsedResult = runCatching {
            val array = JSONArray(legacy)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val messageId = item.optLong("messageId", 0L)
                    if (messageId <= 0L) continue
                    add(TelegramMedia(
                        chatId = chatId,
                        messageId = messageId,
                        title = item.optString("title"),
                        fileId = item.optInt("fileId"),
                        isPhoto = item.optBoolean("isPhoto"),
                        mimeType = item.optString("mimeType"),
                        caption = item.optString("caption"),
                        createdAt = item.optLong("createdAt"),
                        thumbnailFileId = item.optInt("thumbnailFileId")
                    ))
                }
            }
        }
        if (parsedResult.isFailure) {
            android.util.Log.w("NSiO.Telegram", "Legacy Telegram media metadata is unreadable for chat $chatId; keeping the original data", parsedResult.exceptionOrNull())
            return
        }
        val parsed = parsedResult.getOrThrow()
        val migrated = runCatching {
            TelegramMediaCatalogStore(context).use {
                val sourceTitle = sourceChatMetadata[chatId]?.title
                    ?: mutableState.value.chats.firstOrNull { it.id == chatId }?.title
                    ?: "Telegram"
                it.upsert(chatId, parsed, sourceTitle)
            }
            true
        }.getOrDefault(false)
        if (migrated) preferences.edit().remove(key).commit()
    }

    /** Restore the unbounded metadata catalog for the explicit media picker only. */
    private fun loadCachedMediaCandidates(chatId: Long): List<TelegramMedia> {
        val app = appContext ?: return emptyList()
        migrateLegacyCandidateCache(app, chatId)
        return runCatching { TelegramMediaCatalogStore(app).use { it.list(chatId) } }
            .getOrDefault(emptyList())
    }

    fun clearCachedMediaCandidates(context: Context, chatId: Long): Boolean {
        val app = context.applicationContext
        val catalogCleared = runCatching {
            TelegramMediaCatalogStore(app).use { it.clear(chatId) }
        }.getOrDefault(false)
        val preferencesCleared = app.getSharedPreferences("telegram_media_state", Context.MODE_PRIVATE)
            .edit()
            .remove("candidates_$chatId")
            .remove("candidate_verify_cursor_$chatId")
            .remove("selected_verify_cursor_$chatId")
            .remove("last_seen_message_$chatId")
            .commit()
        if (mutableState.value.mediaChatId == chatId) {
            mediaHistoryRequestToken++
            mediaHistoryLoading = false
            mediaHistoryChatId = null
            mediaHistoryCursorMessageId = 0L
            mediaHistoryExhausted = false
            mutableState.value = mutableState.value.copy(
                media = emptyList(),
                mediaChatId = null,
                isLoadingMedia = false,
                hasMoreMedia = false
            )
        }
        return catalogCleared && preferencesCleared
    }

    /** Load the newest media in one configured chat for explicit user selection. */
    fun loadRecentMedia(chatId: Long) {
        mediaHistoryRequestToken++
        mediaHistoryLoading = false
        mediaHistoryChatId = chatId
        mediaHistoryCursorMessageId = 0L
        mediaHistoryExhausted = false
        mutableState.value = mutableState.value.copy(
            media = loadCachedMediaCandidates(chatId),
            mediaChatId = chatId,
            hasMoreMedia = true,
            isLoadingMedia = false,
            message = "Menyiapkan media Telegram…"
        )
        loadMoreChatMedia(chatId)
    }

    /**
     * Loads exactly one page of chat history for the explicit media picker.
     * Reading GetChatHistory instead of SearchChatMessages avoids Telegram server-side
     * media indexing omitting valid group/channel video posts. Pagination is user-driven.
     */
    fun loadMoreChatMedia(chatId: Long) {
        val activeClient = client ?: return
        if (mutableState.value.stage != AuthStage.READY || mediaHistoryLoading || mediaHistoryExhausted) return
        if (mediaHistoryChatId != chatId) {
            loadRecentMedia(chatId)
            return
        }
        mediaHistoryLoading = true
        val requestToken = mediaHistoryRequestToken
        mutableState.value = mutableState.value.copy(
            isLoadingMedia = true,
            message = if (mediaHistoryCursorMessageId == 0L) "Memeriksa postingan terbaru…" else "Memeriksa postingan yang lebih lama…"
        )
        fun finish(message: String) {
            if (requestToken != mediaHistoryRequestToken) return
            mediaHistoryLoading = false
            mutableState.value = mutableState.value.copy(isLoadingMedia = false, hasMoreMedia = !mediaHistoryExhausted, message = message)
        }
        if (client !== activeClient) {
            finish("Koneksi Telegram berubah. Muat ulang media untuk melanjutkan.")
            return
        }
        val cursor = mediaHistoryCursorMessageId
        activeClient.send(TdApi.GetChatHistory(chatId, cursor, 0, 100, false)) { result ->
            if (requestToken != mediaHistoryRequestToken) return@send
            if (client !== activeClient || mutableState.value.stage != AuthStage.READY) {
                finish("Koneksi Telegram berubah. Muat ulang media untuk melanjutkan.")
                return@send
            }
            when (result) {
                is TdApi.Messages -> {
                    val returnedMessages = result.messages.toList()
                    val messages = if (cursor == 0L) returnedMessages else returnedMessages.filter { it.id < cursor }
                    if (messages.isEmpty()) {
                        mediaHistoryExhausted = true
                        finish(if (mutableState.value.media.isEmpty()) "Tidak ada foto atau video yang dapat diakses di sumber ini." else "Seluruh riwayat yang dapat diakses sudah diperiksa.")
                        return@send
                    }
                    val oldestId = messages.minOfOrNull { it.id } ?: 0L
                    if (oldestId <= 0L || (cursor != 0L && oldestId >= cursor)) {
                        mediaHistoryExhausted = true
                        finish("Riwayat Telegram tidak bergerak ke halaman yang lebih lama. Muat ulang untuk mencoba lagi.")
                        return@send
                    }
                    mediaHistoryCursorMessageId = oldestId
                    val newMedia = messages.mapNotNull { extractMedia(chatId, it) }
                    if (newMedia.isNotEmpty()) {
                        cacheDiscoveredMedia(chatId, newMedia)
                        val merged = mutableState.value.media.associateBy { it.messageId }.toMutableMap()
                        newMedia.forEach { media ->
                            val previous = merged[media.messageId]
                            merged[media.messageId] = if (previous != null && previous.title.isNotBlank() &&
                                previous.title !in setOf("Video Telegram", "Foto Telegram") && media.caption.isBlank()
                            ) media.copy(title = previous.title) else media
                        }
                        mutableState.value = mutableState.value.copy(media = merged.values.sortedByDescending { it.createdAt })
                        finish("Ditemukan ${mutableState.value.media.size} foto/video. Tekan Muat media lainnya untuk memeriksa halaman berikutnya.")
                    } else {
                        finish("Halaman ini tidak berisi foto/video. Tekan Muat media lainnya untuk memeriksa postingan berikutnya.")
                    }
                }
                is TdApi.Error -> finish("Gagal membaca riwayat Telegram: ${result.message}")
                else -> finish("Telegram memberikan respons riwayat yang tidak dikenal.")
            }
        }
    }
    /**
     * Reads the complete accessible chat history in pages. The callback receives media only;
     * text-only messages are ignored. TDLib may stop at the oldest message available to this account.
     */
    fun loadAllChatMedia(chatId: Long, onFinished: (List<TelegramMedia>, String?) -> Unit) {
        val collected = linkedMapOf<Long, TelegramMedia>()
        loadAllChatMedia(chatId, { page, acknowledge ->
            page.forEach { collected[it.messageId] = it }
            acknowledge()
        }) { failure ->
            onFinished(collected.values.sortedByDescending { it.createdAt }, failure)
        }
    }

    /**
     * Streams media one history page at a time. The caller acknowledges a page only after
     * persisting it, so large histories do not have to remain in memory before import starts.
     */
    /**
     * Incremental source refresh. The saved newest message ID is the overlap boundary:
     * only messages newer than that boundary are emitted. On the first refresh we
     * scan the complete accessible history on first import. The caller persists the returned
     * newest ID only after every emitted page is committed; later refreshes remain incremental.
     */
    /**
     * Incremental media-only refresh. Search is filtered by Telegram itself, and the
     * stored newest message ID is used as the overlap boundary. On first setup all accessible
     * media pages are scanned; later refreshes stop at the known boundary. A short page never
     * means total exhaustion.
     */
    fun loadNewChatMedia(
        chatId: Long,
        knownNewestMessageId: Long,
        onPage: (List<TelegramMedia>, oldestMessageId: Long, acknowledge: (failure: String?) -> Unit) -> Unit,
        onFinished: (failure: String?, newestMessageId: Long) -> Unit
    ) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onFinished("Telegram belum terhubung.", knownNewestMessageId)
            return
        }
        // Read the chat history itself instead of relying on SearchChatMessages' media
        // filter. TDLib search can omit channel/group posts and video documents depending
        // on their indexing/filter state. We still extract only supported media metadata.
        var cursorMessageId = 0L
        var newestMessageId = knownNewestMessageId
        var loadedMedia = 0L
        var completed = false

        fun finish(failure: String? = null) {
            if (completed) return
            completed = true
            onFinished(failure, newestMessageId)
        }

        fun loadPage() {
            if (completed) return
            if (client !== activeClient || mutableState.value.stage != AuthStage.READY) {
                finish("Koneksi Telegram terputus sebelum refresh selesai.")
                return
            }
            val cursor = cursorMessageId
            activeClient.send(
                TdApi.GetChatHistory(chatId, cursor, 0, 100, false)
            ) { result ->
                when (result) {
                    is TdApi.Messages -> {
                        val returnedMessages = result.messages.toList()
                        val messages = if (cursor == 0L) returnedMessages
                            else returnedMessages.filter { it.id < cursor }
                        when (telegramHistoryPageAction(
                            returnedMessageCount = returnedMessages.size,
                            usableMessageCount = messages.size
                        )) {
                            TelegramHistoryPageAction.COMPLETE -> {
                                finish()
                                return@send
                            }
                            TelegramHistoryPageAction.STALLED -> {
                                finish("TDLib mengembalikan halaman riwayat yang tidak bergerak; checkpoint lama dipertahankan.")
                                return@send
                            }
                            TelegramHistoryPageAction.CONTINUE -> Unit
                        }

                        val pageNewestId = messages.maxOfOrNull { it.id } ?: 0L
                        val pageOldestId = messages.minOfOrNull { it.id } ?: 0L
                        if (pageNewestId > newestMessageId) newestMessageId = pageNewestId
                        if (pageOldestId <= 0L || (cursor != 0L && pageOldestId >= cursor)) {
                            finish("Cursor riwayat Telegram tidak bergerak ke pesan yang lebih lama; checkpoint lama dipertahankan.")
                            return@send
                        }

                        val reachedBoundary = knownNewestMessageId > 0L &&
                            messages.any { it.id <= knownNewestMessageId }
                        val newMessages = if (knownNewestMessageId > 0L) {
                            messages.filter { it.id > knownNewestMessageId }
                        } else messages
                        val media = newMessages.mapNotNull { extractMedia(chatId, it) }
                        loadedMedia += media.size
                        val acknowledged = java.util.concurrent.atomic.AtomicBoolean(false)
                        val acknowledge: (String?) -> Unit = { persistenceFailure ->
                            if (acknowledged.compareAndSet(false, true) && !completed) {
                                if (!persistenceFailure.isNullOrBlank()) {
                                    finish("Gagal menyimpan halaman riwayat Telegram pada pesan $pageOldestId: $persistenceFailure")
                                } else {
                                    cursorMessageId = pageOldestId
                                    if (reachedBoundary) finish() else loadPage()
                                }
                            }
                        }
                        onPage(media, pageOldestId, acknowledge)
                    }
                    is TdApi.Error -> finish("Gagal membaca riwayat Telegram setelah $loadedMedia media: ${result.message}")
                    else -> finish("Telegram memberikan respons riwayat chat yang tidak dikenal.")
                }
            }
        }
        loadPage()
    }

    /**
     * Streams all accessible photo/video search results in sequential 100-result pages.
     * The server-side filter excludes text-only messages before they reach NSiO. TDLib
     * can return short pages before exhaustion, so pagination ends only on an empty page
     * or a non-advancing cursor. Each page is acknowledged after metadata persistence.
     */
    fun loadAllChatMedia(
        chatId: Long,
        onPage: (List<TelegramMedia>, acknowledge: () -> Unit) -> Unit,
        onFinished: (String?) -> Unit
    ) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onFinished("Telegram belum terhubung.")
            return
        }
        var cursorMessageId = 0L
        var completed = false
        var loadedMedia = 0L

        fun finish(failure: String? = null) {
            if (completed) return
            completed = true
            onFinished(failure)
        }

        fun loadPage() {
            if (completed) return
            if (client !== activeClient || mutableState.value.stage != AuthStage.READY) {
                finish("Koneksi Telegram terputus sebelum seluruh media selesai diperiksa.")
                return
            }
            val cursor = cursorMessageId
            activeClient.send(
                TdApi.SearchChatMessages(
                    chatId, null, "", null, cursor, if (cursor == 0L) 0 else -1, 100,
                    TdApi.SearchMessagesFilterPhotoAndVideo()
                )
            ) { result ->
                when (result) {
                    is TdApi.FoundChatMessages, is TdApi.Messages -> {
                        val returnedMessages = when (result) {
                            is TdApi.FoundChatMessages -> result.messages.toList()
                            is TdApi.Messages -> result.messages.toList()
                            else -> emptyList()
                        }
                        val messages = if (cursor == 0L) returnedMessages
                            else returnedMessages.filter { it.id < cursor }
                        if (messages.isEmpty()) {
                            finish()
                            return@send
                        }
                        val oldestId = messages.minOfOrNull { it.id } ?: 0L
                        if (oldestId <= 0L || (cursor != 0L && oldestId >= cursor)) {
                            finish("Cursor pencarian media Telegram tidak bergerak maju; halaman sebelumnya tetap tersimpan.")
                            return@send
                        }
                        val page = messages.mapNotNull { extractMedia(chatId, it) }
                        loadedMedia += page.size
                        val acknowledged = java.util.concurrent.atomic.AtomicBoolean(false)
                        val acknowledge = {
                            if (acknowledged.compareAndSet(false, true) && !completed) {
                                cursorMessageId = oldestId
                                loadPage()
                            }
                        }
                        if (page.isEmpty()) acknowledge() else onPage(page, acknowledge)
                    }
                    is TdApi.Error -> finish("Gagal mencari media Telegram setelah $loadedMedia media: ${result.message}")
                    else -> finish("Telegram memberikan respons pencarian media yang tidak dikenal.")
                }
            }
        }
        loadPage()
    }

    fun downloadChatPhoto(chatId: Long, onFinished: (String?) -> Unit) {
        val chat = mutableState.value.chats.firstOrNull { it.id == chatId }
            ?: sourceChatMetadata[chatId]
        val fileId = chat?.photoFileId ?: 0
        val activeClient = client
        if (fileId <= 0 || activeClient == null) {
            onFinished(null)
            return
        }
        if (!registerDownloadCallback(fileId, onFinished)) {
            onFinished(null)
            return
        }
        startFullDownload(fileId, 16, activeClient)
    }

    fun downloadMedia(media: TelegramMedia, onFinished: (String?) -> Unit) {
        val activeClient = client
        if (activeClient == null || media.fileId <= 0) {
            onFinished(null)
            return
        }
        if (!registerDownloadCallback(media.fileId, onFinished)) {
            onFinished(null)
            return
        }
        startFullDownload(media.fileId, 32, activeClient)
    }

    /**
     * TDLib byte-range requests used by Media3. A request completes only after the
     * requested range is available, so the player never needs to download the full file.
     */
    fun getFileBlocking(fileId: Int): TdApi.File = sendBlocking(TdApi.GetFile(fileId))

    /**
     * Read bytes while holding a per-file lock across TDLib request, availability
     * wait, and local-file copy. This prevents another seek from replacing TDLib's
     * active local range between checking metadata and reading the file.
     */
    fun readFileRangeBlocking(fileId: Int, offset: Long, limit: Long): ByteArray {
        if (cacheCleanupInProgress) throw java.io.IOException("Cache Telegram sedang dibersihkan.")
        require(fileId > 0 && offset >= 0L && limit > 0L) { "Rentang file Telegram tidak valid." }
        val operationPermit = fileOperationPermits[(fileId and Int.MAX_VALUE) % fileOperationPermits.size]
        try {
            operationPermit.acquire()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.IOException("Pembacaan video Telegram dibatalkan sebelum dimulai.", interrupted)
        }
        try {
            if (cacheCleanupInProgress) throw java.io.IOException("Cache Telegram sedang dibersihkan.")
            val current = getFileBlocking(fileId)
            if (current.local.isDownloadingCompleted) {
                val localFile = current.local.path.takeIf { it.isNotBlank() }?.let(::File)
                val stale = localFile == null || !localFile.isFile ||
                    (current.size > 0L && localFile.length() < current.size)
                if (stale) sendBlockingOk(TdApi.DeleteFile(fileId))
            }
            latestFileUpdates.remove(fileId)
            val requested = sendBlocking(TdApi.DownloadFile(fileId, 32, offset, limit, true))
            val ready = awaitFileRange(fileId, offset, limit, requested)
            return copyAvailableFileRange(ready, offset, limit)
        } finally {
            operationPermit.release()
        }
    }

    private fun copyAvailableFileRange(file: TdApi.File, offset: Long, limit: Long): ByteArray {
        val local = file.local
        val path = local.path.takeIf { it.isNotBlank() }?.let(::File)
            ?: throw java.io.IOException("TDLib belum menyediakan lokasi file Telegram.")
        if (!path.isFile) throw java.io.IOException("File sementara Telegram tidak ditemukan.")
        if (file.size > 0L && offset >= file.size) return ByteArray(0)
        val availablePrefix = TelegramFileRangeMath.availablePrefix(
            downloadedPrefixSize = local.downloadedPrefixSize,
            pathLength = path.length(),
            downloadOffset = local.downloadOffset,
            downloadCompleted = local.isDownloadingCompleted
        )
        return try {
            TelegramFileRangeMath.readAvailableRange(
                path = path,
                offset = offset,
                downloadOffset = local.downloadOffset,
                availablePrefix = availablePrefix,
                limit = limit,
                downloadCompleted = local.isDownloadingCompleted
            )
        } catch (error: java.io.IOException) {
            throw java.io.IOException("Gagal membaca rentang Telegram: fileId=${file.id}, offset=$offset, downloadOffset=${local.downloadOffset}.", error)
        }
    }

    private fun awaitFileRange(fileId: Int, offset: Long, limit: Long, initial: TdApi.File): TdApi.File {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        var latest = initial
        while (true) {
            latestFileUpdates[fileId]?.let { latest = it }
            val local = latest.local
            val path = local.path.takeIf { it.isNotBlank() }?.let(::File)
            val availablePrefix = TelegramFileRangeMath.availablePrefix(
                downloadedPrefixSize = local.downloadedPrefixSize,
                pathLength = path?.takeIf { it.isFile }?.length() ?: 0L,
                downloadOffset = local.downloadOffset,
                downloadCompleted = local.isDownloadingCompleted && path?.isFile == true
            )
            val hasRequestedBytes = path?.isFile == true &&
                TelegramFileRangeMath.contains(
                    offset = offset,
                    downloadOffset = local.downloadOffset,
                    availablePrefix = availablePrefix,
                    pathLength = path.length(),
                    downloadCompleted = local.isDownloadingCompleted
                )
            val confirmedEof = latest.size > 0L && offset >= latest.size &&
                local.isDownloadingCompleted && path?.isFile == true
            if (hasRequestedBytes || confirmedEof) return latest
            if (cacheCleanupInProgress) throw java.io.IOException("Cache Telegram sedang dibersihkan.")
            if (System.nanoTime() >= deadline) {
                val pathExists = path?.isFile == true
                val pathLength = if (pathExists) path!!.length() else 0L
                val detail = "fileId=$fileId, offset=$offset, limit=$limit, downloadOffset=${local.downloadOffset}, " +
                    "prefix=${local.downloadedPrefixSize}, pathExists=$pathExists, pathLength=$pathLength, " +
                    "downloading=${local.isDownloadingActive}, completed=${local.isDownloadingCompleted}, fileSize=${latest.size}"
                android.util.Log.e("NSiO.Telegram", "TDLib range timeout: $detail")
                throw java.io.IOException("Telegram belum menyediakan rentang byte yang diminta ($detail).")
            }
            try {
                Thread.sleep(100L)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.IOException("Pembacaan video Telegram dibatalkan.", interrupted)
            }
        }
    }

    private fun sendBlockingOk(request: TdApi.Function<TdApi.Ok>): TdApi.Ok {
        val activeClient = client ?: throw IllegalStateException("Telegram belum terhubung.")
        val latch = CountDownLatch(1)
        val response = AtomicReference<TdApi.Object?>()
        activeClient.send(request) { result ->
            response.set(result)
            latch.countDown()
        }
        if (!latch.await(120, TimeUnit.SECONDS)) {
            throw java.io.IOException("Telegram terlalu lama menghapus salinan file lokal.")
        }
        return when (val result = response.get()) {
            is TdApi.Ok -> result
            is TdApi.Error -> throw java.io.IOException("Telegram: ${result.message}")
            else -> throw java.io.IOException("Respons penghapusan file Telegram tidak valid.")
        }
    }

    private fun sendBlocking(request: TdApi.Function<TdApi.File>): TdApi.File {
        val activeClient = client ?: throw IllegalStateException("Telegram belum terhubung.")
        val latch = CountDownLatch(1)
        val response = AtomicReference<TdApi.Object?>()
        activeClient.send(request) { result ->
            response.set(result)
            latch.countDown()
        }
        if (!latch.await(120, TimeUnit.SECONDS)) {
            throw java.io.IOException("Telegram terlalu lama mengirim bagian video.")
        }
        return when (val result = response.get()) {
            is TdApi.File -> result
            is TdApi.Error -> throw java.io.IOException(describeTelegramFileError(result.code, result.message))
            else -> throw java.io.IOException("Respons file Telegram tidak valid.")
        }
    }

    /** Download a Telegram photo's selected full-resolution size. */
    fun downloadPhoto(fileId: Int, onFinished: (String?) -> Unit) {
        val activeClient = client
        if (activeClient == null || fileId <= 0) {
            onFinished(null)
            return
        }
        if (!registerDownloadCallback(fileId, onFinished)) {
            onFinished(null)
            return
        }
        startFullDownload(fileId, 32, activeClient)
    }

    /** Download a Telegram thumbnail file used only for lightweight previews. */
    fun downloadThumbnail(fileId: Int, onFinished: (String?) -> Unit) {
        val activeClient = client
        if (activeClient == null || fileId <= 0) {
            onFinished(null)
            return
        }
        if (!registerDownloadCallback(fileId, onFinished)) {
            onFinished(null)
            return
        }
        startFullDownload(fileId, 8, activeClient)
    }

    /** Clear stale UI references after Telegram preview files are evicted. */
    fun invalidateCachedPhotoPaths() {
        mutableState.value = mutableState.value.copy(
            chats = mutableState.value.chats.map { it.copy(photoPath = "") }
        )
    }

    /**
     * Ask TDLib to reclaim disposable local media files using its own storage policy.
     *
     * This deliberately does not touch TDLib's SQLite database, credentials, dialog
     * history, or files copied into NSiO's user Downloads. TDLib retains metadata and
     * can download media again when it is opened later.
     */
    fun clearDisposableStorage(context: Context, timeoutSeconds: Long = 60L): Boolean {
        val activeClient = client
        if (activeClient == null) {
            val directory = File(context.applicationContext.cacheDir, "telegram/tdlib/files")
            return !directory.exists() || runCatching { directory.deleteRecursively() }.getOrDefault(false)
        }
        if (mutableState.value.stage != AuthStage.READY) {
            val directory = File(context.applicationContext.cacheDir, "telegram/tdlib/files")
            return !directory.exists() || directory.list().isNullOrEmpty()
        }

        val request = TdApi.OptimizeStorage().apply {
            // Zero limits and no immunity window ask TDLib to remove all eligible
            // downloaded media. The encrypted database and chat history are untouched.
            size = 0L
            ttl = 0
            count = 0
            immunityDelay = 0
            fileTypes = emptyArray()
            chatIds = longArrayOf()
            excludeChatIds = longArrayOf()
            chatLimit = 0
        }
        val latch = CountDownLatch(1)
        val response = AtomicReference<TdApi.Object?>()
        activeClient.send(request) { result ->
            response.set(result)
            latch.countDown()
        }
        if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
            android.util.Log.w("NSiO.Telegram", "TDLib cache cleanup timed out.")
            return false
        }
        return when (val result = response.get()) {
            is TdApi.StorageStatistics -> {
                android.util.Log.i("NSiO.Telegram", "TDLib disposable media cleared: $result")
                true
            }
            is TdApi.Error -> {
                android.util.Log.w("NSiO.Telegram", "TDLib cache cleanup failed: ${result.message}")
                false
            }
            else -> {
                android.util.Log.w("NSiO.Telegram", "Unexpected TDLib cache cleanup response: $result")
                false
            }
        }
    }

    /** Remove TDLib's temporary local copy when no stream/download is using it. */
    fun deleteDownloadedFile(fileId: Int) {
        if (fileId <= 0) return
        deleteUnreferencedDownloadedFiles(setOf(fileId)) { _, failed ->
            if (failed > 0) {
                android.util.Log.w("NSiO.Telegram", "TDLib local file cleanup deferred for $fileId")
            }
        }
    }

    /** Queue stale playback files even when TDLib has not been initialized in this process yet. */
    fun deleteDownloadedFile(context: Context, fileId: Int) {
        if (fileId <= 0) return
        appContext = context.applicationContext
        deleteDownloadedFile(fileId)
    }

    /** Delete only unreferenced TDLib files, while holding the same lease used by playback. */
    fun deleteUnreferencedDownloadedFiles(fileIds: Set<Int>, onFinished: (Int, Int) -> Unit) {
        val targets = fileIds.filter { it > 0 }.distinct()
        if (targets.isEmpty()) {
            onFinished(0, 0)
            return
        }
        pendingUnreferencedFileCleanup.addAll(targets)
        persistPendingUnreferencedFileCleanup()
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onFinished(0, targets.size)
            return
        }
        if (!beginCacheCleanup()) {
            // A stream or download still owns the file. Keep it queued; the matching
            // lease-release/download-completion callback will retry without interrupting it.
            onFinished(0, targets.size)
            return
        }

        val completedFileIds = ConcurrentHashMap.newKeySet<Int>()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val deleted = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        fun finishOne(fileId: Int, success: Boolean, retryLater: Boolean = false) {
            if (!completedFileIds.add(fileId)) return
            if (success) {
                pendingUnreferencedFileCleanup.remove(fileId)
                unreferencedFileCleanupRetries.remove(fileId)
                persistPendingUnreferencedFileCleanup()
                deleted.incrementAndGet()
            } else {
                if (!retryLater) {
                    pendingUnreferencedFileCleanup.add(fileId)
                    unreferencedFileCleanupRetries.compute(fileId) { _, count -> (count ?: 0) + 1 }
                    persistPendingUnreferencedFileCleanup()
                }
                failed.incrementAndGet()
            }
            if (completed.incrementAndGet() == targets.size) {
                // Release only after every TDLib callback has returned. Never release
                // from the caller's timeout/cancellation path while DeleteFile is in flight.
                synchronized(cacheCleanupLock) { cacheCleanupInProgress = false }
                onFinished(deleted.get(), failed.get())
                val retryablePending = pendingUnreferencedFileCleanup.any {
                    (unreferencedFileCleanupRetries[it] ?: 0) in 1..2
                }
                if (retryablePending) {
                    initializationHandler.postDelayed({ retryPendingUnreferencedFileCleanup() }, 15_000L)
                }
            }
        }

        targets.forEach { fileId ->
            runCatching {
                activeClient.send(TdApi.GetFile(fileId)) { fileResult ->
                    when (fileResult) {
                        is TdApi.File -> {
                            if (fileResult.local.isDownloadingActive) {
                                // TDLib is actively writing this file. Do not issue DeleteFile.
                                finishOne(fileId, false, retryLater = true)
                            } else {
                                val localPath = fileResult.local.path
                                val localFile = localPath.takeIf { it.isNotBlank() }?.let(::File)
                                if (localFile?.isFile != true) {
                                    finishOne(fileId, true)
                                } else {
                                    runCatching {
                                        activeClient.send(TdApi.DeleteFile(fileId)) { deleteResult ->
                                            if (deleteResult is TdApi.Error) {
                                                android.util.Log.w("NSiO.Telegram", "TDLib source cache cleanup failed for $fileId: ${deleteResult.message}")
                                            }
                                            finishOne(fileId, deleteResult is TdApi.Ok)
                                        }
                                    }.onFailure { finishOne(fileId, false) }
                                }
                            }
                        }
                        is TdApi.Error -> {
                            // An unknown/evicted TDLib file has no local payload left to remove.
                            finishOne(fileId, fileResult.code == 400 || fileResult.code == 404)
                        }
                        else -> finishOne(fileId, false)
                    }
                }
            }.onFailure { finishOne(fileId, false) }
        }
    }

    /**
     * Only chats with an actual Main/Archive dialog position may enter the automatic
     * integration catalog. Resolving a public link is not enough to create a catalog row.
     * Bot dialogs are included, but ordinary private conversations are not.
     */
    private fun upsertChat(chat: TdApi.Chat) {
        val isMainOrArchiveDialog = chat.positions.any { position ->
            position.list is TdApi.ChatListMain || position.list is TdApi.ChatListArchive
        }
        if (!isMainOrArchiveDialog) {
            // SearchPublicChat/GetChat can resolve public sources that are not account
            // dialogs. Ignore them, but never delete a known entry on incomplete metadata.
            return
        }
        when (val type = chat.type) {
            is TdApi.ChatTypeSupergroup -> publishEligibleChat(chat, if (type.isChannel) "Channel" else "Grup")
            is TdApi.ChatTypeBasicGroup -> publishEligibleChat(chat, "Grup")
            is TdApi.ChatTypePrivate -> {
                // A private bot dialog with a last message proves that the account
                // has an existing conversation. Do not require an outgoing message
                // in only the newest 50 entries: that hid older, valid bot chats.
                if (chat.lastMessage != null && chat.id !in verifiedBotChats && botInteractionChecksInFlight.add(chat.id)) {
                    val activeClient = client
                    if (activeClient == null) {
                        botInteractionChecksInFlight.remove(chat.id)
                        return
                    }
                    activeClient.send(TdApi.GetUser(type.userId)) { userResult ->
                        botInteractionChecksInFlight.remove(chat.id)
                        if (client === activeClient && userResult is TdApi.User && userResult.type is TdApi.UserTypeBot) {
                            verifiedBotChats.add(chat.id)
                            activeClient.send(TdApi.GetChat(chat.id)) { chatResult ->
                                if (client === activeClient && chatResult is TdApi.Chat &&
                                    chatResult.positions.any { it.list is TdApi.ChatListMain || it.list is TdApi.ChatListArchive }) {
                                    publishEligibleChat(chatResult, "Bot")
                                }
                            }
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    /** Persist known source containers independently of media counts. */
    private fun catalogPreferences(context: Context) =
        context.getSharedPreferences("telegram_source_catalog", Context.MODE_PRIVATE)

    private fun restoreCatalog(context: Context) {
        val stored = runCatching { catalogPreferences(context).getString("items", "[]") ?: "[]" }.getOrDefault("[]")
        val restored = runCatching {
            val array = JSONArray(stored)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optLong("id", 0L)
                    if (id == 0L) continue
                    add(TelegramChat(id, item.optString("title"), item.optString("kind"), item.optInt("unreadCount"), item.optInt("photoFileId"), item.optBoolean("isArchived"), ""))
                }
            }
        }.getOrDefault(emptyList())
        if (restored.isNotEmpty()) {
            val merged = (mutableState.value.chats + restored).distinctBy { it.id }.sortedBy { it.title.lowercase() }
            mutableState.value = mutableState.value.copy(chats = merged)
        }
    }

    private fun persistCatalog() {
        val context = appContext ?: return
        val array = JSONArray()
        mutableState.value.chats.forEach { chat ->
            array.put(JSONObject().apply {
                put("id", chat.id); put("title", chat.title); put("kind", chat.kind)
                put("unreadCount", chat.unreadCount); put("photoFileId", chat.photoFileId)
                put("isArchived", chat.isArchived)
            })
        }
        catalogPreferences(context).edit().putString("items", array.toString()).apply()
    }
    private fun publishEligibleChat(chat: TdApi.Chat, kind: String) {
        val isArchived = chat.positions.any { it.list is TdApi.ChatListArchive }
        val photoFileId = chat.photo?.small?.id ?: 0
        val previous = mutableState.value.chats.firstOrNull { it.id == chat.id }
        val item = TelegramChat(
            chat.id, chat.title.orEmpty(), kind, chat.unreadCount, photoFileId, isArchived,
            previous?.photoPath.orEmpty().takeIf { previous?.photoFileId == photoFileId }.orEmpty()
        )
        val updated = (mutableState.value.chats.filterNot { it.id == item.id } + item)
            .sortedBy { it.title.lowercase() }
        mutableState.value = mutableState.value.copy(chats = updated)
        persistCatalog()

        // Avatar files are loaded lazily by visible list rows, never for every dialog.
    }

    private fun registerDownloadCallback(fileId: Int, callback: (String?) -> Unit): Boolean =
        synchronized(cacheCleanupLock) {
            if (cacheCleanupInProgress || client == null || clientClosing ||
                mutableState.value.stage != AuthStage.READY
            ) return@synchronized false
            downloadCallbacks.computeIfAbsent(fileId) { CopyOnWriteArrayList() }.add(callback)
            true
        }

    /**
     * Queue a full-file DownloadFile operation behind any active range read for the same
     * TDLib file. The permit remains held until UpdateFile confirms completion or an error
     * path finishes the callback, not merely until TDLib acknowledges the request.
     */
    private fun startFullDownload(fileId: Int, priority: Int, activeClient: Client) {
        if (!queuedFullDownloads.add(fileId)) return
        val permit = fileOperationPermits[(fileId and Int.MAX_VALUE) % fileOperationPermits.size]
        Thread({
            var acquired = false
            try {
                permit.acquire()
                acquired = true
                if (!queuedFullDownloads.contains(fileId)) {
                    permit.release()
                    return@Thread
                }
                if (client !== activeClient || cacheCleanupInProgress) {
                    permit.release()
                    acquired = false
                    completeDownload(fileId, null)
                    return@Thread
                }
                activeDownloadPermits[fileId] = permit
                // Transfer ownership to the map before any further race with the close
                // handler. Only the thread that successfully removes this entry may release it.
                acquired = false
                if (!queuedFullDownloads.contains(fileId)) {
                    if (activeDownloadPermits.remove(fileId, permit)) permit.release()
                    return@Thread
                }
                activeClient.send(TdApi.DownloadFile(fileId, priority, 0L, 0L, false)) { result ->
                    when (result) {
                        is TdApi.File -> {
                            val local = result.local
                            if (local.isDownloadingCompleted && local.path.isNotBlank()) {
                                completeDownload(fileId, local.path)
                            }
                            // Otherwise UpdateFile owns completion and releases the permit.
                        }
                        is TdApi.Error -> {
                            completeDownload(fileId, null)
                            mutableState.value = mutableState.value.copy(
                                message = "Unduhan Telegram gagal: ${result.message}"
                            )
                        }
                        else -> completeDownload(fileId, null)
                    }
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                if (acquired) {
                    activeDownloadPermits.remove(fileId, permit)
                    permit.release()
                }
                queuedFullDownloads.remove(fileId)
                completeDownload(fileId, null)
            } catch (error: Exception) {
                if (acquired) {
                    activeDownloadPermits.remove(fileId, permit)
                    permit.release()
                }
                queuedFullDownloads.remove(fileId)
                android.util.Log.w("NSiO.Telegram", "Unable to start full download for file $fileId.", error)
                completeDownload(fileId, null)
            }
        }, "NSiO-Telegram-download-$fileId").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * AuthorizationStateClosed confirms that TDLib has released its client. Fail all
     * outstanding media callbacks and release each owned semaphore exactly once;
     * do not clear the persistent Telegram session or database.
     */
    private fun failOutstandingDownloadsAfterClientClosed() {
        val fileIds = buildSet {
            addAll(downloadCallbacks.keys)
            addAll(queuedFullDownloads)
            addAll(activeDownloadPermits.keys)
        }
        fileIds.forEach { fileId -> completeDownload(fileId, null) }
        thumbnailDownloadsInFlight.clear()
    }

    private fun completeDownload(fileId: Int, path: String?) {
        queuedFullDownloads.remove(fileId)
        activeDownloadPermits.remove(fileId)?.release()
        thumbnailDownloadsInFlight.remove(fileId)
        val callbacks = synchronized(cacheCleanupLock) {
            downloadCallbacks.remove(fileId)?.also { activeDownloadCallbacks.addAndGet(it.size) }
        }
        callbacks?.forEach { callback ->
            try {
                runCatching { callback(path) }
            } finally {
                activeDownloadCallbacks.decrementAndGet()
            }
        }
        retryPendingUnreferencedFileCleanup()
    }

    private fun send(function: TdApi.Function<*>) {
        val activeClient = client
        if (activeClient == null) {
            mutableState.value = mutableState.value.copy(stage = AuthStage.ERROR, message = "Koneksi Telegram belum diinisialisasi.")
            return
        }
        activeClient.send(function, { result ->
            if (result is TdApi.Error) {
                val initializationFailed = function is TdApi.SetTdlibParameters
                if (initializationFailed) clearInitializationTimeout()
                mutableState.value = mutableState.value.copy(
                    isAuthenticating = false,
                    stage = if (initializationFailed) AuthStage.ERROR else mutableState.value.stage,
                    message = "Telegram (${result.code}): ${result.message}"
                )
            }
        })
    }

    /**
     * Close the current TDLib client before Telegram-owned local files are removed.
     * Explicit user logout uses LogOut (this device only); one-time legacy migration
     * uses Close so opening the screen never silently logs the user out remotely.
     * AuthorizationStateClosed is required before either cleanup path continues.
     */
    @Synchronized
    fun closeForAccountReset(
        context: Context,
        logoutRemote: Boolean,
        onClosed: (Boolean) -> Unit
    ) {
        val activeClient = client
        if (activeClient == null) {
            if (logoutRemote || clientClosing) {
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    isLoadingChats = false,
                    message = if (logoutRemote) {
                        "Logout sesi NSiO tidak dapat diverifikasi karena koneksi TDLib tidak tersedia. Hubungkan kembali akun Telegram. Data lokal belum dihapus."
                    } else {
                        "TDLib masih menutup database lama. Data lokal belum dihapus."
                    }
                )
                onClosed(false)
            } else {
                onClosed(true)
            }
            return
        }
        if (closeRequestInFlight) {
            onClosed(false)
            return
        }

        clearInitializationTimeout()
        if (!clientClosing) {
            clientClosing = true
            clientGeneration++
        }
        pendingLifecycleCloseCallback = null
        pendingAccountResetCallback = onClosed
        closeRequestInFlight = true
        val resetToken = ++closeRequestToken
        val resetGeneration = clientGeneration
        val actionLabel = if (logoutRemote) "logout sesi Telegram NSiO" else "penutupan database Telegram lama"

        mutableState.value = mutableState.value.copy(
            stage = AuthStage.INITIALIZING,
            isLoadingChats = true,
            message = if (logoutRemote) {
                "Meminta Telegram mengakhiri sesi NSiO saja…"
            } else {
                "Menutup database Telegram lama untuk migrasi lokal…"
            }
        )
        closeTimeout?.let(initializationHandler::removeCallbacks)
        val timeout = Runnable {
            synchronized(this) {
                if (resetGeneration != clientGeneration || resetToken != closeRequestToken ||
                    !clientClosing || client !== activeClient) return@synchronized
                closeRequestInFlight = false
                closeTimeout = null
                val callback = pendingAccountResetCallback.also { pendingAccountResetCallback = null }
                mutableState.value = mutableState.value.copy(
                    stage = AuthStage.ERROR,
                    isLoadingChats = false,
                    message = "TDLib belum mengonfirmasi $actionLabel. Database dan data lokal tetap dipertahankan. Coba lagi setelah koneksi/proses pulih."
                )
                callback?.invoke(false)
            }
        }
        closeTimeout = timeout
        initializationHandler.postDelayed(timeout, 30_000L)

        try {
            val request: TdApi.Function<*> = if (logoutRemote) TdApi.LogOut() else TdApi.Close()
            activeClient.send(request) { result ->
                synchronized(this) {
                    if (resetGeneration != clientGeneration || resetToken != closeRequestToken ||
                        !clientClosing || client !== activeClient) return@synchronized
                    when (result) {
                        is TdApi.Ok -> {
                            mutableState.value = mutableState.value.copy(
                                stage = AuthStage.INITIALIZING,
                                message = if (logoutRemote) {
                                    "Server menerima logout sesi NSiO. Menunggu TDLib mengonfirmasi database ditutup…"
                                } else {
                                    "TDLib menerima penutupan database. Menunggu AuthorizationStateClosed sebelum migrasi lokal…"
                                }
                            )
                        }
                        is TdApi.Error -> {
                            closeRequestInFlight = false
                            closeTimeout?.let(initializationHandler::removeCallbacks)
                            closeTimeout = null
                            val callback = pendingAccountResetCallback.also { pendingAccountResetCallback = null }
                            mutableState.value = mutableState.value.copy(
                                stage = AuthStage.ERROR,
                                isLoadingChats = false,
                                message = if (logoutRemote) {
                                    "Logout Telegram gagal (${result.code}): ${result.message}. Data lokal tetap dipertahankan; coba lagi setelah koneksi pulih."
                                } else {
                                    "TDLib gagal menutup database lama (${result.code}): ${result.message}. Data lokal tetap dipertahankan."
                                }
                            )
                            callback?.invoke(false)
                        }
                        else -> {
                            closeRequestInFlight = false
                            closeTimeout?.let(initializationHandler::removeCallbacks)
                            closeTimeout = null
                            val callback = pendingAccountResetCallback.also { pendingAccountResetCallback = null }
                            mutableState.value = mutableState.value.copy(
                                stage = AuthStage.ERROR,
                                isLoadingChats = false,
                                message = "Respons TDLib untuk $actionLabel tidak dikenal. Data lokal tetap dipertahankan."
                            )
                            callback?.invoke(false)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            closeRequestInFlight = false
            closeTimeout?.let(initializationHandler::removeCallbacks)
            closeTimeout = null
            val callback = pendingAccountResetCallback.also { pendingAccountResetCallback = null }
            mutableState.value = mutableState.value.copy(
                stage = AuthStage.ERROR,
                isLoadingChats = false,
                message = "Gagal meminta $actionLabel: ${error.localizedMessage ?: error.javaClass.simpleName}. Data lokal tetap dipertahankan."
            )
            callback?.invoke(false)
        }
    }

    /** Clear in-memory account references after the persistent data reset succeeds. */
    @Synchronized
    fun completeAccountReset() {
        downloadCallbacks.clear()
        pendingUnreferencedFileCleanup.clear()
        unreferencedFileCleanupRetries.clear()
        appContext?.getSharedPreferences("telegram_cache_cleanup", Context.MODE_PRIVATE)?.edit()?.clear()?.commit()
        thumbnailDownloadsInFlight.clear()
        botInteractionChecksInFlight.clear()
        verifiedBotChats.clear()
        sourceChatMetadata.clear()
        latestFileUpdates.clear()
        chatsLoading = false
        mediaHistoryLoading = false
        mediaHistoryChatId = null
        mediaHistoryCursorMessageId = 0L
        mediaHistoryExhausted = false
        mediaHistoryRequestToken++
        mainDialogBatchesLoaded = 0
        archiveDialogBatchesLoaded = 0
        pendingApiId = 0
        pendingApiHash = ""
        pendingDatabaseDirectory = ""
        pendingFilesDirectory = ""
        pendingDatabaseKey = byteArrayOf()
        pendingHadExistingDatabase = false
        appContext?.getSharedPreferences("telegram_source_catalog", Context.MODE_PRIVATE)?.edit()?.clear()?.commit()
        val notice = pendingAccountResetNotice
        pendingAccountResetNotice = ""
        mutableState.value = State(message = if (notice.isBlank()) "Data akun Telegram lama telah direset. Masukkan API ID dan API HASH untuk memulai akun baru." else "Data lokal Telegram telah direset. PERINGATAN: $notice Periksa sesi aktif di Telegram dari perangkat lain.")
    }

    @Synchronized
    fun logout() {
        val activeClient = client ?: return
        if (clientClosing) return
        activeClient.send(TdApi.LogOut()) { result ->
            synchronized(this) {
                if (result is TdApi.Error) {
                    mutableState.value = mutableState.value.copy(
                        stage = AuthStage.ERROR,
                        message = "Gagal keluar dari Telegram: ${result.message}"
                    )
                } else {
                    mutableState.value = mutableState.value.copy(
                        stage = AuthStage.INITIALIZING,
                        message = "Telegram berhasil keluar. Menutup database sesi dengan aman…"
                    )
                    closeClientForLifecycle(
                        allowRecoveryOnFailure = true,
                        onClosed = {
                            mutableState.value = State(
                                stage = AuthStage.NOT_CONFIGURED,
                                message = "Sesi Telegram telah diakhiri."
                            )
                        }
                    )
                }
            }
        }
    }
}