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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide TDLib bridge. TDLib owns its own persistent encrypted database in app-private storage.
 * No Telegram phone number, OTP, or 2FA password is persisted by NSiO.
 */
object TelegramClientManager {
    enum class AuthStage { NOT_CONFIGURED, INITIALIZING, WAITING_PHONE, WAITING_CODE, WAITING_PASSWORD, READY, ERROR }

    data class TelegramChat(val id: Long, val title: String, val kind: String, val unreadCount: Int, val photoFileId: Int = 0, val isArchived: Boolean = false, val photoPath: String = "")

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
    // Never create a second TDLib client until the previous client acknowledges Close().
    @Volatile private var clientClosing: Boolean = false
    private val downloadCallbacks = ConcurrentHashMap<Int, CopyOnWriteArrayList<(String?) -> Unit>>()
    private val thumbnailDownloadsInFlight = ConcurrentHashMap.newKeySet<Int>()
    private val botInteractionChecksInFlight = ConcurrentHashMap.newKeySet<Long>()
    private val verifiedBotChats = ConcurrentHashMap.newKeySet<Long>()
    private val latestFileUpdates = ConcurrentHashMap<Int, TdApi.File>()
    private val cacheCleanupLock = Any()
    private val activeDownloadCallbacks = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeMediaStreams = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var cacheCleanupInProgress = false
    private val initializationHandler = Handler(Looper.getMainLooper())
    @Volatile private var initializationTimeout: Runnable? = null
    @Volatile private var closeTimeout: Runnable? = null
    @Volatile private var closeRequestInFlight: Boolean = false
    @Volatile private var closeRequestToken: Long = 0L
    @Volatile private var pendingLifecycleCloseCallback: (() -> Unit)? = null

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
                chatsLoading = false
                client = null
                clientClosing = false
                val hasCredentials = runCatching { appContext?.let { TelegramApiCredentialStore(it).load() } }.getOrNull() != null
                val pendingCloseCallback = pendingLifecycleCloseCallback.also { pendingLifecycleCloseCallback = null }
                mutableState.value = mutableState.value.copy(
                    isLoadingChats = false,
                    stage = if (hasCredentials) AuthStage.ERROR else AuthStage.NOT_CONFIGURED,
                    message = if (hasCredentials) {
                        if (wasClosing) "Koneksi TDLib ditutup sebelum siap. Sesi dan kunci tetap dipertahankan; ketuk Coba hubungkan kembali."
                        else "Sesi Telegram terputus. Sesi dan kunci tetap dipertahankan; ketuk Coba hubungkan kembali."
                    } else {
                        "Sesi Telegram ditutup."
                    }
                )
                pendingCloseCallback?.invoke()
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
    private const val INITIAL_DIALOG_BATCHES_PER_LIST = 3
    private const val MAX_DIALOG_BATCHES_PER_LIST = 10
    private const val MAX_HISTORY_PAGES_PER_REQUEST = 3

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
    fun loadChats() {
        val activeClient = client ?: return
        if (chatsLoading) return
        chatsLoading = true
        mainDialogBatchesLoaded = 0
        archiveDialogBatchesLoaded = 0
        mutableState.value = mutableState.value.copy(
            isLoadingChats = true,
            message = "Memuat daftar channel dan grup Telegram…"
        )
        // Keep the last known catalog visible while TDLib loads Main and Archive.
        // A temporary empty/incomplete response must never erase the user's catalog.
        val lists = listOf(
            TdApi.ChatListMain() to "utama",
            TdApi.ChatListArchive() to "arsip"
        )

        fun loadList(index: Int) {
            if (index >= lists.size) {
                seedLoadedChatList(TdApi.ChatListMain(), (mainDialogBatchesLoaded * 100).coerceAtLeast(100)) {
                    seedLoadedChatList(TdApi.ChatListArchive(), (archiveDialogBatchesLoaded * 100).coerceAtLeast(100)) {
                        chatsLoading = false
                        mutableState.value = mutableState.value.copy(
                            isLoadingChats = false,
                            message = "Pemuatan awal dibatasi: maksimal 300 dialog utama dan 300 arsip. ${mutableState.value.chats.size} sumber ditemukan."
                        )
                    }
                }
                return
            }

            val (chatList, label) = lists[index]
            mutableState.value = mutableState.value.copy(
                isLoadingChats = true,
                message = "Memuat dialog $label Telegram…"
            )
            var loadedBatches = 0
            fun loadNextBatch() {
                if (loadedBatches >= INITIAL_DIALOG_BATCHES_PER_LIST) { loadList(index + 1); return }
                activeClient.send(TdApi.LoadChats(chatList, 100)) { result ->
                    when (result) {
                        is TdApi.Ok -> {
                            loadedBatches++
                            if (index == 0) mainDialogBatchesLoaded = loadedBatches
                            else archiveDialogBatchesLoaded = loadedBatches
                            if (loadedBatches >= INITIAL_DIALOG_BATCHES_PER_LIST) loadList(index + 1) else loadNextBatch()
                        }
                        is TdApi.Error -> {
                            if (result.code == 404) {
                                // TDLib has exhausted this list; continue with the next one.
                                if (index == 0) mainDialogBatchesLoaded = MAX_DIALOG_BATCHES_PER_LIST
                                else archiveDialogBatchesLoaded = MAX_DIALOG_BATCHES_PER_LIST
                                loadList(index + 1)
                            } else {
                                chatsLoading = false
                                mutableState.value = mutableState.value.copy(
                                    isLoadingChats = false,
                                    message = "Gagal memuat seluruh dialog $label Telegram: ${result.message}"
                                )
                            }
                        }
                        else -> {
                            chatsLoading = false
                            mutableState.value = mutableState.value.copy(
                                isLoadingChats = false,
                                message = "Respons tidak dikenal saat memuat dialog $label Telegram."
                            )
                        }
                    }
                }
            }
            loadNextBatch()
        }

        loadList(0)
    }

