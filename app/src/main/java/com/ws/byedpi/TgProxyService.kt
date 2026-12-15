
package com.ws.byedpi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Локальный MTProto Proxy для Telegram.
 * Все операции с движком выполняются последовательно на одном worker-потоке.
 */
class TgProxyService : Service() {

    enum class ProxyState {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        FAILED
    }

    companion object {
        @Volatile
        var state: ProxyState = ProxyState.STOPPED
            private set

        val isRunning: Boolean
            get() = state == ProxyState.RUNNING

        val isStarting: Boolean
            get() = state == ProxyState.STARTING

        val isStopping: Boolean
            get() = state == ProxyState.STOPPING

        @Volatile
        var lastError: String? = null
            private set

        @Volatile
        var onStateChanged: (() -> Unit)? = null

        /** Количество подключений с неверным MTProto-секретом за текущий запуск. */
        @Volatile
        var badSecretHits: Int = 0
            private set

        @Volatile
        private var engineRef: TgProxyEngine? = null

        private val logBuf = ArrayDeque<String>()
        private const val CHANNEL_ID = "ws_tg"
        private const val NOTIF_ID = 11
        private const val NOTIF_ERR_ID = 12
        private const val WAKE_MS = 6 * 60 * 60 * 1000L

        fun log(message: String) {
            try {
                Log.i("WSTg", message)
            } catch (_: Throwable) {
            }
            try {
                val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                synchronized(logBuf) {
                    logBuf.addLast("$time $message")
                    while (logBuf.size > 150) logBuf.removeFirst()
                }
            } catch (_: Throwable) {
            }
        }

        fun logText(): String = try {
            synchronized(logBuf) {
                logBuf.joinToString("\n")
            }
        } catch (_: Throwable) {
            ""
        }

        fun stats(): String = try {
            engineRef?.statsLine() ?: ""
        } catch (_: Throwable) {
            ""
        }

        fun statusText(): String = when (state) {
            ProxyState.STARTING -> "Запуск…"
            ProxyState.RUNNING -> "Подключено"
            ProxyState.STOPPING -> "Остановка…"
            ProxyState.FAILED -> "Ошибка запуска"
            ProxyState.STOPPED -> "Отключено"
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestSequence = AtomicLong(0L)
    private val stateLock = Any()
    private val badSecretLock = Any()

    /**
     * Все START/STOP и очистка движка проходят через эту очередь.
     * Это исключает одновременные start()/stop() одного экземпляра ядра.
     */
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WSByeDPI-TelegramProxy").apply { isDaemon = true }
    }

    @Volatile
    private var engine: TgProxyEngine? = null

    /** Экземпляр, который сейчас проходит start() и ещё не стал активным. */
    @Volatile
    private var pendingEngine: TgProxyEngine? = null

    @Volatile
    private var serviceDestroyed = false

    private var wakeLock: PowerManager.WakeLock? = null

    private val wakeRefresh = object : Runnable {
        override fun run() {
            if (!isRunning || serviceDestroyed) return
            try {
                val lock = wakeLock
                if (lock != null) {
                    if (lock.isHeld) lock.release()
                    lock.acquire(WAKE_MS)
                }
            } catch (t: Throwable) {
                log("WakeLock refresh: ${t.javaClass.simpleName}: ${t.message}")
            }
            if (isRunning && !serviceDestroyed) {
                mainHandler.postDelayed(this, WAKE_MS - 60L * 60L * 1000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent == null) {
                // START_STICKY: Android восстановил службу после системного завершения.
                if (TgConfig.wantRunning(this)) {
                    log("Служба восстановлена системой, запускаю прокси заново")
                    requestStart(startId, "Перезапуск…", force = true)
                } else {
                    mainHandler.post {
                        try {
                            leaveForeground()
                            stopSelfResult(startId)
                        } catch (_: Throwable) {
                        }
                    }
                }
                return START_STICKY
            }

            when (intent.action) {
                "START" -> requestStart(startId, "Запуск…")
                "STOP" -> requestStop(startId)
                else -> log("Неизвестная команда службы: ${intent.action}")
            }
        } catch (t: Throwable) {
            log("onStartCommand: ${Log.getStackTraceString(t)}")
            try {
                synchronized(stateLock) {
                    if (!serviceDestroyed) {
                        state = ProxyState.FAILED
                        lastError = "Ошибка службы: ${t.javaClass.simpleName}"
                        notifyState()
                    }
                }
                mainHandler.post {
                    try {
                        leaveForeground()
                        stopSelfResult(startId)
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return START_STICKY
    }

    /** Запрос START фиксирует новое состояние до постановки задачи в очередь. */
    private fun requestStart(
        startId: Int,
        foregroundText: String,
        force: Boolean = false
    ) {
        val token = ••• {
            if (serviceDestroyed) return
            if (!force &&
                (state == ProxyState.RUNNING || state == ProxyState.STARTING)
            ) {
                notifyState()
                return
            }

            val newToken = •••
            TgConfig.setWantRunning(this, true)
            state = ProxyState.STARTING
            lastError = null
            badSecretHits = 0
            notifyState()
            newToken
        }

        if (!enterForeground(foregroundText)) {
            val message =
                "Android не разрешил запустить фоновую службу. Проверь разрешения приложения и уведомления."

            val accepted = synchronized(stateLock) {
                if (serviceDestroyed || requestSequence.get() != token) {
                    false
                } else {
                    TgConfig.setWantRunning(this, false)
                    lastError = message
                    state = ProxyState.FAILED
                    notifyState()
                    true
                }
            }

            if (accepted) {
                log("$message (startForeground failed)")
                showError(message)
                leaveForeground()
                stopSelfResult(startId)
            }
            return
        }

        log("START requested (request=$token)")
        enqueueWorker {
            startEngine(token, startId)
        }
    }

    /** STOP инвалидирует незавершённый START, затем очищает ядро в общей очереди. */
    private fun requestStop(startId: Int) {
        val token = ••• {
            if (serviceDestroyed) return

            // Даже повторный STOP получает новый token/startId.
            val newToken = •••
            TgConfig.setWantRunning(this, false)
            lastError = null
            state = ProxyState.STOPPING
            notifyState()
            newToken
        }

        log("STOP requested (request=$token)")
        enqueueWorker {
            stopEngineInternal()

            val stopped = synchronized(stateLock) {
                if (serviceDestroyed || requestSequence.get() != token) {
                    false
                } else {
                    state = ProxyState.STOPPED
                    notifyState()
                    true
                }
            }

            if (stopped) {
                mainHandler.post {
                    // Не останавливаем новую службу, если после STOP пришёл новый START.
                    val stillStopped = synchronized(stateLock) {
                        !serviceDestroyed &&
                            requestSequence.get() == token &&
                            !TgConfig.wantRunning(this)
                    }

                    if (stillStopped) {
                        leaveForeground()
                        stopSelfResult(startId)
                    }
                }
            }
        }
    }

    private fun enqueueWorker(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (t: Throwable) {
                    try {
                        log("Worker exception: ${Log.getStackTraceString(t)}")
                        val token = •••

                        if (isCurrentRequest(token)) {
                            failStart(
                                token,
                                0,
                                "Ошибка локального прокси: ${t.javaClass.simpleName}: " +
                                    (t.message ?: "без описания")
                            )
                        } else {
                            // Даже при отменённой команде освобождаем уже созданные ресурсы.
                            stopEngineInternal()
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            log("Worker rejected task: ${t.javaClass.simpleName}: ${t.message}")
            try {
                synchronized(stateLock) {
                    if (!serviceDestroyed) {
                        state = ProxyState.FAILED
                        lastError = "Очередь управления прокси уже остановлена"
                        notifyState()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun isCurrentRequest(token: ••• Boolean = synchronized(stateLock) {
        !serviceDestroyed &&
            requestSequence.get() == token &&
            TgConfig.wantRunning(this)
    }

    /** Запуск движка. Каждая повторная попытка использует новый объект с новыми executors. */
    private fun startEngine(token: •••, startId: Int) {
        stopEngineInternal()
        if (!isCurrentRequest(token)) return

        val host = TgConfig.host(this)
        val port = TgConfig.port(this)
        val secretHex = TgConfig.secret(this)

        try {
            val secretBytes = ByteArray(16) { index ->
                secretHex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }

            var startedEngine: TgProxyEngine? = null
            var lastFailure: Throwable? = null

            for (attempt in 1..3) {
                if (!isCurrentRequest(token)) return

                val candidate = TgProxyEngine(
                    host,
                    port,
                    secretBytes,
                    TgConfig.cf(this),
                    TgConfig.parseDomains(TgConfig.cfDomains(this)),
                    TgConfig.poolSize(this)
                ) { message -> log(message) }

                candidate.onBadSecret = •••
                    try {
                        if (isCurrentRequest(token)) {
                            synchronized(badSecretLock) {
                                if (isCurrentRequest(token)) badSecretHits += 1
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }

                pendingEngine = candidate
                try {
                    candidate.start()

                    if (!isCurrentRequest(token)) {
                        candidate.stop()
                        if (pendingEngine === candidate) pendingEngine = null
                        return
                    }

                    startedEngine = candidate
                    lastFailure = null
                    break
                } catch (t: Throwable) {
                    lastFailure = t
                    try {
                        candidate.stop()
                    } catch (stopError: Throwable) {
                        log(
                            "Cleanup after failed start: " +
                                "${stopError.javaClass.simpleName}: ${stopError.message}"
                        )
                    }

                    if (pendingEngine === candidate) pendingEngine = null
                    log(
                        "Start attempt $attempt/3 failed: " +
                            "${t.javaClass.simpleName}: ${t.message}"
                    )

                    if (attempt < 3 && isCurrentRequest(token)) {
                        try {
                            Thread.sleep(350L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                }
            }

            val active = startedEngine
            if (active == null) {
                if (isCurrentRequest(token)) {
                    val detail = lastFailure?.let {
                        "${it.javaClass.simpleName}: ${it.message ?: "без описания"}"
                    } ?: "неизвестная ошибка"

                    failStart(
                        token,
                        startId,
                        "Не удалось запустить $host:$port ($detail)"
                    )
                }
                return
            }

            if (!isCurrentRequest(token)) {
                try {
                    active.stop()
                } catch (_: Throwable) {
                }
                if (pendingEngine === active) pendingEngine = null
                return
            }

            // Публикуем активный движок только после успешного bind/start.
            pendingEngine = null
            engine = active
            engineRef = active
            acquireWake()

            val published = synchronized(stateLock) {
                if (
                    serviceDestroyed ||
                    requestSequence.get() != token ||
                    !TgConfig.wantRunning(this)
                ) {
                    false
                } else {
                    state = ProxyState.RUNNING
                    notifyState()
                    true
                }
            }

            if (!published) {
                stopEngineInternal()
                return
            }

            log("Прокси запущен на $host:$port")
            mainHandler.post {
                val stillCurrent = synchronized(stateLock) {
                    !serviceDestroyed &&
                        requestSequence.get() == token &&
                        state == ProxyState.RUNNING
                }

                if (stillCurrent) {
                    updateNotification("Работает на $host:$port")
                }
            }
        } catch (t: Throwable) {
            if (isCurrentRequest(token)) {
                failStart(
                    token,
                    startId,
                    "Ошибка запуска прокси: ${t.javaClass.simpleName}: " +
                        (t.message ?: "без описания")
                )
            }
        }
    }

    /** Вызывается из worker-потока после окончательного провала START. */
    private fun failStart(token: •••, startId: Int, message: String) {
        val accepted = synchronized(stateLock) {
            if (
                serviceDestroyed ||
                requestSequence.get() != token ||
                !TgConfig.wantRunning(this)
            ) {
                false
            } else {
                TgConfig.setWantRunning(this, false)
                lastError = message
                state = ProxyState.FAILED
                notifyState()
                true
            }
        }

        if (!accepted) return

        stopEngineInternal()
        log(message)
        showError(message)

        mainHandler.post {
            val stillFailed = synchronized(stateLock) {
                !serviceDestroyed &&
                    requestSequence.get() == token &&
                    state == ProxyState.FAILED &&
                    !TgConfig.wantRunning(this)
            }

            if (stillFailed) {
                leaveForeground()
                if (startId > 0) stopSelfResult(startId)
            }
        }
    }

    /** Только worker-поток вызывает этот метод; onDestroy ставит очистку последней задачей. */
    private fun stopEngineInternal() {
        val active = engine
        val pending = pendingEngine

        engine = null
        pendingEngine = null

        if (engineRef === active || engineRef === pending) {
            engineRef = null
        }

        try {
            active?.stop()
        } catch (t: Throwable) {
            log("Active engine stop: ${t.javaClass.simpleName}: ${t.message}")
        }

        if (pending != null && pending !== active) {
            try {
                pending.stop()
            } catch (t: Throwable) {
                log("Pending engine stop: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        releaseWake()

        if (active != null || pending != null) {
            log("Прокси остановлен, ресурсы освобождены")
        }
    }

    private fun acquireWake() {
        if (!TgConfig.wakeLock(this)) return

        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "WSByeDPI:tgproxy"
            )
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_MS)
            wakeLock = lock

            mainHandler.removeCallbacks(wakeRefresh)
            mainHandler.postDelayed(
                wakeRefresh,
                WAKE_MS - 60L * 60L * 1000L
            )
        } catch (t: Throwable) {
            log("WakeLock acquire: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun releaseWake() {
        mainHandler.removeCallbacks(wakeRefresh)

        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Throwable) {
        }

        wakeLock = null
    }

    private fun notifyState() {
        try {
            mainHandler.post {
                try {
                    onStateChanged?.invoke()
                } catch (t: Throwable) {
                    log("State callback: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)

            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Прокси для Telegram",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, TelegramActivity::class.java),
            flags
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TgProxyService::class.java).setAction("STOP"),
            flags
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("WSByeDPI · Для Telegram")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Остановить", stopIntent)
            .build()
    }

    private fun enterForeground(text: String): Boolean {
        return try {
            ensureChannel()
            val notification = buildNotification(text)

            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }

            true
        } catch (t: Throwable) {
            log("startForeground failed: ${Log.getStackTraceString(t)}")
            false
        }
    }

    private fun leaveForeground() {
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(text))
        } catch (t: Throwable) {
            log("Notification update: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun showError(text: String) {
        try {
            ensureChannel()

            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("WSByeDPI: ошибка Telegram Proxy")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ERR_ID, notification)
        } catch (t: Throwable) {
            log("Error notification: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    override fun onDestroy() {
        try {
            synchronized(stateLock) {
                serviceDestroyed = true
                requestSequence.incrementAndGet()
                state = ProxyState.STOPPED
                notifyState()
            }

            try {
                mainHandler.removeCallbacks(wakeRefresh)
            } catch (_: Throwable) {
            }

            // shutdown() выполняет все ранее поставленные задачи и финальную очистку.
            try {
                worker.execute {
                    try {
                        stopEngineInternal()
                    } catch (_: Throwable) {
                    }
                }
                worker.shutdown()
            } catch (_: Throwable) {
                releaseWake()
            }
        } catch (_: Throwable) {
        } finally {
            super.onDestroy()
        }
    }
}
