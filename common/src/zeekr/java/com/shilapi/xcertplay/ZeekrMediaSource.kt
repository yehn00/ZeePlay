package com.shilapi.xcertplay

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Optional car media-center bridge, owned by one connected CarPlay controller. */
internal class ZeekrMediaSource(
    private val context: Context,
    private val send: (Int) -> Boolean,
    workerHandler: Handler? = null,
) : VehicleMediaSource {
    private data class Snapshot(val info: CarPlayNowPlaying = CarPlayNowPlaying(), val artwork: Bitmap? = null,
        val positionAt: Long = SystemClock.elapsedRealtime())
    private data class Publication(val info: CarPlayNowPlaying = CarPlayNowPlaying(), val artwork: Uri? = null,
        val positionAt: Long = SystemClock.elapsedRealtime(), val lyrics: ZeekrTimedLyrics = ZeekrTimedLyrics.EMPTY)
    @Volatile private var snapshot = Snapshot()
    @Volatile private var closed = false
    private val publishQueued = AtomicBoolean()
    private val workerDelegate = lazy { workerHandler ?: Handler(thread.looper) }
    private val worker by workerDelegate
    @Volatile private var bound = false // changed on main; read when metadata arrives
    private val main = Handler(android.os.Looper.getMainLooper())
    @Volatile private var directBound = false // changed on main; read when metadata arrives
    private var directAttempted = false // at most once per CarPlay session
    private var coreAttempted = false // fallback attempt to CoreService
    private var router: IBinder? = null // worker only
    private var routerDescriptor = ZeekrMediaProtocol.CORE
    private var core: IBinder? = null // worker only, including the fields below
    private var serviceListener: IBinder? = null
    private var media: IBinder? = null
    private var mediaPart: IBinder? = null
    private var token: IBinder? = null
    @Volatile private var epoch = 0
    @Volatile private var registrationOwner: Any? = null
    private var registered = false
    private var registrationAttempts = 0
    private var registrationDeadline: Runnable? = null
    private var initAttempts = 0
    private var initOutstanding = false
    private var initRetry: Runnable? = null
    private var initDeadline: Runnable? = null
    private var previous: Snapshot? = null
    private var publishedLyrics = ""
    private var publishedLine = ""
    private var routedProgressRefused = false
    private var publishRetry: Runnable? = null
    private var cover: Bitmap? = null
    @Volatile private var publication = Publication()
    private var coverUri: Uri? = null
    private val covers = ArrayDeque<Uri>()
    private val coverFiles = ArrayDeque<File>()
    private val autoSelect = ZeekrInteractionSettings.autoSelect(context)
    private val controlsEnabled = ZeekrInteractionSettings.controlsEnabled(context)
    private val lyricsEnabled = ZeekrInteractionSettings.lyricsEnabled(context)
    private val lyrics = lazy {
        if (lyricsEnabled) ZeekrMediaLyrics(context, worker, ::queuePublish) else null
    }
    private var yielded = false
    private var lastAutoSelectionWasPlaying = false
    private var lastFocusState: String? = null
    private val folder = File(context.cacheDir, "zeekr-artwork/${UUID.randomUUID()}")
    /**
     * Hold the media-center focus on a steady 1 s tick, independent of the CarPlay now-playing
     * "playing" flag (which can stay false while audio streams). Mirrors the working media bridge,
     * which holds focus from the start and re-acquires continuously; [ensureFocusHeld] no-ops when we
     * already own the source or the car revoked it ([yielded]).
     */
    private val focusTick = object : Runnable {
        override fun run() {
            if (closed || token == null || media == null) return
            safely("focus-hold") { ensureFocusHeld() }
            if (!closed && token != null && media != null) worker.postDelayed(this, 1000L)
        }
    }
    private val progressTick = object : Runnable {
        override fun run() {
            if (closed || token == null || media == null || !snapshot.info.playing) return
            safely("progress") {
                pushProgress()
                publishPlaybackDetails(metadataChanged = false)
            }
            worker.postDelayed(this, 1000L)
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            note("CoreService connected")
            worker.post {
                if (!closed && !(routerDescriptor == ZeekrMediaProtocol.SUPPORT && router != null)) initialize(service)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            note("CoreService disconnected")
            worker.post { if (!closed && routerDescriptor == ZeekrMediaProtocol.CORE) invalidate() }
        }
        override fun onBindingDied(name: ComponentName) {
            stopBinding()
            if (!closed && !directBound) {
                coreAttempted = false
                startCore()
            }
        }
        override fun onNullBinding(name: ComponentName) {
            note("CoreService returned null binding"); stopBinding(); startDirect()
        }
    }

    private val directConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            worker.post {
                if (closed) return@post
                if (routerDescriptor == ZeekrMediaProtocol.CORE && token != null && media != null) {
                    note("CoreService recovered before fallback connected")
                    main.post { stopDirectBinding() }
                    return@post
                }
                safely("direct media interface") {
                    if (service.interfaceDescriptor != ZeekrMediaProtocol.SUPPORT) {
                        note("direct media interface unsupported")
                        main.post { stopDirectBinding(); startCore() }
                        return@safely
                    }
                    // Retire the CoreService generation before accepting direct callbacks.
                    removeCoreListener()
                    invalidate()
                    router = service
                    routerDescriptor = ZeekrMediaProtocol.SUPPORT
                    note("direct media support connected")
                    register(epoch)
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            note("direct media service disconnected")
            worker.post { if (!closed && routerDescriptor == ZeekrMediaProtocol.SUPPORT) invalidate() }
        }
        override fun onBindingDied(name: ComponentName) {
            note("direct media binding died; reconnect CarPlay to retry")
            stopDirectBinding()
            worker.post { if (!closed && routerDescriptor == ZeekrMediaProtocol.SUPPORT) invalidate() }
        }
        override fun onNullBinding(name: ComponentName) {
            note("direct media returned null binding")
            stopDirectBinding()
            startCore()
        }
    }

    private fun startDirect() {
        main.post {
            if (closed || directAttempted || directBound) return@post
            directAttempted = true
            val intent = Intent("ecarx.xsf.ZEEKR_MEDIA_CENTER_SERVICE").setPackage("com.zeekr.mediacenter")
            directBound = runCatching {
                context.packageManager.resolveService(intent, 0) != null &&
                    context.bindService(intent, directConnection, Context.BIND_AUTO_CREATE)
            }.onFailure { note("direct media bind failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
            note(if (directBound) "binding direct media support" else "direct media support unavailable")
        }
    }

    private fun startCore() {
        if (closed || bound || coreAttempted) return
        coreAttempted = true
        val intent = Intent().setComponent(COMPONENT)
        bound = runCatching {
            context.packageManager.resolveService(intent, 0) != null &&
                context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }
            .onFailure { note("bind failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
        note(if (bound) "binding CoreService" else "CoreService unavailable")
    }

    private fun stopDirectBinding() {
        if (directBound) { runCatching { context.unbindService(directConnection) }; directBound = false }
    }

    private fun removeCoreListener() {
        val service = core ?: return
        val listener = serviceListener ?: return
        safely("remove listener") {
            ZeekrMediaProtocol.command(service, ZeekrMediaProtocol.CORE, 3) { it.writeStrongBinder(listener) }
        }
    }

    fun start() {
        if (closed || bound || directBound) return
        if (!directAttempted) {
            directAttempted = true
            val intent = Intent("ecarx.xsf.ZEEKR_MEDIA_CENTER_SERVICE").setPackage("com.zeekr.mediacenter")
            directBound = runCatching {
                context.packageManager.resolveService(intent, 0) != null &&
                    context.bindService(intent, directConnection, Context.BIND_AUTO_CREATE)
            }.onFailure { note("direct media bind failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
            if (directBound) {
                note("binding direct media support")
                return
            }
            note("direct media support unavailable; falling back to CoreService")
        }
        startCore()
    }

    override fun update(info: CarPlayNowPlaying, artwork: Bitmap?) {
        if (closed) return
        val old = snapshot
        val anchor = if (old.info.elapsedMillis != info.elapsedMillis || old.info.playing != info.playing ||
            old.info.title != info.title || old.info.artist != info.artist || old.info.sourceApp != info.sourceApp)
            SystemClock.elapsedRealtime() else old.positionAt
        if (old.info.playing != info.playing) note("nowplaying playing=${info.playing}")
        snapshot = Snapshot(info, artwork, anchor)
        if (bound || directBound) queuePublish()
    }

    override fun close() {
        closed = true // Old Binder callbacks stop forwarding controls immediately.
        stopBinding()
        stopDirectBinding()
        if (!workerDelegate.isInitialized()) return
        worker.post {
            if (lyrics.isInitialized()) lyrics.value?.close()
            val oldToken = token
            val oldMedia = media
            val oldCore = core
            val oldRouter = router
            val oldRouterDescriptor = routerDescriptor
            val oldListener = serviceListener
            invalidate() // also deletes the desktop startup entry
            if (oldRouter != null && oldToken != null) safely("clear foreground") {
                ZeekrMediaProtocol.route(
                    oldRouter,
                    "mediaCenterSetIsForeground",
                    ZeekrMediaProtocol.setIsForegroundMessage(context.packageName, false),
                    oldToken,
                    oldRouterDescriptor,
                )
            }
            if (oldMedia != null && oldToken != null) safely("clear playback") {
                ZeekrMediaProtocol.command(oldMedia, ZeekrMediaProtocol.MEDIA, 7) {
                    it.writeStrongBinder(oldToken); it.writeStrongBinder(playbackInfo)
                }
            }
            if (oldToken != null && oldMedia != null) safely("unregister") {
                ZeekrMediaProtocol.command(oldMedia, ZeekrMediaProtocol.MEDIA, 5) { it.writeStrongBinder(oldToken) }
            }
            if (oldCore != null && oldListener != null) safely("remove listener") {
                ZeekrMediaProtocol.command(oldCore, ZeekrMediaProtocol.CORE, 3) { it.writeStrongBinder(oldListener) }
            }
            covers.forEach { context.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            folder.deleteRecursively()
        }
    }

    override fun deactivate() { closed = true }

    override fun select(source: Int, display: Int): Boolean =
        (source == ZeekrMediaProtocol.SOURCE || source == ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC) &&
            display == 0 && control(epoch, CarPlayMediaButton.PLAY)

    private fun stopBinding() {
        if (bound) { runCatching { context.unbindService(connection) }; bound = false }
    }

    private fun invalidate() {
        val oldPart = mediaPart
        val oldToken = token
        if (oldPart != null && oldToken != null) safely("delete startup") { deleteStartup(oldPart, oldToken) }
        worker.removeCallbacks(progressTick)
        worker.removeCallbacks(focusTick)
        publishRetry?.let(worker::removeCallbacks)
        publishRetry = null
        cancelInitWait()
        cancelRegistrationDeadline()
        registrationAttempts = 0
        initAttempts = 0
        initOutstanding = false
        epoch++
        registered = false
        registrationOwner = null
        router = null
        core = null
        serviceListener = null
        media = null
        mediaPart = null
        token = null
        previous = null
        routedProgressRefused = false
        lastAutoSelectionWasPlaying = false
        yielded = false
    }

    private fun initialize(service: IBinder) = safely("initialize") {
        invalidate()
        core = service
        router = service
        routerDescriptor = ZeekrMediaProtocol.CORE
        val generation = epoch
        val listener = ZeekrCallbackBinder(ZeekrMediaProtocol.SERVICE_CALLBACK) { code, data, reply ->
            when (code) {
                1 -> {
                    val name = data.readString()
                    worker.post {
                        if (valid(generation) && name == "mediacenter") {
                            cancelInitWait()
                            initOutstanding = false
                            initAttempts = 0
                            note("media service ready")
                            register(generation)
                        }
                    }
                }
                2 -> {
                    val name = data.readString()
                    val reason = data.readInt()
                    worker.post {
                        if (valid(generation) && name == "mediacenter") {
                            registrationOwner = null
                            cancelRegistrationDeadline()
                            registrationAttempts = 0
                            val oldPart = mediaPart; val oldToken = token
                            if (oldPart != null && oldToken != null) safely("delete startup") {
                                deleteStartup(oldPart, oldToken)
                            }
                            mediaPart = null
                            registered = false; token = null; media = null; previous = null
                            routedProgressRefused = false
                            lastAutoSelectionWasPlaying = false
                            yielded = false
                            worker.removeCallbacks(progressTick)
                            worker.removeCallbacks(focusTick)
                            initDeadline?.let { worker.removeCallbacks(it) }
                            initDeadline = null
                            initOutstanding = false
                            note("media service disconnected reason=$reason")
                            if (reason == 305) startDirect()
                            else if (reason in setOf(304, 312, 317)) retryInit(generation)
                        }
                    }
                }
                3 -> {
                    val names = data.createStringArrayList().orEmpty()
                    worker.post {
                        if (valid(generation)) note("available services count=${names.size} media=${"mediacenter" in names}")
                        if (valid(generation) && "mediacenter" in names) initMedia(service)
                    }
                }
                else -> return@ZeekrCallbackBinder false
            }
            reply?.writeNoException()
            true
        }
        serviceListener = listener
        ZeekrMediaProtocol.command(service, ZeekrMediaProtocol.CORE, 2) { it.writeStrongBinder(listener) }
        initMedia(service)
    }

    private fun initMedia(service: IBinder) = safely("init mediacenter") {
        if (closed || registered || initOutstanding || core !== service) return@safely
        if (initAttempts >= 3) { note("media init retries exhausted"); startDirect(); return@safely }
        initOutstanding = true
        initAttempts++
        note("media init attempt=$initAttempts")
        val generation = epoch
        val deadline = Runnable {
            if (valid(generation) && initOutstanding) {
                initOutstanding = false
                note("media init readiness timed out")
                retryInit(generation)
            }
        }
        initDeadline = deadline
        worker.postDelayed(deadline, 5000L)
        ZeekrMediaProtocol.command(service, ZeekrMediaProtocol.CORE, 1) { it.writeStringArray(arrayOf("mediacenter")) }
    }

    private fun retryInit(generation: Int) {
        if (initRetry != null) return
        if (initAttempts >= 3) { note("media init retries exhausted"); startDirect(); return }
        val retry = Runnable {
            initRetry = null
            if (valid(generation)) core?.let(::initMedia)
        }
        initRetry = retry
        worker.postDelayed(retry, 2000L)
    }

    private fun cancelInitWait() {
        initRetry?.let { worker.removeCallbacks(it) }
        initDeadline?.let { worker.removeCallbacks(it) }
        initRetry = null
        initDeadline = null
    }

    private fun valid(generation: Int) = !closed && epoch == generation

    private fun cancelRegistrationDeadline() {
        registrationDeadline?.let(worker::removeCallbacks)
        registrationDeadline = null
    }

    private fun register(generation: Int): Unit = safely("register") {
        if (registered || registrationAttempts >= 3) return@safely
        val service = router ?: return@safely
        registered = true
        registrationAttempts++
        val owner = Any().also { registrationOwner = it }
        fun current() = valid(generation) && registrationOwner === owner
        val newToken = java.util.concurrent.atomic.AtomicReference<IBinder?>()
        var newMedia: IBinder? = null
        var completed = false
        val deadline = Runnable {
            if (current()) {
                registrationDeadline = null
                registrationOwner = null
                registered = false
                note("registration incomplete attempt=$registrationAttempts")
                if (registrationAttempts < 3) register(generation)
                else if (routerDescriptor == ZeekrMediaProtocol.CORE) startDirect()
            }
        }
        registrationDeadline = deadline
        worker.postDelayed(deadline, 5_000L)
        fun complete() {
            if (completed) return
            val receivedToken = newToken.get() ?: return
            val receivedMedia = newMedia ?: return
            completed = true
            if (current()) {
                cancelRegistrationDeadline()
                token = receivedToken
                media = receivedMedia
                ready()
            } else {
                // Firmware can reuse the same token while a replacement registration is pending.
                if (!closed && registrationOwner != null && token == null) return
                if (token != receivedToken || media != receivedMedia) safely("discard stale registration") {
                    ZeekrMediaProtocol.command(receivedMedia, ZeekrMediaProtocol.MEDIA, 5) { it.writeStrongBinder(receivedToken) }
                }
            }
        }
        val music = createZeekrMusicClient(
            packageName = context.packageName,
            active = { current() },
            info = { playbackInfo },
            progress = { val current = snapshot; position(current.info, current.positionAt) },
            command = { command -> current() && control(generation, command) },
            focusLost = {
                worker.post {
                    if (current()) {
                        yielded = true
                        if (snapshot.info.playing) control(generation, CarPlayMediaButton.PAUSE)
                    }
                }
            },
            log = ::note,
        )
        val tokenReceiver = ZeekrCallbackBinder(ZeekrMediaProtocol.TOKEN_CALLBACK) { code, data, reply ->
            if (code != 1) return@ZeekrCallbackBinder false
            val received = data.readStrongBinder()
            worker.post {
                if (current()) note("registration token received present=${received != null}")
                newToken.set(received)
                complete()
            }
            reply?.writeNoException()
            true
        }
        val registration = ZeekrCallbackBinder(ZeekrMediaProtocol.REGISTER_CALLBACK) { code, _, reply ->
            if (code !in 1..2) return@ZeekrCallbackBinder false
            reply?.writeNoException()
            reply?.writeStrongBinder(if (code == 1) tokenReceiver else music)
            true
        }
        // SDK uses the package plus Android user ID when running under a secondary user.
        val user = Process.myUid() / 100000
        val packageName = if (user == 0) context.packageName else "${context.packageName}:$user"
        val status = ZeekrMediaProtocol.route(service, "mediaCenterRegisterMusicNew", packageName, registration, routerDescriptor)
        if (status != 200) {
            note("registration rejected code=$status")
            return@safely
        }
        val extension = createZeekrSelectionEndpoint { source, display ->
            current() &&
                (source == ZeekrMediaProtocol.SOURCE || source == ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC) &&
                display == 0 && control(generation, CarPlayMediaButton.PLAY)
        }
        safely("extension registration") {
            val extensionStatus = ZeekrMediaProtocol.route(service, "mediaCenterRegisterExtMediaClient", packageName, extension, routerDescriptor)
            note("extension registration code=$extensionStatus")
        }
        val mediaReceiver = ZeekrCallbackBinder(ZeekrMediaProtocol.MEDIA_CALLBACK) { code, data, reply ->
            when (code) {
                2 -> {
                    val received = data.readStrongBinder()
                    worker.post {
                        if (current()) note("media Binder received present=${received != null}")
                        newMedia = received
                        complete()
                    }
                    reply?.writeNoException()
                }
                1 -> { reply?.writeNoException(); reply?.writeStrongBinder(newToken.get()) }
                else -> return@ZeekrCallbackBinder false
            }
            true
        }
        val mediaStatus = ZeekrMediaProtocol.route(service, "mediaCenterUpdateMediaContentNew", "", mediaReceiver, routerDescriptor)
        note("registration accepted; media service code=$mediaStatus; awaiting token")
    }

    private fun ready() = safely("publish source") {
        if (token == null || media == null) return@safely
        val sourceTypes = intArrayOf(ZeekrMediaProtocol.SOURCE, ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC)
        safely("register source") {
            mediaCommand(8) { it.writeIntArray(sourceTypes) }
        }
        safely("register source types") {
            mediaCommand(32) { it.writeIntArray(sourceTypes) }
        }
        val service = router
        val identity = token
        if (service != null && identity != null) {
            safely("route source types") {
                ZeekrMediaProtocol.route(
                    service,
                    "mediaCenterUpdateSourceTypeList",
                    ZeekrMediaProtocol.sourceTypeMessage(ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC),
                    identity,
                    routerDescriptor,
                )
            }
            safely("route media part register") {
                ZeekrMediaProtocol.route(
                    service,
                    "mediaCenterMediaPartRegister",
                    ZeekrMediaProtocol.stringMessage(
                        """{"mediaContentTypeList":[6],"packageName":"${context.packageName}","sourceType":6}"""
                    ),
                    identity,
                    routerDescriptor,
                )
            }
        }
        note("source registered source=${ZeekrMediaProtocol.SOURCE},${ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC}")
        acquireMediaPart()
        // Registration must republish the last snapshot, even if auto-selection is disabled.
        worker.removeCallbacks(focusTick)
        if (autoSelect) worker.postDelayed(focusTick, 1000L)
        publishWithRetry()
    }

    /**
     * Desktop media card: ask the media center for its MediaPart API, then register a startup
     * entry (launch PendingIntent) so the card can appear and open CarPlay. Failure is non-fatal;
     * ordinary playback publishing does not depend on it.
     */
    private fun acquireMediaPart() = safely("acquire media part") {
        val service = router ?: return@safely
        val generation = epoch
        val owner = registrationOwner
        val callback = ZeekrCallbackBinder(ZeekrMediaProtocol.PART_CALLBACK) { code, data, reply ->
            if (code != 1) return@ZeekrCallbackBinder false
            val part = data.readStrongBinder()
            reply?.writeNoException()
            if (part != null) worker.post {
                if (valid(generation) && registrationOwner === owner) safely("desktop startup") {
                    val identity = token ?: return@safely
                    mediaPart = part // assign first: a rejected/odd reply must not leak the entry
                    updateStartup(part, identity)
                    note("desktop-startup-registered")
                }
            }
            true
        }
        // Parameter is a protobuf message with field 1 = empty string, as the SDK sends it.
        val status = ZeekrMediaProtocol.route(service, "mediaCenterUpdateMediaPart",
            byteArrayOf(10, 0), callback, routerDescriptor)
        note("media part request code=$status")
    }

    private fun updateStartup(part: IBinder, identity: IBinder) {
        val accepted = ZeekrMediaProtocol.call(part, ZeekrMediaProtocol.MEDIA_PART, 3, {
            it.writeStrongBinder(identity)
            it.writeInt(1)
            launchPendingIntent(0).writeToParcel(it, 0)
            it.writeInt(0)
        }) { it.readInt() != 0 }
        check(accepted) { "updateStartup rejected" }
    }

    private fun deleteStartup(part: IBinder, identity: IBinder) {
        val accepted = ZeekrMediaProtocol.call(part, ZeekrMediaProtocol.MEDIA_PART, 5, {
            it.writeStrongBinder(identity)
        }) { it.readInt() != 0 }
        check(accepted) { "deleteStartup rejected" }
    }

    private fun launchPendingIntent(display: Int): PendingIntent {
        val intent = Intent(context, CarPlayHostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= 26 && display >= 0) launchDisplayId = display
        }
        return PendingIntent.getActivity(context, display, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE, options.toBundle())
    }

    private fun control(generation: Int, command: Int): Boolean {
        if (!valid(generation) || !controlsEnabled) return false
        val owner = registrationOwner
        val sent = send(command)
        if (sent && command == CarPlayMediaButton.PLAY) worker.post {
            if (valid(generation) && registrationOwner === owner) safely("select source") { yielded = false; claimSource() }
        }
        note("control=$command forwarded=$sent")
        return sent
    }

    /** requestPlay(6) assigns the media focus; updateCurrentSourceType(9) then declares us (needs focus). */
    private fun claimSource() {
        mediaCommand(6)
        mediaCommand(9) { it.writeInt(ZeekrMediaProtocol.SOURCE) }
        val service = router ?: return
        val identity = token ?: return
        safely("route request play") {
            ZeekrMediaProtocol.route(service, "mediaCenterRequestPlay", null, identity, routerDescriptor)
        }
        safely("route current source type") {
            ZeekrMediaProtocol.route(
                service,
                "mediaCenterUpdateCurrentSourceType",
                ZeekrMediaProtocol.sourceTypeMessage(ZeekrMediaProtocol.SOURCE_ONLINE_MUSIC),
                identity,
                routerDescriptor,
            )
        }
        safely("route set foreground") {
            ZeekrMediaProtocol.route(
                service,
                "mediaCenterSetIsForeground",
                ZeekrMediaProtocol.setIsForegroundMessage(context.packageName, true),
                identity,
                routerDescriptor,
            )
        }
    }

    /** Query who the media center currently has selected: self / other / empty. */
    private fun queryFocusState(): String = runCatching {
        val service = media ?: return "unknown"
        val identity = token ?: return "unknown"
        val selected = ZeekrMediaProtocol.call(service, ZeekrMediaProtocol.MEDIA, 44,
            { it.writeStrongBinder(identity) }) { it.readString() }
        when {
            selected.isNullOrEmpty() -> "empty"
            selected == context.packageName || selected.startsWith("${context.packageName}:") -> "self"
            else -> "other"
        }
    }.getOrDefault("unknown")

    /**
     * Recover an empty source after the media center loses its selection. Progress does not
     * override another selected source or an explicit focus-loss callback.
     */
    private fun ensureFocusHeld() {
        if (!autoSelect || yielded) return
        val state = queryFocusState()
        // A known competing source is a driver choice. Only explicit CarPlay Play may override it.
        if (state == "empty") runCatching { claimSource() }
        if (state != lastFocusState) { lastFocusState = state; note("source focus=$state") }
    }

    private fun queuePublish() {
        if (publishQueued.compareAndSet(false, true)) worker.post {
            publishQueued.set(false)
            publishWithRetry()
        }
    }

    private fun publishWithRetry() {
        val owner = registrationOwner ?: return
        try {
            publish()
            publishRetry?.let(worker::removeCallbacks)
            publishRetry = null
        } catch (error: Exception) {
            note("update failed: ${error.javaClass.simpleName}")
            if (publishRetry != null) return
            val retry = Runnable {
                publishRetry = null
                if (!closed && registrationOwner === owner) safely("retry playback snapshot") { publish() }
            }
            publishRetry = retry
            worker.postDelayed(retry, 400)
        }
    }

    private fun publish() {
        if (closed || token == null || media == null) return
        val next = snapshot
        val startedPlaying = next.info.playing && !lastAutoSelectionWasPlaying
        lastAutoSelectionWasPlaying = next.info.playing
        if (autoSelect && !yielded && startedPlaying) {
            safely("select on playback start") { claimSource() }
        }
        if (next.artwork !== cover) {
            cover = next.artwork
            var pendingFile: File? = null
            coverUri = runCatching { next.artwork?.let { bitmap ->
                folder.mkdirs()
                val file = File(folder, "${UUID.randomUUID()}.jpg").also { pendingFile = it }
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.zeekr-artwork", file)
                covers.addLast(uri)
                coverFiles.addLast(file)
                // Allow an in-flight reader of the previous image, but bound retained files/grants.
                while (covers.size > 2) {
                    context.revokeUriPermission(covers.removeFirst(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    coverFiles.removeFirst().delete()
                }
                uri
            } }.onFailure {
                pendingFile?.delete()
                note("artwork unavailable: ${it.javaClass.simpleName}")
            }.getOrNull()
        }
        val nextLyrics = lyrics.value?.forTrack(next.info) ?: ZeekrTimedLyrics.EMPTY
        val lyricsChanged = publishedLyrics != nextLyrics.text
        publication = Publication(next.info, coverUri, next.positionAt, nextLyrics)
        val old = previous
        val trackChanged = old == null || zeekrTrackId(old.info) != zeekrTrackId(next.info)
        if (trackChanged) publishedLine = ""
        publishPlaybackDetails(metadataChanged = old == null || old.info.copy(elapsedMillis = null) != next.info.copy(elapsedMillis = null) ||
            old.artwork !== next.artwork || lyricsChanged)
        publishedLyrics = nextLyrics.text
        if (old == null || trackChanged || old.positionAt != next.positionAt || old.info.elapsedMillis != next.info.elapsedMillis ||
            lyricsChanged) pushProgress()
        previous = next
        worker.removeCallbacks(progressTick)
        if (next.info.playing) worker.postDelayed(progressTick, 1000L)
    }

    private fun publishPlaybackDetails(metadataChanged: Boolean) {
        val current = publication
        val line = if (lyricsEnabled) current.lyrics.lineAt(position(current.info, current.positionAt)) else ""
        val lineChanged = line != publishedLine
        if (!metadataChanged && !lineChanged) return
        // ZCarPlay refreshes the full playback info before notifying the car of a new lyric line.
        mediaCommand(ZeekrMediaProtocol.TX_UPDATE_PLAYBACK_STATE) { it.writeStrongBinder(playbackInfo) }
        if (lineChanged) {
            if (line.isNotBlank()) mediaCommand(15) { it.writeString(line) }
            publishedLine = line
        }
    }

    private fun pushProgress() {
        val current = publication
        val elapsed = position(current.info, current.positionAt)
        safely("progress transaction") { mediaCommand(ZeekrMediaProtocol.TX_UPDATE_CURRENT_PROGRESS) { it.writeLong(elapsed) } }
        if (!lyricsEnabled || current.info.title.isNullOrBlank()) return
        val service = router ?: return
        val client = token ?: return
        if (!routedProgressRefused) {
            routedProgressRefused = runCatching {
                val status = ZeekrMediaProtocol.route(service, "mediaCenterUpdateCurrentProgress",
                    ZeekrMediaProtocol.progressMessage(elapsed), client, routerDescriptor)
                check(status == 0 || status == 200)
            }.onFailure { note("routed progress unavailable; retaining standard progress transaction") }.isFailure
        }
    }

    private fun position(info: CarPlayNowPlaying, anchor: Long): Long {
        val elapsed = info.elapsedMillis ?: return 0L
        val value = (elapsed + if (info.playing) (SystemClock.elapsedRealtime() - anchor).coerceAtLeast(0L) else 0L).coerceAtLeast(0L)
        return info.durationMillis?.takeIf { it > 0L }?.let { value.coerceAtMost(it) } ?: value
    }

    private fun mediaCommand(code: Int, write: (Parcel) -> Unit = {}) {
        val service = media ?: return
        val identity = token ?: return
        val accepted = ZeekrMediaProtocol.call(service, ZeekrMediaProtocol.MEDIA, code, {
            it.writeStrongBinder(identity); write(it)
        }) {
            when (code) {
                5, ZeekrMediaProtocol.TX_REQUEST_PLAY, 32 -> it.readInt() != 0
                ZeekrMediaProtocol.TX_UPDATE_PLAYBACK_STATE -> it.dataAvail() == 0 || it.readInt() != 0
                8, ZeekrMediaProtocol.TX_UPDATE_CURRENT_SOURCE_TYPE, ZeekrMediaProtocol.TX_UPDATE_CURRENT_PROGRESS, 15 -> true // No result value required after readException().
                ZeekrMediaProtocol.TX_DECLARE_SUPPORT_COLLECT -> it.dataAvail() == 0 || it.readInt() != 0
                else -> error("Unknown media reply contract $code")
            }
        }
        check(accepted) { "Media command $code rejected" }
    }

    private val playbackInfo = createZeekrPlaybackInfo(
        packageName = context.packageName,
        snapshot = {
            val current = publication
            if (closed) CarPlayNowPlaying() else current.info.copy(elapsedMillis = position(current.info, current.positionAt))
        },
        artwork = {
            if (closed) null else publication.artwork?.also { uri ->
                val caller = Binder.getCallingUid()
                val identity = Binder.clearCallingIdentity()
                try {
                    val targets = LinkedHashSet<String>().apply {
                        addAll(context.packageManager.getPackagesForUid(caller).orEmpty())
                        addAll(ARTWORK_CONSUMER_PACKAGES)
                    }
                    targets.forEach { pkg ->
                        runCatching {
                            context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                } finally { Binder.restoreCallingIdentity(identity) }
            }
        },
        launch = { display -> launchPendingIntent(display) },
        available = { !closed },
        lyrics = { publication.lyrics.text },
        lyricLine = {
            val current = publication
            current.lyrics.lineAt(position(current.info, current.positionAt))
        },
        positionMillis = {
            val current = publication
            position(current.info, current.positionAt)
        },
    )

    private fun safely(operation: String, action: () -> Unit) {
        try { action() } catch (error: Exception) { note("$operation failed: ${error.javaClass.simpleName}") }
    }

    companion object {
        val DIRECT_COMPONENT = ComponentName("com.zeekr.mediacenter", "ecarx.xsf.mediacenter.ZeekrMediaCenterService")
        val ARTWORK_CONSUMER_PACKAGES = listOf(
            "com.zeekr.mediacenter",
            "android",
            "com.android.systemui",
            "com.zeekr.carlauncher",
            "com.zeekr.launcher",
            "com.ecarx.mediacenter",
        )
        val COMPONENT = ComponentName("com.zeekr.coreservice", "com.zeekr.coreservice.CoreService")
        private val thread by lazy { HandlerThread("diplay-zeekr-media").apply { start() } }
        private fun note(message: String) {
            Log.i("DiPlay-ZeekrMedia", message)
            WheelKeyLog.note("Zeekr media: $message")
        }
    }
}

class ZeekrArtworkProvider : FileProvider()