    /**
     * Load one additional 100-dialog batch from Main and Archive.
     * Each list is capped at ten batches per refresh session to avoid unbounded discovery.
     */
    @Synchronized
    fun loadMoreChats() {
        val activeClient = client ?: return
        if (chatsLoading || mutableState.value.stage != AuthStage.READY) return
        chatsLoading = true
        mutableState.value = mutableState.value.copy(
            isLoadingChats = true,
            message = "Memuat batch dialog Telegram berikutnya…"
        )
        val lists = listOf(
            TdApi.ChatListMain() to "utama",
            TdApi.ChatListArchive() to "arsip"
        )

        fun finish() {
            seedLoadedChatList(TdApi.ChatListMain(), (mainDialogBatchesLoaded * 100).coerceAtLeast(100)) {
                seedLoadedChatList(TdApi.ChatListArchive(), (archiveDialogBatchesLoaded * 100).coerceAtLeast(100)) {
                    chatsLoading = false
                    mutableState.value = mutableState.value.copy(
                        isLoadingChats = false,
                        message = "Batch tambahan selesai. ${mutableState.value.chats.size} sumber ditemukan."
                    )
                }
            }
        }

        fun loadNext(index: Int) {
            if (index >= lists.size) {
                finish()
                return
            }
            val (chatList, label) = lists[index]
            val loaded = if (index == 0) mainDialogBatchesLoaded else archiveDialogBatchesLoaded
            if (loaded >= MAX_DIALOG_BATCHES_PER_LIST) {
                loadNext(index + 1)
                return
            }
            mutableState.value = mutableState.value.copy(
                isLoadingChats = true,
                message = "Memuat 100 dialog $label Telegram…"
            )
            activeClient.send(TdApi.LoadChats(chatList, 100)) { result ->
                when (result) {
                    is TdApi.Ok -> {
                        if (index == 0) mainDialogBatchesLoaded++ else archiveDialogBatchesLoaded++
                        loadNext(index + 1)
                    }
                    is TdApi.Error -> {
                        if (result.code == 404) {
                            if (index == 0) mainDialogBatchesLoaded = MAX_DIALOG_BATCHES_PER_LIST
                            else archiveDialogBatchesLoaded = MAX_DIALOG_BATCHES_PER_LIST
                            loadNext(index + 1)
                        } else {
                            chatsLoading = false
                            mutableState.value = mutableState.value.copy(
                                isLoadingChats = false,
                                message = "Gagal memuat batch dialog $label Telegram: ${result.message}"
                            )
                        }
                    }
                    else -> {
                        chatsLoading = false
                        mutableState.value = mutableState.value.copy(
                            isLoadingChats = false,
                            message = "Respons tidak dikenal saat memuat batch dialog $label Telegram."
                        )
                    }
                }
            }
        }

        loadNext(0)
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
                    val postId = path.getOrNull(2)?.toLongOrNull()
                    if (postId != null) loadLinkedMessage(result.id, postId) else loadRecentMedia(result.id)
                    onResolved(result.id, "Sumber private ditemukan. Akun Anda memiliki akses.")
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
                val postId = path.lastOrNull()?.toLongOrNull()
                if (postId != null) loadLinkedMessage(result.id, postId) else loadRecentMedia(result.id)
                onResolved(result.id, if (postId != null) "Postingan Telegram ditemukan pada ${result.title}." else "Sumber Telegram ditemukan: ${result.title}.")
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
                TelegramMedia(chatId, message.id, content.video.fileName.orEmpty().ifBlank { "Video Telegram" }, it.id, false, content.video.mimeType.orEmpty().ifBlank { "video/mp4" }, content.caption?.text.orEmpty(), message.date * 1000L, content.video.thumbnail?.file?.id ?: 0)
            }
            is TdApi.MessagePhoto -> content.photo?.let { photo ->
                photo.sizes.maxByOrNull { it.width.toLong() * it.height }?.let { largest ->
                    val smallest = photo.sizes.minByOrNull { it.width.toLong() * it.height }
                    TelegramMedia(chatId, message.id, "Foto Telegram", largest.photo.id, true, "image/jpeg",
                        content.caption?.text.orEmpty(), message.date * 1000L, smallest?.photo?.id ?: 0)
                }
            }
            is TdApi.MessageDocument -> content.document?.let { document ->
                val mime = document.mimeType.orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("image/")) {
                    TelegramMedia(chatId, message.id, document.fileName.orEmpty().ifBlank { if (mime.startsWith("image/")) "Foto Telegram" else "Video Telegram" }, document.document.id, mime.startsWith("image/"), mime, content.caption?.text.orEmpty(), message.date * 1000L, document.thumbnail?.file?.id ?: 0)
                } else null
            }
            else -> null
        }
    }

    /** Fetch one known media message on demand; does not scan chat history. */
    fun refreshMediaMessage(chatId: Long, messageId: Long, onFinished: (TelegramMedia?) -> Unit) {
        val activeClient = client
        if (activeClient == null || mutableState.value.stage != AuthStage.READY) {
            onFinished(null)
            return
        }
        activeClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
            onFinished((result as? TdApi.Message)?.let { extractMedia(chatId, it) })
        }
    }

    fun loadLinkedMessage(chatId: Long, messageId: Long) {
        val activeClient = client ?: return
        mediaHistoryRequestToken++
        mediaHistoryLoading = false
        mediaHistoryChatId = chatId
        mediaHistoryCursorMessageId = messageId
        mediaHistoryExhausted = true
        mutableState.value = mutableState.value.copy(
            media = emptyList(), mediaChatId = chatId, hasMoreMedia = false,
            isLoadingMedia = true, message = "Memeriksa postingan Telegram…"
        )
        activeClient.send(TdApi.GetMessage(chatId, messageId), { result ->
            if (result is TdApi.Message) {
                val media = extractMedia(chatId, result)
                mutableState.value = mutableState.value.copy(
                    media = listOfNotNull(media),
                    isLoadingMedia = false,
                    message = if (media == null) "Postingan ditemukan, tetapi tidak berisi foto/video yang didukung." else "Media dari postingan yang ditautkan."
                )
            } else if (result is TdApi.Error) {
                mutableState.value = mutableState.value.copy(media = emptyList(), isLoadingMedia = false, message = "Postingan tidak dapat diakses: ${result.message}")
            } else {
                mutableState.value = mutableState.value.copy(media = emptyList(), isLoadingMedia = false, message = "Telegram tidak mengembalikan postingan tersebut.")
            }
        })
    }

    /** Start a bounded, user-driven preview of the newest media in one chat. */
    fun loadRecentMedia(chatId: Long) {
        mediaHistoryRequestToken++
        mediaHistoryLoading = false
        mediaHistoryChatId = chatId
        mediaHistoryCursorMessageId = 0L
        mediaHistoryExhausted = false
        mutableState.value = mutableState.value.copy(
            media = emptyList(),
            mediaChatId = chatId,
            hasMoreMedia = true,
            isLoadingMedia = false,
            message = "Menyiapkan postingan terbaru Telegram…"
        )
        loadMoreChatMedia(chatId)
    }

    /**
     * Load up to 300 older messages per tap. The next cursor is retained in memory;
     * no video bodies are downloaded and no full-catalog scan is triggered.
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
            message = if (mediaHistoryCursorMessageId == 0L) "Memuat postingan terbaru…" else "Memuat postingan yang lebih lama…"
        )
        var pagesLoaded = 0
        fun finish(message: String) {
            if (requestToken != mediaHistoryRequestToken) return
            mediaHistoryLoading = false
            mutableState.value = mutableState.value.copy(
                isLoadingMedia = false,
                hasMoreMedia = !mediaHistoryExhausted,
                message = message
            )
        }
        fun loadPage() {
            if (requestToken != mediaHistoryRequestToken) return
            if (pagesLoaded >= MAX_HISTORY_PAGES_PER_REQUEST) {
                finish("300 pesan diperiksa pada batch ini. Tekan Muat postingan lebih lama untuk melanjutkan.")
                return
            }
            val cursor = mediaHistoryCursorMessageId
            activeClient.send(TdApi.GetChatHistory(chatId, cursor, if (cursor == 0L) 0 else -1, 100, false)) { result ->
                if (requestToken != mediaHistoryRequestToken) return@send
                when (result) {
                    is TdApi.Messages -> {
                        pagesLoaded++
                        val messages = result.messages
                        if (messages.isEmpty()) {
                            mediaHistoryExhausted = true
                            finish("Tidak ada postingan lebih lama yang dapat diakses.")
                            return@send
                        }
                        val oldestId = messages.minOfOrNull { it.id } ?: 0L
                        if (oldestId <= 0L || oldestId == cursor) {
                            mediaHistoryExhausted = true
                        } else {
                            mediaHistoryCursorMessageId = oldestId
                        }
                        val newMedia = messages.mapNotNull { extractMedia(chatId, it) }
                        if (newMedia.isNotEmpty()) {
                            val merged = (mutableState.value.media + newMedia)
                                .distinctBy { it.messageId }
                                .sortedByDescending { it.createdAt }
                            mutableState.value = mutableState.value.copy(media = merged)
                        }
                        if (mediaHistoryExhausted) {
                            finish("Seluruh postingan yang dapat diakses sudah diperiksa.")
                        } else if (pagesLoaded >= MAX_HISTORY_PAGES_PER_REQUEST) {
                            finish("Batch selesai. Tekan Muat postingan lebih lama untuk melihat postingan berikutnya.")
                        } else {
                            loadPage()
                        }
                    }
                    is TdApi.Error -> finish("Gagal membaca riwayat Telegram: ${result.message}")
                    else -> finish("Telegram tidak mengembalikan riwayat pesan.")
                }
            }
        }
        loadPage()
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
        var loadedPages = 0

        fun finish(failure: String? = null) {
            if (completed) return
            completed = true
            onFinished(failure)
        }

        fun loadPage() {
            if (completed) return
            if (loadedPages >= MAX_HISTORY_PAGES_PER_REQUEST) {
                finish("Batas pemuatan awal tercapai (300 pesan terbaru). Gunakan link postingan tertentu untuk membuka konten yang lebih lama.")
                return
            }
            activeClient.send(TdApi.GetChatHistory(chatId, cursorMessageId, if (cursorMessageId == 0L) 0 else -1, 100, false)) { result ->
                when (result) {
                    is TdApi.Messages -> {
                        loadedPages++
                        val messages = result.messages
                        if (messages.isEmpty()) {
                            finish()
                            return@send
                        }
                        val page = messages.mapNotNull { extractMedia(chatId, it) }
                        val oldestId = messages.minOfOrNull { it.id } ?: 0L
                        val reachedEnd = oldestId <= 0L || oldestId == cursorMessageId
                        val acknowledged = java.util.concurrent.atomic.AtomicBoolean(false)
                        val acknowledge = {
                            if (acknowledged.compareAndSet(false, true) && !completed) {
                                if (reachedEnd) finish() else {
                                    cursorMessageId = oldestId
                                    loadPage()
                                }
                            }
                        }
                        if (page.isEmpty()) acknowledge() else onPage(page, acknowledge)
                    }
                    is TdApi.Error -> finish("Gagal membaca riwayat Telegram: ${result.message}")
                    else -> finish("Telegram tidak mengembalikan riwayat pesan.")
                }
            }
        }
        loadPage()
    }

    fun downloadChatPhoto(chatId: Long, onFinished: (String?) -> Unit) {
        val chat = mutableState.value.chats.firstOrNull { it.id == chatId }
        val fileId = chat?.photoFileId ?: 0
        if (fileId <= 0) {
            onFinished(null)
            return
        }
        if (!registerDownloadCallback(fileId, onFinished)) {
            onFinished(null)
            return
        }
        client?.send(TdApi.DownloadFile(fileId, 16, 0L, 0L, true)) { result ->
            when (result) {
                is TdApi.File -> {
                    val local = result.local
                    if (local.isDownloadingCompleted && local.path.isNotBlank()) {
                        completeDownload(fileId, local.path)
                    }
                }
                is TdApi.Error -> completeDownload(fileId, null)
            }
        } ?: run {
            completeDownload(fileId, null)
        }
    }

    fun downloadMedia(media: TelegramMedia, onFinished: (String?) -> Unit) {
        val activeClient = client ?: run { onFinished(null); return }
        if (!registerDownloadCallback(media.fileId, onFinished)) {
            onFinished(null)
            return
        }
        activeClient.send(TdApi.DownloadFile(media.fileId, 32, 0L, 0L, true), { result ->
            when (result) {
                is TdApi.File -> {
                    val local = result.local
                    if (local.isDownloadingCompleted && local.path.isNotBlank()) {
                        completeDownload(media.fileId, local.path)
                    }
                    // Otherwise UpdateFile completes the callback when TDLib finishes downloading.
                }
                is TdApi.Error -> {
                    completeDownload(media.fileId, null)
                    mutableState.value = mutableState.value.copy(message = "Unduhan Telegram gagal: ${result.message}")
                }
            }
        })
    }

    /**
     * TDLib byte-range requests used by Media3. A request completes only after the
     * requested range is available, so the player never needs to download the full file.
     */
    fun getFileBlocking(fileId: Int): TdApi.File = sendBlocking(TdApi.GetFile(fileId))

    fun downloadFileRangeBlocking(fileId: Int, offset: Long, limit: Long): TdApi.File {
        if (cacheCleanupInProgress) throw java.io.IOException("Cache Telegram sedang dibersihkan.")
        require(fileId > 0 && offset >= 0L && limit > 0L) { "Rentang file Telegram tidak valid." }

        // TDLib can retain a completed-file record after its disposable cache file
        // has been evicted. Delete only that stale local record, then request the range.
        val current = getFileBlocking(fileId)
        val localPath = current.local.path
        if (current.local.isDownloadingCompleted) {
            val localFile = localPath.takeIf { it.isNotBlank() }?.let(::File)
            val stale = localFile == null || !localFile.isFile ||
                (current.size > 0L && localFile.length() < current.size)
            if (stale) sendBlockingOk(TdApi.DeleteFile(fileId))
        }

        latestFileUpdates.remove(fileId)
        val requested = sendBlocking(TdApi.DownloadFile(fileId, 32, offset, limit, true))
        return awaitFileRange(fileId, offset, limit, requested)
    }

    /**
     * DownloadFile acknowledges the request, not necessarily the bytes. Wait for
     * UpdateFile until the requested offset has at least some readable data.
     * Media3 asks for the next chunk again after consuming this contiguous prefix.
     */
    private fun awaitFileRange(fileId: Int, offset: Long, limit: Long, initial: TdApi.File): TdApi.File {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        var latest = initial
        while (true) {
            latestFileUpdates[fileId]?.let { latest = it }
            val local = latest.local
            val path = local.path.takeIf(String::isNotBlank)?.let(::File)
            val prefixEnd = local.downloadOffset + local.downloadedPrefixSize
            val hasRequestedBytes = path?.isFile == true &&
                offset >= local.downloadOffset &&
                offset < prefixEnd &&
                runCatching { path.length() > offset }.getOrDefault(false)
            if (hasRequestedBytes || local.isDownloadingCompleted) return latest
            if (cacheCleanupInProgress) throw java.io.IOException("Cache Telegram sedang dibersihkan.")
            if (System.nanoTime() >= deadline) {
                throw java.io.IOException("Telegram belum menyediakan data pada byte $offset setelah 45 detik.")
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
            is TdApi.Error -> throw java.io.IOException("Telegram: ${result.message}")
            else -> throw java.io.IOException("Respons file Telegram tidak valid.")
        }
    }

    /** Download only Telegram's small preview image, never the corresponding video. */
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
        // Multiple visible cards can request the same poster during recomposition.
        // Keep one TDLib download and fan its result out to every waiting callback.
        if (!thumbnailDownloadsInFlight.add(fileId)) return
        activeClient.send(TdApi.DownloadFile(fileId, 8, 0L, 0L, true)) { result ->
            when (result) {
                is TdApi.File -> {
                    if (result.local.isDownloadingCompleted && result.local.path.isNotBlank()) {
                        completeDownload(fileId, result.local.path)
                    }
                }
                is TdApi.Error -> completeDownload(fileId, null)
            }
        }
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

    /** Remove TDLib's downloaded local copy after it has been placed in NSiO's bounded cache. */
    fun deleteDownloadedFile(fileId: Int) {
        if (fileId <= 0) return
        client?.send(TdApi.DeleteFile(fileId)) { result ->
            if (result is TdApi.Error) {
                android.util.Log.w("NSiO.Telegram", "TDLib local file cleanup failed: ${result.message}")
            }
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
                if (chat.lastMessage != null && chat.id !in verifiedBotChats && botInteractionChecksInFlight.add(chat.id)) {
                    val activeClient = client
                    if (activeClient == null) { botInteractionChecksInFlight.remove(chat.id); return }
                    activeClient.send(TdApi.GetUser(type.userId)) { userResult ->
                        if (userResult is TdApi.User && userResult.type is TdApi.UserTypeBot) {
                            // Verify a real outgoing message in a bounded metadata-only history window.
                            activeClient.send(TdApi.GetChatHistory(chat.id, 0L, 0, 50, false)) { historyResult ->
                                botInteractionChecksInFlight.remove(chat.id)
                                if (client === activeClient && historyResult is TdApi.Messages && historyResult.messages.any { it.isOutgoing }) {
                                    verifiedBotChats.add(chat.id)
                                    activeClient.send(TdApi.GetChat(chat.id)) { chatResult ->
                                        if (chatResult is TdApi.Chat) publishEligibleChat(chatResult, "Bot")
                                    }
                                }
                            }
                        } else botInteractionChecksInFlight.remove(chat.id)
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
            if (cacheCleanupInProgress) return@synchronized false
            downloadCallbacks.computeIfAbsent(fileId) { CopyOnWriteArrayList() }.add(callback)
            true
        }

    private fun completeDownload(fileId: Int, path: String?) {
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

    /** Close TDLib before any account files are removed. */
    @Synchronized
    fun closeForAccountReset(onClosed: (Boolean) -> Unit) {
        if (clientClosing) { onClosed(false); return }
        val activeClient = client
        if (activeClient == null) { onClosed(true); return }
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeout = Runnable { if (completed.compareAndSet(false, true)) onClosed(false) }
        initializationHandler.postDelayed(timeout, 25_000L)
        mutableState.value = mutableState.value.copy(isLoadingChats = true, message = "Mengakhiri sesi Telegram lain sebelum reset…")
        val finishAfterTdlibClosed = {
            initializationHandler.removeCallbacks(timeout)
            if (completed.compareAndSet(false, true)) onClosed(true)
        }
        // Also handle TDLib revoking this client while terminating other sessions.
        pendingLifecycleCloseCallback = finishAfterTdlibClosed
        // Revoke other active Telegram sessions, then log out this NSiO session.
        activeClient.send(TdApi.TerminateAllOtherSessions()) { terminateResult ->
            val terminateWarning = (terminateResult as? TdApi.Error)?.let {
                "Telegram gagal mengakhiri sesi lain (${it.code}): ${it.message}. "
            }.orEmpty()
            pendingAccountResetNotice = terminateWarning
            mutableState.value = mutableState.value.copy(message = terminateWarning + "Mengakhiri sesi Telegram NSiO…")
            activeClient.send(TdApi.LogOut()) { logoutResult ->
                val logoutWarning = (logoutResult as? TdApi.Error)?.let {
                    "Logout cloud Telegram gagal (${it.code}): ${it.message}. Data lokal tetap akan ditutup dan direset; periksa sesi Telegram dari perangkat lain. "
                }.orEmpty()
                pendingAccountResetNotice = terminateWarning + logoutWarning
                mutableState.value = mutableState.value.copy(message = pendingAccountResetNotice + "Menutup database TDLib lokal…")
                synchronized(this) {
                    if (completed.get()) return@synchronized
                    if (client !== activeClient) {
                        initializationHandler.removeCallbacks(timeout)
                        if (completed.compareAndSet(false, true)) onClosed(true)
                        return@synchronized
                    }
                    closeClientForLifecycle(allowRecoveryOnFailure = false, onClosed = {
                        initializationHandler.removeCallbacks(timeout)
                        if (completed.compareAndSet(false, true)) onClosed(true)
                    })
                }
            }
        }
    }

    /** Clear in-memory account references after the persistent data reset succeeds. */
    @Synchronized
    fun completeAccountReset() {
        downloadCallbacks.clear()
        thumbnailDownloadsInFlight.clear()
        botInteractionChecksInFlight.clear()
        verifiedBotChats.clear()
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
